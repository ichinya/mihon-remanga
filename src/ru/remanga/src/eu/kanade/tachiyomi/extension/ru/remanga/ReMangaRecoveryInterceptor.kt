package eu.kanade.tachiyomi.extension.ru.remanga

import keiyoushi.utils.parseAs
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.net.SocketException

internal class ReMangaRecoveryInterceptor(private val baseUrl: String) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method != "GET") return chain.proceed(request)
        val url = request.url
        val site = baseUrl.toHttpUrl()
        val parts = url.pathSegments
        val cover = url.isHttps && url.port == 443 && url.host in setOf(site.host, "api.remanga.org") &&
            parts.size == 4 && parts[0] == "media" && parts[1] == "titles" && parts[2].isNotBlank()
        if (!cover && !url.isRemangaApi) return chain.proceed(request)
        val response = try {
            chain.proceed(request)
        } catch (e: SocketException) {
            // Only replay an idempotent GET before a response has been delivered to Mihon.
            if (chain.call().isCanceled() || !e.message.equals("Socket closed", ignoreCase = true)) throw e
            return chain.proceed(request)
        }
        if (response.code == 502 && response.header("Retry-After") == null) {
            response.close()
            return chain.proceed(request)
        }
        if (!cover || response.code != 404) return response

        // The old image response must be closed before the metadata request shares this call.
        val missing = response.use { it.newBuilder().removeHeader("Content-Length").body(it.peekBody(0)).build() }
        val details = "https://api.remanga.org/api/v2/titles/".toHttpUrl().newBuilder()
            .addPathSegment(parts[2]).addPathSegment("").build()
        fun followUp(target: HttpUrl, accept: String): Request = Request.Builder()
            .url(target).header("Accept", accept).header("Referer", site.toString())
            .tag(RequestTrace::class.java, request.tag(RequestTrace::class.java))
            .apply { request.header("User-Agent")?.let { header("User-Agent", it) } }
            .build()

        val metadata = chain.proceed(followUp(details, "application/json"))
        if (!metadata.isSuccessful) {
            if (metadata.code != 404) return metadata
            metadata.close()
            return missing
        }
        val current = try {
            metadata.parseAs<TitleContentDto>().coverUrl(baseUrl)
        } catch (_: SerializationException) {
            null
        }
        if (current == null || !current.isHttps || current == url || current == response.request.url ||
            current.port != 443 || current.host !in setOf(site.host, "api.remanga.org") ||
            current.username.isNotEmpty() || current.password.isNotEmpty()
        ) {
            return missing
        }
        return chain.proceed(followUp(current, "image/*"))
    }
}
