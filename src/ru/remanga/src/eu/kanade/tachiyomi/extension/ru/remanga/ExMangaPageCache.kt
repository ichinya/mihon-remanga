package eu.kanade.tachiyomi.extension.ru.remanga

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.time.Duration.Companion.days

internal class ExMangaPageCache(private val directory: File) : Interceptor {
    private val downloadLock = Mutex()

    fun isAvailable(url: HttpUrl): Boolean {
        val page = url.fragment?.let(cachePage::matchEntire) ?: return false
        return File(directory, "${page.groupValues[1]}.zip").isFile
    }

    suspend fun preload(links: List<HttpUrl>, account: String, fetch: suspend (HttpUrl) -> Response): List<HttpUrl> {
        if (links.isEmpty()) return emptyList()
        val key = Buffer().apply {
            writeUtf8(account).writeByte(0)
            links.forEach { writeUtf8(it.toString()).writeByte(0) }
        }.readByteString().sha256().hex()
        val archive = File(directory, "$key.zip")
        withContext(Dispatchers.IO) {
            downloadLock.withLock {
                if (!archive.isFile) {
                    Files.createDirectories(directory.toPath())
                    val pending = File.createTempFile("chapter-", ".part", directory)
                    try {
                        writeChapter(pending, links, fetch)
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

    private suspend fun writeChapter(file: File, links: List<HttpUrl>, fetch: suspend (HttpUrl) -> Response) {
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            val buffer = ByteArray(32 * 1024)
            links.forEachIndexed { index, link ->
                currentCoroutineContext().ensureActive()
                try {
                    fetch(link).use { writePage(it, zip, index, buffer) }
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    val failure = e as? PageFailure
                    // The first file is a banner. A missing second file means the chapter is unavailable.
                    if (index == 1 && failure?.httpCode == 404) throw ExMangaChapterMissingException(failure)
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
        val file = File(directory, "${page.groupValues[1]}.zip")
        if (!file.isFile) throw IOException("Кэш главы ExManga очищен. Откройте главу заново.")
        val zip = ZipFile(file)
        try {
            val entry = zip.getEntry(page.groupValues[2]) ?: throw IOException("В кэше ExManga отсутствует страница.")
            val mediaType = entry.comment ?: throw IOException("Неизвестный формат изображения в кэше ExManga.")
            val stream = object : FilterInputStream(zip.getInputStream(entry)) {
                override fun close() = zip.close()
            }
            file.setLastModified(System.currentTimeMillis())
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

    private fun trim(current: File) {
        val oldest = System.currentTimeMillis() - 1.days.inWholeMilliseconds
        var bytes = current.length()
        directory.listFiles().orEmpty().filter { it != current }.sortedByDescending { it.lastModified() }.forEach { file ->
            if (file.extension == "zip") bytes += file.length()
            if (file.lastModified() < oldest || (file.extension == "zip" && bytes > MAX_BYTES)) file.delete()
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
