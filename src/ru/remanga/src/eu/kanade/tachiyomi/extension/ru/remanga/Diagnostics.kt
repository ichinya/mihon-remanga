package eu.kanade.tachiyomi.extension.ru.remanga

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import keiyoushi.utils.applicationContext
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.cert.CertPathValidatorException
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Structured diagnostics log: JSONL files, one per day (`logs/2026-11-03.jsonl`,
 * one entry object per line). Entry fields: id, ts, level (INFO|ERROR), source
 * (remanga|exmanga|…), manga, chapter, ver, reader, readerVer, msg.
 * Only accepted or previously stored IDs are removed from the local log.
 */
internal object Diagnostics {

    private const val LOG_SERVER = "https://logging.tw1.ru/api.php"
    private const val MAX_MSG_LEN = 4000
    private val signedUrlParameter = Regex("""([?&]sign=)[^&#\s]+""", RegexOption.IGNORE_CASE)
    private const val UPLOAD_THROTTLE_MS = 5 * 60_000L
    private const val TOAST_INTERVAL_MS = 60_000L

    @Volatile
    var autoUploadEnabled = false

    private val log by lazy { DiagnosticLog(logsDir(), legacyLogsDir()) }
    private val logClient by lazy { OkHttpClient() }
    private val uploading = java.util.concurrent.atomic.AtomicBoolean()

    private val lock = Any()
    private var lastToastAt = 0L
    private var lastUploadAt = 0L

    private val tsFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun logsDir(): File = legacyLogsDir().resolve("remanga")

    private fun legacyLogsDir(): File = File(
        applicationContext.getExternalFilesDir(null) ?: applicationContext.filesDir,
        "logs",
    )

    @Synchronized
    fun deviceId(): String {
        val prefs = applicationContext.getSharedPreferences("remanga_diagnostics", 0)
        return prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("device_id", it).apply()
        }
    }

    private val reader by lazy { ReaderInfo.current() }

    private fun deviceName(): String = reader.deviceName {
        "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE}"
    }

    /** The host app's PackageInfo is Mihon's, not ours; read the version baked at build time. */
    fun selfVersion(): String = "remanga-v" + runCatching {
        eu.kanade.tachiyomi.extension.BuildConfig.EXT_VERSION
    }.getOrDefault("?")

    // ============================== запись ==============================

    fun error(msg: String, source: String? = null, manga: String? = null, chapter: String? = null) {
        val safeMessage = signedUrlParameter.replace(msg) { "${it.groupValues[1]}<redacted>" }
        val result = runCatching { write("ERROR", safeMessage, source, manga, chapter) }.getOrDefault(LogWrite.FAILED)
        synchronized(lock) {
            saveLastSummary(safeMessage, source, manga, chapter)
            showToast(result)
            if (result != LogWrite.FAILED && autoUploadEnabled) uploadAsync()
        }
    }

    private fun write(level: String, msg: String, source: String?, manga: String?, chapter: String?): LogWrite {
        val version = selfVersion()
        // The deployed log viewer only displays msg. Keep the version visible in older viewers too.
        val versionLine = buildString {
            append("\nВерсия при ошибке: ").append(version)
            if (reader.label.isNotEmpty()) append("\nЧиталка: ").append(reader.label)
        }
        val entry = buildJsonObject {
            put("id", UUID.randomUUID().toString())
            put("ts", System.currentTimeMillis())
            put("level", level)
            put("source", (source ?: "").take(20))
            put("manga", (manga ?: "").take(150))
            put("chapter", (chapter ?: "").take(150))
            put("ver", version)
            put("reader", reader.name)
            put("readerVer", reader.version)
            put("msg", msg.take(MAX_MSG_LEN - versionLine.length) + versionLine)
        }
        return log.append(entry)
    }

    private fun saveLastSummary(msg: String, source: String?, manga: String?, chapter: String?) {
        runCatching {
            val where = buildString {
                if (!source.isNullOrBlank()) append("[$source] ")
                if (!manga.isNullOrBlank()) append(manga)
                if (!chapter.isNullOrBlank()) append(" / ").append(chapter)
                if (isNotEmpty()) append(": ")
            }
            applicationContext.getSharedPreferences("remanga_diagnostics", 0)
                .edit()
                .putString("last_error_summary", "$where$msg".take(300))
                .apply()
        }
    }

    // ============================== просмотр/экспорт ==============================

    fun lastSummary(): String? = runCatching {
        applicationContext.getSharedPreferences("remanga_diagnostics", 0)
            .getString("last_error_summary", null)
    }.getOrNull()

    /** JSONL entries converted to a readable txt block for the share button. */
    fun exportTxt(): String = log.recentText { e ->
        val ts = e["ts"]?.jsonPrimitive?.longOrNull ?: 0L
        val timeStr = LocalDateTime.ofInstant(Instant.ofEpochMilli(ts), java.time.ZoneId.systemDefault()).format(tsFormat)
        val level = e["level"]?.jsonPrimitive?.content ?: "?"
        val source = e["source"]?.jsonPrimitive?.content.orEmpty()
        val manga = e["manga"]?.jsonPrimitive?.content.orEmpty()
        val chapter = e["chapter"]?.jsonPrimitive?.content.orEmpty()
        val msg = e["msg"]?.jsonPrimitive?.content.orEmpty()
        buildString {
            append(timeStr).append(' ').append(level)
            if (source.isNotEmpty()) append(" [").append(source).append(']')
            if (manga.isNotEmpty()) {
                append(' ').append(manga)
                if (chapter.isNotEmpty()) append(" / ").append(chapter)
            }
            if (msg.isNotEmpty()) append(": ").append(msg)
        }
    }.ifEmpty { "Лог пуст — записей нет." }

    fun clear(): Boolean = runCatching {
        if (!log.clear()) return false
        applicationContext.getSharedPreferences("remanga_diagnostics", 0)
            .edit()
            .remove("last_error_summary")
            .apply()
        true
    }.getOrDefault(false)

    // ============================== отправка ==============================

    /** Fire-and-forget upload, throttled to once per 5 minutes for the automatic mode. */
    private fun uploadAsync() {
        val now = System.currentTimeMillis()
        if (now - lastUploadAt < UPLOAD_THROTTLE_MS) return
        lastUploadAt = now
        CoroutineScope(Dispatchers.IO).launch { uploadNow() }
    }

    fun uploadNow(): String {
        if (!uploading.compareAndSet(false, true)) return "Отправка уже выполняется."
        try {
            val url = LOG_SERVER.toHttpUrl().newBuilder()
                .addQueryParameter("action", "upload")
                .addQueryParameter("device", deviceId())
                .addQueryParameter("model", deviceName())
                .addQueryParameter("ver", selfVersion())
                .addQueryParameter("reader", reader.name)
                .addQueryParameter("readerVer", reader.version)
                .build()
            return log.upload { bytes ->
                val request = Request.Builder().url(url)
                    .post(bytes.toRequestBody("application/octet-stream".toMediaType())).build()
                logClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 422) throw IOException("HTTP ${resp.code}")
                    resp.parseAs<LogReceipt>()
                }
            }
        } catch (_: Exception) {
            return "Не удалось подтвердить отправку. Неотправленные записи сохранены."
        } finally {
            uploading.set(false)
        }
    }

    // ============================== утилиты ==============================

    /** Fire-and-forget analytics ping: device, version and usage counters. */
    fun pingAsync(mangas: Int, chapters: Int) {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                val body = FormBody.Builder()
                    .add("action", "ping")
                    .add("device", deviceId())
                    .add("model", deviceName())
                    .add("ver", selfVersion())
                    .add("reader", reader.name)
                    .add("readerVer", reader.version)
                    .add("mangas", mangas.toString())
                    .add("chapters", chapters.toString())
                    .build()
                logClient.newCall(Request.Builder().url(LOG_SERVER).post(body).build()).execute().close()
            }
        }
    }

    /** Detailed network failure: DNS resolution, available certificate path and exception chain. */
    fun failure(request: Request, error: Throwable? = null, note: String? = null) {
        val source = when {
            request.url.host.contains("exmanga") -> "exmanga"
            request.url.host.contains("remanga") || request.url.isImageCdn -> "remanga"
            else -> null
        }
        val msg = buildString {
            append(request.method).append(' ').append(request.url.forDiagnostics())
            runCatching {
                InetAddress.getAllByName(request.url.host).joinToString { it.hostAddress ?: "?" }
            }.getOrNull()?.let { append("\nDNS: ").append(it) }
            if (note != null) append("\n").append(note)
            var cause: Throwable? = error
            while (cause != null) {
                append("\n").append(cause.javaClass.name).append(": ").append(cause.message)
                cause = cause.cause
            }
            certificateDetails(error)?.let { append("\nCERT PATH: ").append(it) }
        }
        val chapter = request.tag(ExLogChapter::class.java)
        val context = request.tag(TitleContext::class.java)
        error(msg, if (chapter == null) source else "exmanga", chapter?.dir ?: context?.manga, chapter?.name ?: context?.chapter)
    }

    private fun showToast(result: LogWrite) {
        val now = System.currentTimeMillis()
        if (now - lastToastAt < TOAST_INTERVAL_MS) return
        lastToastAt = now
        Handler(Looper.getMainLooper()).post {
            runCatching {
                Toast.makeText(
                    applicationContext,
                    when (result) {
                        LogWrite.SAVED -> "Remanga: ошибка сохранена в лог (настройки источника → Диагностика)"
                        LogWrite.ROTATED -> "Remanga: ошибка сохранена. Из-за лимита удалены старые записи за сегодня."
                        LogWrite.FAILED -> "Remanga: не удалось записать ошибку в журнал."
                    },
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
}

// Android may include the failed path in the original exception. Never reconnect for diagnostics.
internal fun certificateDetails(error: Throwable?): String? {
    val path = generateSequence(error) { it.cause }
        .filterIsInstance<CertPathValidatorException>()
        .firstNotNullOfOrNull { it.certPath } ?: return null
    return path.certificates.filterIsInstance<X509Certificate>()
        .joinToString("\n") { cert ->
            "subject=\"${cert.subjectX500Principal.name}\"" +
                " issuer=\"${cert.issuerX500Principal.name}\"" +
                " notAfter=${cert.notAfter}"
        }.ifEmpty { null }
}

internal enum class ExChapterAuthRequest { INITIAL, RECOVERY }
internal class ExLogChapter(val dir: String, val name: String)
internal class TitleContext(val manga: String? = null, val chapter: String? = null)
internal object TitleLookup

private fun HttpUrl.forDiagnostics(): HttpUrl {
    val clean = newBuilder().username("").password("").fragment(null).query(null)
    for (index in 0 until querySize) {
        val name = queryParameterName(index)
        val value = queryParameterValue(index)
        val numeric = name in setOf("id", "branch_id", "page", "count", "expires") && value?.toLongOrNull() != null
        clean.addQueryParameter(name, if (numeric) value else "<redacted>")
    }
    return clean.build()
}

/**
 * Outermost source interceptor: records the outcome the user actually sees, after the
 * image-CDN fallback has retried, including failures while reading a successful response.
 */
internal object DiagnosticsInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        // Personal catalog URLs contain a user ID or private bookmark list IDs.
        if (request.tag(BookmarkRequest::class.java) != null) return chain.proceed(request)
        val authRequest = request.tag(ExChapterAuthRequest::class.java)
        val recovery = authRequest == ExChapterAuthRequest.RECOVERY
        val trace = request.tag(RequestTrace::class.java) ?: RequestTrace()
        trace.call = chain.call()
        val response = try {
            chain.proceed(request.newBuilder().tag(RequestTrace::class.java, trace).build())
        } catch (e: IOException) {
            if (!recovery && e !is RetryLaterException && !trace.isCanceled(e)) Diagnostics.failure(request, error = e, note = trace.describe(e))
            throw e
        }

        if (response.code == 401 && (authRequest == ExChapterAuthRequest.INITIAL || isExHistory(request))) return response
        if (response.code == 404 && request.tag(TitleLookup::class.java) != null) return response
        when {
            response.code >= 400 -> if (!recovery) Diagnostics.failure(response.request, note = response.failureSummary())
            request.url.host.contains("remanga") &&
                !recovery && response.headers["Content-Type"].orEmpty().contains("text/html") ->
                Diagnostics.failure(
                    request,
                    note = "HTTP ${response.code} · получен HTML вместо API/изображения" +
                        " (DDoS-Guard: гео-блок или перехват)",
                )
            response.isSuccessful -> return trace.watchBody(response) { error ->
                if (!recovery) {
                    Diagnostics.failure(response.request, error, trace.describe(error))
                } else if (request.method == "GET") {
                    // Login-body failures are reported by the caller. A retried chapter is read later.
                    Diagnostics.error("Повтор GET /chapter: ${error.javaClass.simpleName}. ${trace.describe(error)}", source = "exmanga")
                }
            }
        }
        return response
    }

    // A 401 from the ExManga history endpoint is expected when the reader has no account —
    // the chapter list still loads with locked chapters, so it is not worth reporting.
    private fun isExHistory(request: Request): Boolean = request.url.host.contains("exmanga") && request.url.encodedPath.contains("/manga/history")
}

internal fun Response.failureSummary(): String = buildString {
    append("HTTP ").append(code)
    if (!request.url.isRemangaApi || (code !in listOf(403, 429) && code !in 500..599)) return@buildString
    val type = body.contentType()
    append("; Content-Type=").append(type?.let { "${it.type}/${it.subtype}" } ?: "отсутствует")
    // Free-form headers and error messages can contain identifiers. Only record recognized values.
    val server = header("Server")?.substringBefore('/')?.lowercase()
    if (server != null) append("; Server=").append(if (server in setOf("ddos-guard", "cloudflare", "nginx", "openresty", "envoy", "apache")) server else "другой")
    retryAfterSeconds()?.let { append("; Retry-After=").append(it) }
    if (type?.subtype?.endsWith("json") == true) {
        val obj = runCatching { Json.parseToJsonElement(peekBody(4096).string()) as? JsonObject }.getOrNull()
        val category = ((obj?.get("detail") as? JsonObject)?.get("code") ?: obj?.get("code")) as? JsonPrimitive
        when (category?.content) {
            null -> Unit
            "permission_denied", "forbidden", "not_authenticated", "authentication_failed", "rate_limited", "throttled", "access_denied" ->
                append("; code=").append(category.content)
            else -> append("; code=другой")
        }
    }
}
