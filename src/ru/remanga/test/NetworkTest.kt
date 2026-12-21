package eu.kanade.tachiyomi.extension.ru.remanga

import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

class NetworkTest {
    private val catalog = "https://api.remanga.org/api/forms/titles/"
    private val chapter = "https://api.remanga.org/api/v2/titles/chapters/99/"
    private val image = "https://img.reimg.org/1.jpg"
    private val calls = mutableListOf<Request>()

    private fun client(answer: (Request) -> Response) = OkHttpClient.Builder()
        .addInterceptor(ImageCdnFallbackInterceptor())
        .addInterceptor(ReMangaRecoveryInterceptor("https://remanga.org"))
        .addInterceptor(HostBackoffInterceptor())
        .addInterceptor { chain ->
            calls += chain.request()
            answer(chain.request())
        }.build()

    private fun reply(request: Request, code: Int) = Response.Builder().request(request)
        .protocol(Protocol.HTTP_1_1).message("fixture").code(code).header("Content-Type", "application/json")
        .body("{}".toResponseBody()).build()

    private fun OkHttpClient.get(url: String, cache: Boolean = false) = newCall(
        Request.Builder().url(url).apply {
            if (cache) cacheControl(CacheControl.Builder().maxAge(600, TimeUnit.SECONDS).build())
        }.build(),
    ).execute()

    @Test
    fun catalogDenialStillAllowsChaptersAndCacheOnlyReads() {
        val client = client { request ->
            when {
                request.cacheControl.onlyIfCached -> reply(request, 200).newBuilder()
                    .cacheResponse(reply(request, 200)).build()
                request.url.toString() == catalog -> reply(request, 403)
                else -> reply(request, 200)
            }
        }
        client.get(catalog).close()
        assertThrows(RetryLaterException::class.java) { client.get(catalog).close() }
        client.get(chapter).use { assertTrue(it.isSuccessful) }
        client.get(catalog, cache = true).use { assertTrue(it.cacheResponse != null) }
        assertEquals(3, calls.size)
        assertTrue(calls.last().cacheControl.onlyIfCached)
    }

    @Test
    fun deniedBookmarksDoNotBlockThePublicCatalog() {
        val client = client { reply(it, if (it.tag(BookmarkRequest::class.java) != null) 403 else 200) }
        val privateRequest = Request.Builder().url(catalog).tag(BookmarkRequest::class.java, BookmarkRequest).build()
        client.newCall(privateRequest).execute().use { assertEquals(403, it.code) }
        client.get(catalog).use { assertTrue(it.isSuccessful) }
    }

    @Test
    fun retryAfterRemainsHostWide() {
        val client = client { reply(it, 403).newBuilder().header("Retry-After", "20").build() }
        client.get(catalog).close()
        assertThrows(RetryLaterException::class.java) { client.get(chapter).close() }
        assertEquals(1, calls.size)
    }

    @Test
    fun formsRecoverOnceFrom502() {
        val client = client { reply(it, 502) }
        client.get(catalog).use { assertTrue(it.failureSummary().contains("Content-Type=")) }
        assertEquals(2, calls.size)
    }

    @Test
    fun mirrorUsedAfterTimeoutUntilPrimaryRecovers() {
        val client = client {
            if (calls.size == 1) throw SocketTimeoutException()
            reply(it, 200)
        }
        client.get(image).close()
        client.get(image.replace("1.jpg", "2.jpg")).close()
        assertEquals(listOf("img.reimg.org", "img-reserve.reimg2.org", "img-reserve.reimg2.org"), calls.map { it.url.host })
        assertFalse(calls.last().url.encodedPath.endsWith("1.jpg"))
    }

    @Test
    fun missingImageOnPreferredMirrorFallsBackToOriginal() {
        val client = client { reply(it, when (calls.size) {
            1 -> 403
            3 -> 404
            else -> 200
        }) }
        client.get(image).close()
        client.get(image.replace("1.jpg", "2.jpg")).use { assertTrue(it.isSuccessful) }
        assertEquals(4, calls.size)
        assertEquals("img.reimg.org", calls.last().url.host)
    }

    @Test
    fun explicitWaitAndTlsFailureDoNotTriggerMirror() {
        client { reply(it, 429).newBuilder().header("Retry-After", "20").build() }.get(image).close()
        assertThrows(SSLException::class.java) { client { throw SSLException("fixture") }.get(image).close() }
        assertEquals(2, calls.size)
    }
}
