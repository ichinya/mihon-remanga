package eu.kanade.tachiyomi.extension.ru.remanga

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

internal val HttpUrl.isImageCdn: Boolean
    get() = isHttps && port == 443 && username.isEmpty() && password.isEmpty() &&
        (host.endsWith(".reimg.org") || host.endsWith(".reimg2.org"))

internal class ImageMirror(val host: String)

internal object ImageCdnFallbackInterceptor : Interceptor {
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
        try {
            val response = imageChain.proceed(request)
            if (mirror == null || url.host != "img.reimg.org" || response.code !in listOf(403, 429) ||
                response.header("Retry-After") != null || chain.call().isCanceled()
            ) {
                return response
            }
            response.close()
        } catch (e: SocketTimeoutException) {
            if (mirror == null || chain.call().isCanceled()) throw e
        }
        val retry = request.newBuilder().url(url.newBuilder().host(mirror).build())
            .removeHeader("Authorization").removeHeader("Cookie").removeHeader("Host").build()
        return imageChain.proceed(retry)
    }
}
