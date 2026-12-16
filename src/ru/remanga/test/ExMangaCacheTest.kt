package eu.kanade.tachiyomi.extension.ru.remanga

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class ExMangaCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private var account = "one"
    private val cache by lazy { ExMangaPageCache(folder.root) { account } }
    private val first = "https://example.org/storage/test/3/0001.webp?sign=a&expires=1".toHttpUrl()
    private val second = "https://example.org/storage/test/3/0002.png".toHttpUrl()
    private val banner = "https://example.org/storage/_/exmanga6.jpg".toHttpUrl()
    private var calls = 0

    private suspend fun load(links: List<HttpUrl>, broken: HttpUrl? = null) = cache.preload(links, "chapter3") { url ->
        calls++
        Response.Builder().request(Request.Builder().url(url).build()).protocol(Protocol.HTTP_1_1)
            .code(if (url == broken) 404 else 200).message("fixture").body("data".toResponseBody("image/webp".toMediaType())).build()
    }

    @Test
    fun onlyFirstContent404MeansAbsent() = runBlocking {
        for (links in listOf(listOf(first), listOf(first, second), listOf(banner, first, second))) {
            assertTrue(runCatching { load(links, first) }.exceptionOrNull() is ExMangaChapterMissingException)
            if (second in links) {
                val error = runCatching { load(links, second) }.exceptionOrNull()
                assertTrue(error is IOException && error !is ExMangaChapterMissingException)
            }
        }
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test
    fun rotatingSignaturesAndBannerReuseOnlyTheSameAccountsPages() = runBlocking {
        val cached = load(listOf(banner, first, second))
        val renewed = first.newBuilder().setQueryParameter("sign", "b").setQueryParameter("expires", "2").build()
        val newBanner = banner.resolve("exmanga8.jpg")!!
        load(listOf(newBanner, renewed, second))
        assertEquals(3, calls)
        assertEquals(1, folder.root.listFiles()!!.size)
        assertTrue(cache.isAvailable(cached.first()))
        account = "two"
        assertFalse(cache.isAvailable(cached.first()))
        load(listOf(banner, first, second))
        assertEquals(6, calls)
        load(listOf(banner, second, first))
        assertEquals(9, calls)
        load(listOf(banner, second, first.newBuilder().addQueryParameter("revision", "2").build()))
        assertEquals(12, calls)
    }

    @Test
    fun readyChapterIsIndependentAndConcurrentRequestsShareDownload() = runBlocking {
        val loader = ExMangaChapterLoader({ true }) { 0 }
        loader.load(first, { account }) { listOf(first) }
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val active = async {
            loader.load(second, { account }) {
                started.complete(Unit)
                finish.await()
                listOf(second)
            }
        }
        started.await()
        val same = async { loader.load(second, { account }) { error("duplicate download") } }
        try {
            withTimeout(2000) {
                assertEquals(listOf(first), loader.load(first, { account }) { error("unexpected miss") })
            }
        } finally {
            finish.complete(Unit)
        }
        assertEquals(active.await(), same.await())
    }
}
