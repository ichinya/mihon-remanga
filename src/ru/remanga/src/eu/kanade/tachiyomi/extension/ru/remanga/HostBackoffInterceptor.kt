package eu.kanade.tachiyomi.extension.ru.remanga

import keiyoushi.network.rateLimit
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration.Companion.seconds

internal fun OkHttpClient.Builder.limitSourceRequests(exMangaHost: () -> String): OkHttpClient.Builder = rateLimit(1, 1.seconds) { it.host == exMangaHost() }.rateLimit(3, 1.seconds)

internal val HttpUrl.isRemangaApi: Boolean
    get() = host == "api.remanga.org" && (encodedPath.startsWith("/api/v2/") || encodedPath == "/api/forms/titles/")

internal fun Response.retryAfterSeconds(): Long? {
    val value = header("Retry-After")?.trim() ?: return null
    value.toLongOrNull()?.let { return it.takeIf { seconds -> seconds >= 0 } }
    return try {
        (ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond() - System.currentTimeMillis() / 1000).coerceAtLeast(0)
    } catch (_: DateTimeParseException) {
        null
    }
}

internal class RetryLaterException(host: String, code: Int, seconds: Long) : IOException("$host временно отклонил запросы (HTTP $code). Повторите через $seconds с.")

internal class HostBackoffInterceptor : Interceptor {
    private val hosts = mutableMapOf<String, HostBackoff>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val call = chain.call()
        val backoff = synchronized(hosts) { hosts.getOrPut(request.url.host) { HostBackoff() } }
        val catalog = request.url.isRemangaApi && request.tag(BookmarkRequest::class.java) == null &&
            !request.url.encodedPath.startsWith("/api/v2/titles/chapters/")
        val generation = try {
            backoff.awaitTurn(call, request.url.host, catalog)
        } catch (e: RetryLaterException) {
            val control = request.cacheControl
            if (request.method != "GET" || control.noCache || control.noStore || control.maxAgeSeconds <= 0) throw e
            val onlyCached = CacheControl.Builder().onlyIfCached().maxAge(control.maxAgeSeconds, TimeUnit.SECONDS).build()
            val cached = chain.proceed(request.newBuilder().cacheControl(onlyCached).build())
            if (cached.cacheResponse != null) return cached
            cached.close()
            throw e
        }
        var failed: Boolean? = null
        var cooldownCode: Int? = null
        var retryAfter = 0L
        try {
            val response = chain.proceed(request)
            if (response.cacheResponse == null || response.networkResponse != null) {
                val catalogDenied = response.code == 403 && catalog
                failed = catalogDenied || response.code == 408 || response.code == 429 || response.code in 500..599 ||
                    (response.code == 403 && response.header("Content-Type").orEmpty().startsWith("text/html", ignoreCase = true))
                if (failed) {
                    retryAfter = response.retryAfterSeconds() ?: 0L
                    if (catalogDenied || retryAfter > 0) cooldownCode = response.code
                }
            }
            return response
        } catch (e: IOException) {
            if (e.message != "Canceled") failed = true
            throw e
        } finally {
            backoff.complete(generation, if (call.isCanceled()) null else failed, cooldownCode, retryAfter, catalog)
        }
    }

    private class HostBackoff {
        private var generation = 0L
        private var delaySeconds = 0L
        private var retryAt = 0L
        private var refusedUntil = 0L
        private var refusedCode = 0
        private var probeInFlight = false

        private val lock = ReentrantLock()
        private val completed = lock.newCondition()
        private var catalogDelay = 0L
        private var catalogUntil = 0L

        fun awaitTurn(call: Call, host: String, catalog: Boolean): Long = lock.withLock {
            while (true) {
                if (call.isCanceled()) throw IOException("Canceled")
                val now = System.nanoTime()
                if (refusedCode != 0 && refusedUntil > now) {
                    throw RetryLaterException(host, refusedCode, 1 + TimeUnit.NANOSECONDS.toSeconds(refusedUntil - now - 1))
                }
                if (catalog && catalogDelay > 0 && catalogUntil > now) {
                    throw RetryLaterException(host, 403, 1 + TimeUnit.NANOSECONDS.toSeconds(catalogUntil - now - 1))
                }
                if (delaySeconds == 0L) break
                val remaining = retryAt - now
                if (!probeInFlight && remaining <= 0) {
                    probeInFlight = true
                    break
                }
                val wait = if (probeInFlight) CANCEL_CHECK_MILLIS else TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1L, CANCEL_CHECK_MILLIS)
                try {
                    completed.await(wait, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Interrupted while waiting to retry").apply { initCause(e) }
                }
            }
            generation
        }

        fun complete(attemptGeneration: Long, failed: Boolean?, cooldownCode: Int?, retryAfter: Long, catalog: Boolean) = lock.withLock {
            completed.signalAll()
            val now = System.nanoTime()
            // A catalog-only denial must not prevent opening a chapter. Explicit Retry-After remains host-wide.
            if (catalog && failed == true && cooldownCode == 403 && retryAfter == 0L) {
                if (catalogDelay == 0L || now >= catalogUntil) {
                    catalogDelay = nextRetryDelaySeconds(catalogDelay)
                    catalogUntil = now + TimeUnit.SECONDS.toNanos(catalogDelay)
                }
                if (attemptGeneration == generation) probeInFlight = false
                return@withLock
            }
            if (catalog && failed == false && now >= catalogUntil) catalogDelay = 0L
            if (failed == true && cooldownCode != null) {
                val delay = maxOf(retryAfter, if (attemptGeneration == generation) nextRetryDelaySeconds(delaySeconds) else delaySeconds)
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(delay.coerceAtMost(Int.MAX_VALUE.toLong()))
                if (refusedCode == 0 || until - refusedUntil > 0) {
                    refusedUntil = until
                    refusedCode = cooldownCode
                }
            }
            // Requests already in flight when the first failure occurred belong to the old generation.
            if (attemptGeneration != generation) return@withLock
            probeInFlight = false
            when (failed) {
                true -> {
                    generation++
                    delaySeconds = nextRetryDelaySeconds(delaySeconds)
                    retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(delaySeconds)
                }
                false -> {
                    delaySeconds = 0L
                    if (now >= refusedUntil) {
                        refusedCode = 0
                        refusedUntil = 0L
                    }
                }
                null -> Unit
            }
        }
    }

    private companion object {
        const val CANCEL_CHECK_MILLIS = 100L
    }
}

internal fun nextRetryDelaySeconds(previous: Long): Long = when (previous) {
    0L -> 1L
    1L -> 5L
    else -> (previous * 2).coerceAtMost(60L)
}
