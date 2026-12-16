package eu.kanade.tachiyomi.extension.ru.remanga

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

internal val HttpUrl.isImageCdn: Boolean
    get() = isHttps && port == 443 && username.isEmpty() && password.isEmpty() &&
        (host.endsWith(".reimg.org") || host.endsWith(".reimg2.org"))

internal class ImageMirror(val host: String)

internal class ImageCdnFallbackInterceptor : Interceptor {
    private val preferMirrorUntil = ConcurrentHashMap<String, Long>()

    // Mihon can restore page lists saved before the extension recorded the two chapter servers.
    private val savedPageMirrors = mapOf(
        "img.reimg.org" to "img-reserve.reimg2.org",
        "img3.reimg.org" to "img3.reimg2.org",
        "img3.reimg2.org" to "img3.reimg.org",
    )

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (request.method != "GET" || !url.isImageCdn) return chain.proceed(request)
        val mirror = request.tag(ImageMirror::class.java)?.host ?: savedPageMirrors[url.host]
        val imageChain = if (chain.readTimeoutMillis() in 1 until 60_000) {
            chain.withReadTimeout(60, TimeUnit.SECONDS)
        } else {
            chain
        }
        if (mirror == null) return imageChain.proceed(request)
        val retry = request.newBuilder().url(url.newBuilder().host(mirror).build())
            .removeHeader("Authorization").removeHeader("Cookie").removeHeader("Host").build()
        val useMirror = preferMirrorUntil[url.host]?.let { it > System.nanoTime() } == true
        try {
            val response = imageChain.proceed(if (useMirror) retry else request)
            val canSwitch = if (useMirror) {
                response.code in listOf(403, 404, 408, 429) || response.code in 500..599
            } else {
                url.host == "img.reimg.org" && response.code in listOf(403, 429)
            }
            if (!canSwitch || response.header("Retry-After") != null || chain.call().isCanceled()) return response
            response.close()
        } catch (e: IOException) {
            if (chain.call().isCanceled() || e is RetryLaterException || e is SSLException || e is ProtocolException ||
                (e is InterruptedIOException && e !is SocketTimeoutException)
            ) {
                throw e
            }
        }
        if (useMirror) {
            preferMirrorUntil.remove(url.host)
            return imageChain.proceed(request)
        }
        return imageChain.proceed(retry).also {
            if (it.isSuccessful) preferMirrorUntil[url.host] = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        }
    }
}
