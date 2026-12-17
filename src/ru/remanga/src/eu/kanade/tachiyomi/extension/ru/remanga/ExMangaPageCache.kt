package eu.kanade.tachiyomi.extension.ru.remanga

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import okio.buffer
import okio.source
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.time.Duration.Companion.days

private val bannerPath = Regex("""/storage/_/exmanga\d+\.(?:jpe?g|png|webp)""", RegexOption.IGNORE_CASE)

internal val HttpUrl.isExMangaBanner: Boolean
    get() = bannerPath.matches(encodedPath)

internal class ExMangaPageCache(private val directory: File, private val account: () -> String) : Interceptor {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloads = KeyedMutex<File>()
    private val network = Mutex()
    private val active = ConcurrentHashMap<File, Download>()
    private val failures = object : LinkedHashMap<File, Failure>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<File, Failure>?) = size > 32
    }

    private class Failure(val error: IOException, val delay: Long, val retryAt: Long)

    private inner class Download(
        val key: String,
        val links: List<HttpUrl>,
        val fetch: suspend (HttpUrl) -> Response,
    ) {
        val dir = chapterDir(key)

        // Keep the original indices in cache keys, but let the reader start with the actual manga.
        val order = links.indices.sortedBy { links[it].isExMangaBanner }
        val pages = Array(links.size) { CountDownLatch(1) }

        @Volatile
        var error: IOException? = null

        fun await(index: Int, chain: Interceptor.Chain) {
            val page = pages.getOrNull(index) ?: throw IOException("Некорректный номер страницы ExManga.")
            try {
                while (!page.await(200, TimeUnit.MILLISECONDS)) {
                    if (chain.call().isCanceled()) throw IOException("Canceled")
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Ожидание страницы ExManga прервано.")
            }
        }
    }

    private fun owner() = account().encodeUtf8().sha256().hex()
    private fun chapterDir(key: String) = File(directory, "${owner()}-$key")

    // Keep reading complete chapter archives from versions through 1.6.230.
    private fun legacy(dir: File) = File(directory, "${dir.name}.zip")

    private fun cooldown(dir: File) = synchronized(failures) {
        failures[dir]?.takeIf { System.nanoTime() < it.retryAt }?.error
    }

    fun isAvailable(url: HttpUrl): Boolean {
        val page = url.fragment?.let(cachePage::matchEntire) ?: return false
        val dir = chapterDir(page.groupValues[1])
        if (dir.resolve(page.groupValues[2]).isFile || active.containsKey(dir) || cooldown(dir) != null) return true
        val archive = legacy(dir)
        if (!archive.isFile) return false
        return !url.isExMangaBanner || try {
            ZipFile(archive).use { it.size() > 1 }
        } catch (_: IOException) {
            false
        }
    }

    suspend fun preload(links: List<HttpUrl>, chapter: String, fetch: suspend (HttpUrl) -> Response): List<HttpUrl> {
        if (links.all { it.isExMangaBanner }) throw ExMangaChapterMissingException()
        val key = Buffer().apply {
            writeUtf8(chapter).writeByte(0)
            for (url in links) {
                // A refreshed signature or a rotating introductory banner does not change the chapter.
                val identity = if (url.isExMangaBanner) {
                    "banner"
                } else {
                    url.newBuilder().removeAllQueryParameters("sign").removeAllQueryParameters("expires").fragment(null).build().toString()
                }
                writeUtf8(identity).writeByte(0)
            }
        }.readByteString().sha256().hex()
        val download = Download(key, links, fetch)
        withContext(Dispatchers.IO) {
            downloads.withLock(download.dir) { download.start() }
        }
        return download.order.map { index ->
            links[index].newBuilder().fragment("ex-cache/$key/$index").build()
        }
    }

    private suspend fun Download.start() {
        val archive = legacy(dir)
        if (archive.isFile) {
            touch(archive)
            return
        }
        cooldown(dir)?.let { throw it }
        // Only a background transfer can still be active once the chapter lock is acquired.
        synchronized(this@ExMangaPageCache) {
            if (active.putIfAbsent(dir, this) != null) return
        }
        try {
            Files.createDirectories(dir.toPath())
            savePage(0)
            touch(dir)
        } catch (e: Exception) {
            error = e as? IOException ?: IOException("Не удалось открыть главу ExManga.", e)
            dir.delete() // Only removes an empty directory.
            finish()
            throw e
        }
        if (order.size == 1) {
            finish()
        } else {
            scope.launch { loadRemaining() }
        }
    }

    private suspend fun Download.loadRemaining() {
        try {
            for (position in 1 until order.size) savePage(position)
            synchronized(failures) { failures.remove(dir) }
        } catch (e: Exception) {
            val cause = e as? IOException ?: IOException("Не удалось загрузить страницу ExManga.", e)
            error = cause
            synchronized(failures) {
                val delay = nextRetryDelaySeconds(failures[dir]?.delay ?: 0L)
                failures[dir] = Failure(cause, delay, System.nanoTime() + TimeUnit.SECONDS.toNanos(delay))
            }
        } finally {
            finish()
        }
    }

    private fun Download.finish() {
        active.remove(dir, this)
        pages.forEach { it.countDown() }
        trim(dir)
    }

    private suspend fun Download.savePage(position: Int) {
        val index = order[position]
        val target = dir.resolve(index.toString())
        if (!target.isFile) fetchPage(index, position, target)
        pages[index].countDown()
    }

    private suspend fun Download.fetchPage(index: Int, position: Int, target: File) {
        val link = links[index]
        val pending = File.createTempFile("page-", ".part", dir)
        try {
            // A closed one-entry ZIP is immediately readable, even during the next request.
            network.withLock {
                currentCoroutineContext().ensureActive()
                if (dir != chapterDir(key)) throw IOException("Учётная запись ExManga изменилась.")
                fetch(link).use { response ->
                    ZipOutputStream(pending.outputStream().buffered()).use { zip ->
                        zip.setLevel(Deflater.NO_COMPRESSION)
                        writePage(response, zip, index, ByteArray(32 * 1024))
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (dir != chapterDir(key)) throw IOException("Учётная запись ExManga изменилась.")
            Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            val failure = e as? PageFailure
            if (failure?.httpCode == 404 && position == 0) throw ExMangaChapterMissingException(failure)
            val page = "Страница ${position + 1} из ${links.size} (${link.pathSegments.last()})"
            val reason = failure?.message ?: "не удалось загрузить или сохранить файл (${e.javaClass.simpleName})"
            throw IOException("ExManga: $page — $reason", e)
        } finally {
            pending.delete()
        }
    }

    private suspend fun writePage(response: Response, zip: ZipOutputStream, index: Int, buffer: ByteArray) {
        if (response.code != 200) throw PageFailure("HTTP ${response.code}", response.code)
        val body = response.body
        val source = body.source()
        val mediaType = when {
            source.rangeEquals(0, RIFF) && source.rangeEquals(8, WEBP) -> "image/webp"
            body.contentType()?.type == "image" -> body.contentType().toString()
            else -> throw PageFailure("сервер вернул ответ без изображения")
        }
        zip.putNextEntry(ZipEntry(index.toString()).apply { comment = mediaType })
        var size = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = source.read(buffer)
            if (count == -1) break
            zip.write(buffer, 0, count)
            size += count
        }
        val expected = body.contentLength()
        if (size == 0L || (expected >= 0 && size != expected)) throw PageFailure("изображение загружено не полностью")
        zip.closeEntry()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val fragment = request.url.fragment ?: return chain.proceed(request)
        val page = cachePage.matchEntire(fragment) ?: return chain.proceed(request)
        val dir = chapterDir(page.groupValues[1])
        val index = page.groupValues[2].toIntOrNull() ?: throw IOException("Некорректный номер страницы ExManga.")
        val archive = legacy(dir)
        val file = if (archive.isFile) archive else dir.resolve(index.toString())
        if (!file.isFile) {
            val download = active[dir]
            download?.await(index, chain)
            if (!file.isFile) throw download?.error ?: cooldown(dir) ?: IOException("Кэш главы ExManga очищен. Откройте главу заново.")
        }
        if (dir != chapterDir(page.groupValues[1])) throw IOException("Учётная запись ExManga изменилась.")
        val zip = ZipFile(file)
        try {
            val entry = zip.getEntry(page.groupValues[2]) ?: throw IOException("В кэше ExManga отсутствует страница.")
            val mediaType = entry.comment ?: throw IOException("Неизвестный формат изображения в кэше ExManga.")
            val stream = object : FilterInputStream(zip.getInputStream(entry)) {
                override fun close() = zip.close()
            }
            touch(if (file == archive) file else dir)
            return Response.Builder()
                .request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", mediaType)
                .body(stream.source().buffer().asResponseBody(mediaType.toMediaTypeOrNull(), entry.size))
                .build()
        } catch (e: Exception) {
            zip.close()
            throw e
        }
    }

    private class PageFailure(message: String, val httpCode: Int? = null) : IOException(message)

    private fun touch(file: File) {
        val now = System.currentTimeMillis()
        if (now - file.lastModified() >= 120_000L) file.setLastModified(now)
    }

    @Synchronized
    private fun trim(current: File) {
        val oldest = System.currentTimeMillis() - 1.days.inWholeMilliseconds
        var bytes = 0L
        val entries = directory.listFiles().orEmpty().map { it to if (it == current) Long.MAX_VALUE else it.lastModified() }
        for ((entry, modified) in entries.sortedByDescending { it.second }) {
            val files = entry.listFiles() ?: arrayOf(entry)
            val size = files.sumOf { it.length() }
            if (entry != current && !active.containsKey(entry) && (modified < oldest || bytes + size > MAX_BYTES)) {
                files.forEach { it.delete() }
                entry.delete()
            } else {
                bytes += size
            }
        }
    }

    private companion object {
        val cachePage = Regex("""ex-cache/([a-f0-9]{64})/(\d+)""")
        val RIFF = "RIFF".encodeUtf8()
        val WEBP = "WEBP".encodeUtf8()
        const val MAX_BYTES = 256L * 1024 * 1024
    }
}

internal class ExMangaChapterMissingException(cause: Throwable? = null) : IOException("Глава пока не найдена в ExManga", cause)
