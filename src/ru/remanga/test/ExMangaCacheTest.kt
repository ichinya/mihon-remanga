package eu.kanade.tachiyomi.extension.ru.remanga

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExMangaCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private var account = "one"
    private val cache by lazy { ExMangaPageCache(folder.root) { account } }
    private val first = "https://example.org/storage/test/3/0001.webp?sign=a&expires=1".toHttpUrl()
    private val second = "https://example.org/storage/test/3/0002.png".toHttpUrl()
    private val banner = "https://example.org/storage/_/exmanga6.jpg".toHttpUrl()
    private val calls = CopyOnWriteArrayList<HttpUrl>()
    private val client by lazy {
        OkHttpClient.Builder().addInterceptor(cache).addInterceptor { error("Unexpected network request") }.build()
    }

    private fun response(url: HttpUrl, code: Int = 200): Response {
        calls.add(url)
        return Response.Builder().request(Request.Builder().url(url).build()).protocol(Protocol.HTTP_1_1)
            .code(code).message("fixture").body(url.pathSegments.last().toResponseBody("image/webp".toMediaType())).build()
    }

    private fun read(url: HttpUrl) = client.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }

    private suspend fun load(links: List<HttpUrl>, broken: HttpUrl? = null) = cache.preload(links, "chapter3") { url ->
        response(url, if (url == broken) 404 else 200)
    }

    @Test(timeout = 10000)
    fun contentIsReadableWhileLaterPagesArePendingAndTheBannerIsLast() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val links = listOf(banner, first, second)
        val pages = withTimeout(3000) {
            cache.preload(links, "chapter3") {
                if (it == second) {
                    started.complete(Unit)
                    resume.await()
                }
                response(it)
            }
        }
        try {
            started.await()
            assertEquals(listOf(first), calls)
            assertEquals("0001.webp", read(pages.first()))
            assertTrue(pages.all(cache::isAvailable))
            assertEquals(pages, load(links))
            val waiter = async(Dispatchers.IO) { read(pages[1]) }
            try {
                assertFalse(waiter.isCompleted)
                assertEquals("0001.webp", read(pages.first()))
            } finally {
                resume.complete(Unit)
            }
            assertEquals("0002.png", waiter.await())
            assertEquals("exmanga6.jpg", read(pages[2]))
            assertEquals(listOf(first, second, banner), calls)
        } finally {
            resume.complete(Unit)
        }
    }

    @Test(timeout = 10000)
    fun cancellingAReaderDoesNotStopTheBackgroundDownload() = runBlocking {
        val resume = CompletableDeferred<Unit>()
        val pages = cache.preload(listOf(first, second), "chapter3") { url ->
            if (url == second) resume.await()
            response(url)
        }
        val entered = CompletableDeferred<Unit>()
        val reader = OkHttpClient.Builder()
            .addInterceptor {
                entered.complete(Unit)
                it.proceed(it.request())
            }
            .addInterceptor(cache)
            .addInterceptor { error("Unexpected network request") }
            .build()
        val call = reader.newCall(Request.Builder().url(pages.last()).build())
        try {
            val result = async(Dispatchers.IO) { runCatching { call.execute().close() } }
            entered.await()
            call.cancel()
            assertTrue(withTimeout(2000) { result.await() }.exceptionOrNull() is IOException)
            assertEquals(listOf(first), calls)
        } finally {
            resume.complete(Unit)
        }
        assertEquals("0002.png", read(pages.last()))
        assertEquals(listOf(first, second), calls)
    }

    @Test(timeout = 10000)
    fun interruptedChapterResumesFromDiskAfterRestart() = runBlocking {
        val links = listOf(banner, first, second)
        val pages = load(links, second)
        assertTrue(runCatching { read(pages[1]) }.isFailure)
        val restarted = ExMangaPageCache(folder.root) { account }
        val resumed = restarted.preload(links, "chapter3") { response(it) }
        val newClient = OkHttpClient.Builder().addInterceptor(restarted).build()
        newClient.newCall(Request.Builder().url(resumed.last()).build()).execute().use {
            assertEquals("exmanga6.jpg", it.body.string())
        }
        assertEquals(listOf(first, second, second, banner), calls)
        assertEquals("0001.webp", read(resumed.first()))
        assertEquals("0002.png", read(resumed[1]))
    }

    @Test(timeout = 10000)
    fun onlyFirstContent404MeansAbsent() = runBlocking {
        for (links in listOf(listOf(first), listOf(first, second), listOf(banner, first, second), listOf(banner))) {
            assertTrue(runCatching { load(links, first) }.exceptionOrNull() is ExMangaChapterMissingException)
        }
        assertTrue(folder.root.listFiles()!!.isEmpty())
        assertEquals(listOf(first, first, first), calls)
    }

    @Test(timeout = 10000)
    fun lateFailureUnblocksReadersAndRetryOnlyFetchesMissingPages() = runBlocking {
        val links = listOf(first, second, banner)
        val loader = ExMangaChapterLoader(cache::isAvailable) { 0 }
        val pages = loader.load(first, { account }) { load(links, second) }
        for (url in pages.drop(1)) {
            val error = runCatching { read(url) }.exceptionOrNull()
            assertTrue(error is IOException && error !is ExMangaChapterMissingException)
            assertTrue(error!!.message!!.contains("HTTP 404"))
        }
        assertEquals("0001.webp", read(pages.first()))
        assertTrue(runCatching { load(links) }.isFailure)
        assertEquals(pages, loader.load(first, { account }) { error("retried without waiting") })
        assertEquals(listOf(first, second), calls)
        withTimeout(3000) {
            while (cache.isAvailable(pages[1])) delay(20)
        }
        val renewed = second.newBuilder().setQueryParameter("sign", "fresh").build()
        val retry = loader.load(first, { account }) { load(listOf(first, renewed, banner)) }
        assertEquals("exmanga6.jpg", read(retry.last()))
        assertEquals(listOf(first, second, renewed, banner), calls)
        assertEquals("0002.png", read(pages[1]))
    }

    @Test(timeout = 10000)
    fun rotatingSignaturesAndBannerReuseOnlyTheSameAccountsPages() = runBlocking {
        val cached = load(listOf(banner, first, second))
        read(cached.last())
        val renewed = first.newBuilder().setQueryParameter("sign", "b").setQueryParameter("expires", "2").build()
        val newBanner = banner.resolve("exmanga8.jpg")!!
        val refreshed = load(listOf(newBanner, renewed, second))
        assertEquals("0001.webp", read(refreshed.first()))
        assertEquals(3, calls.size)
        assertEquals(1, folder.root.listFiles()!!.size)
        assertTrue(cache.isAvailable(cached.first()))
        account = "two"
        assertFalse(cache.isAvailable(cached.first()))
        read(load(listOf(banner, first, second)).last())
        assertEquals(6, calls.size)
        read(load(listOf(banner, second, first)).last())
        assertEquals(9, calls.size)
        read(load(listOf(banner, second, first.newBuilder().addQueryParameter("revision", "2").build())).last())
        assertEquals(12, calls.size)
    }

    @Test(timeout = 10000)
    fun corruptPageIsReplacedWithoutDownloadingItsNeighbours() = runBlocking {
        val links = listOf(first, second)
        val pages = load(links)
        read(pages.last())
        val dir = folder.root.listFiles()!!.single()
        val bad = dir.resolve("1")
        bad.writeText("broken")
        assertFalse(cache.isAvailable(pages.last()))
        assertFalse(bad.exists())
        assertTrue(cache.isAvailable(pages.first()))
        assertEquals("0002.png", read(load(links).last()))
        assertEquals(listOf(first, second, second), calls)
    }

    @Test(timeout = 10000)
    fun brokenLegacyArchiveCannotBlockRedownload() = runBlocking {
        val page = load(listOf(first)).single()
        val dir = folder.root.listFiles()!!.single()
        dir.resolve("0").delete()
        val archive = folder.newFile("${dir.name}.zip")
        archive.writeText("broken")
        assertFalse(cache.isAvailable(page))
        assertFalse(archive.exists())
        assertEquals("0001.webp", read(load(listOf(first)).single()))
        assertEquals(listOf(first, first), calls)
    }

    @Test(timeout = 10000)
    fun previousVersionsZipIsReadableWithoutNetwork() {
        val key = "a".repeat(64)
        val owner = okio.ByteString.of(*account.toByteArray()).sha256().hex()
        ZipOutputStream(folder.newFile("$owner-$key.zip").outputStream()).use {
            it.putNextEntry(ZipEntry("0").apply { comment = "image/png" })
            it.write("previous".toByteArray())
            it.closeEntry()
        }
        val old = first.newBuilder().fragment("ex-cache/$key/0").build()
        assertTrue(cache.isAvailable(old))
        assertEquals("previous", read(old))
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
