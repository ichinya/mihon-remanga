package eu.kanade.tachiyomi.extension.ru.remanga

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.time.Duration.Companion.days

private val bannerPath = Regex("""/storage/_/exmanga\d+\.(?:jpe?g|png|webp)""", RegexOption.IGNORE_CASE)

internal val HttpUrl.isExMangaBanner: Boolean
    get() = bannerPath.matches(encodedPath)

internal class ExMangaPageCache(private val directory: File, private val account: () -> String) : Interceptor {
    private val downloads = KeyedMutex<String>()

    private fun archiveFile(key: String) = File(directory, "${account().encodeUtf8().sha256().hex()}-$key.zip")

    fun isAvailable(url: HttpUrl): Boolean {
        val page = url.fragment?.let(cachePage::matchEntire) ?: return false
        val archive = archiveFile(page.groupValues[1])
        if (!archive.isFile) return false
        // Older versions could cache a chapter consisting of just the shared banner.
        return !url.isExMangaBanner || try {
            ZipFile(archive).use { it.size() > 1 }
        } catch (_: IOException) {
            false
        }
    }

    suspend fun preload(links: List<HttpUrl>, chapter: String, fetch: suspend (HttpUrl) -> Response): List<HttpUrl> {
        val firstContent = links.indexOfFirst { !it.isExMangaBanner }
        if (firstContent < 0) throw ExMangaChapterMissingException()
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
        val archive = archiveFile(key)
        withContext(Dispatchers.IO) {
            downloads.withLock(archive.name) {
                if (!archive.isFile) {
                    Files.createDirectories(directory.toPath())
                    val pending = File.createTempFile("chapter-", ".part", directory)
                    try {
                        writeChapter(pending, links, firstContent, fetch)
                        currentCoroutineContext().ensureActive()
                        Files.move(pending.toPath(), archive.toPath(), ATOMIC_MOVE)
                    } finally {
                        pending.delete()
                    }
                }
                archive.setLastModified(System.currentTimeMillis())
                trim(archive)
            }
        }
        return links.mapIndexed { index, link ->
            // Fragments are local to the reader. Keep the signed URL intact.
            link.newBuilder().fragment("ex-cache/$key/$index").build()
        }
    }

    private suspend fun writeChapter(file: File, links: List<HttpUrl>, firstContent: Int, fetch: suspend (HttpUrl) -> Response) {
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            val buffer = ByteArray(32 * 1024)
            // Fetch the first manga page first. ZIP entries and the reader still use the manifest order.
            val order = if (firstContent == 0) links.indices else listOf(firstContent) + links.indices.filter { it != firstContent }
            for (index in order) {
                val link = links[index]
                currentCoroutineContext().ensureActive()
                try {
                    fetch(link).use { writePage(it, zip, index, buffer) }
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    val failure = e as? PageFailure
                    if (failure?.httpCode == 404 && index == firstContent) {
                        throw ExMangaChapterMissingException(failure)
                    }
                    val page = "Страница ${index + 1} из ${links.size} (${link.pathSegments.last()})"
                    val reason = failure?.message ?: "не удалось загрузить или сохранить файл (${e.javaClass.simpleName})"
                    throw IOException("ExManga: $page — $reason", e)
                }
            }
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
        val file = archiveFile(page.groupValues[1])
        if (!file.isFile) throw IOException("Кэш главы ExManga очищен. Откройте главу заново.")
        val zip = ZipFile(file)
        try {
            val entry = zip.getEntry(page.groupValues[2]) ?: throw IOException("В кэше ExManga отсутствует страница.")
            val mediaType = entry.comment ?: throw IOException("Неизвестный формат изображения в кэше ExManga.")
            val stream = object : FilterInputStream(zip.getInputStream(entry)) {
                override fun close() = zip.close()
            }
            val now = System.currentTimeMillis()
            if (now - file.lastModified() >= 120_000L) file.setLastModified(now)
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

    @Synchronized
    private fun trim(current: File) {
        val oldest = System.currentTimeMillis() - 1.days.inWholeMilliseconds
        var bytes = current.length()
        val others = directory.listFiles().orEmpty().filter { it != current }
        others.filter { it.lastModified() < oldest }.forEach { it.delete() }
        others.filter { it.extension == "zip" && it.lastModified() >= oldest }
            .sortedByDescending { it.lastModified() }.forEach { file ->
                if (bytes + file.length() > MAX_BYTES) file.delete() else bytes += file.length()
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
