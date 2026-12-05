package dev.pathfin.android.data

import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.intercept.Interceptor
import coil3.network.CacheStrategy
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.Options
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private class PosterFetchAttempt : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PosterFetchAttempt>

    var receivedNetworkResponse = false
}

@OptIn(ExperimentalCoilApi::class)
internal object PosterCacheStrategy : CacheStrategy by CacheStrategy.DEFAULT {
    override suspend fun write(
        cacheResponse: NetworkResponse?,
        networkRequest: NetworkRequest,
        networkResponse: NetworkResponse,
        options: Options,
    ): CacheStrategy.WriteResult {
        currentCoroutineContext()[PosterFetchAttempt]?.receivedNetworkResponse = true
        return if (networkResponse.code in 200 until 300) CacheStrategy.WriteResult(networkResponse)
        else CacheStrategy.WriteResult.DISABLED
    }
}

internal class RecoveringPosterCache(private val diskCache: DiskCache) : Interceptor {
    private class InFlight {
        val mutex = Mutex()
        var requests = 0
    }

    private val inFlight = ConcurrentHashMap<String, InFlight>()

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val policy = request.diskCachePolicy
        val key = request.diskCacheKey ?: (request.data as? String)?.takeIf {
            it.startsWith("https://") || it.startsWith("http://")
        }
        if (key == null || (!policy.readEnabled && !policy.writeEnabled)) return chain.proceed()

        // 同一键的解码和淘汰串行，防止迟到的失败请求删掉并发请求刚恢复的图片。
        val entry = checkNotNull(inFlight.compute(key) { _, pending ->
            (pending ?: InFlight()).apply { requests++ }
        })
        return try {
            entry.mutex.withLock {
                val attempt = PosterFetchAttempt()
                val result = withContext(attempt) { chain.proceed() }
                if (result !is ErrorResult) return@withLock result

                val removed = evict(key)
                if (!removed || attempt.receivedNetworkResponse || !policy.readEnabled ||
                    !request.networkCachePolicy.readEnabled) return@withLock result

                // 缓存的旧 HTTP 错误或坏图只回源一次，持续失败的响应也要移除。
                chain.proceed().also { if (it is ErrorResult) evict(key) }
            }
        } finally {
            inFlight.computeIfPresent(key) { _, pending -> pending.takeIf { --it.requests > 0 } }
        }
    }

    private suspend fun evict(key: String): Boolean = withContext(Dispatchers.IO) {
        try {
            diskCache.remove(key)
        } catch (_: IOException) {
            false
        } catch (_: IllegalStateException) {
            // 切换账号时，该 loader 的磁盘缓存可能已经关闭。
            false
        }
    }
}
