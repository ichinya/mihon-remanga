package eu.kanade.tachiyomi.extension.ru.remanga

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.extension.BuildConfig
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.KeiSource
import keiyoushi.utils.applicationContext
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

@Source
abstract class ReManga :
    KeiSource(),
    ConfigurableSource {

    private val storedPreferences by getPreferencesLazy()
    private val preferences by lazy {
        storedPreferences.apply {
            if (!getBoolean(EX_API_MIGRATED_PREF, false)) {
                val saved = getString(EX_DOMAIN_PREF, null)?.trim()?.trimEnd('/')
                edit().apply {
                    if (saved.isNullOrEmpty() || saved == LEGACY_EX_DOMAIN) {
                        putString(EX_DOMAIN_PREF, DEFAULT_EX_DOMAIN)
                        remove(EX_TOKEN_PREF)
                    }
                    putBoolean(EX_API_MIGRATED_PREF, true)
                }.apply()
            }
        }
    }

    private val showLocked get() = preferences.getBoolean(SHOW_LOCKED_PREF, true)

    private val showFreeDate get() = preferences.getBoolean(SHOW_FREE_DATE_PREF, true)

    private val useExManga get() = preferences.getBoolean(EX_PAID_PREF, true)

    private val exPageCache by lazy { ExMangaPageCache(applicationContext.cacheDir.resolve("remanga-ex-pages")) }
    private val exChapterLoader by lazy { ExMangaChapterLoader(exPageCache::isAvailable) }

    private val exMangaDomain: String
        get() = preferences.getString(EX_DOMAIN_PREF, DEFAULT_EX_DOMAIN)?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_EX_DOMAIN

    private fun exHeaders(accept: String = "application/json"): okhttp3.Headers = okhttp3.Headers.Builder()
        .set("User-Agent", "Remanga/${BuildConfig.EXT_VERSION}")
        .set("Accept", accept)
        .set("Referer", "$baseUrl/")
        .apply {
            preferences.getString(EX_TOKEN_PREF, null)?.takeIf { it.isNotBlank() }?.let {
                set("Authorization", "Bearer $it")
            }
        }
        .build()

    private sealed interface ExLogin {
        data object Cached : ExLogin
        data object Authenticated : ExLogin
        class Failed(val reason: String, val readerMessage: String = reason) : ExLogin
    }

    /**
     * Some ExManga chapters require an account. Logs in with the stored email/password once and
     * caches the token. [retryOnAuthFailure] clears a rejected token and logs in again.
     */
    private suspend fun ensureExToken(retryOnAuthFailure: Boolean = false, authRequest: ExChapterAuthRequest? = null): ExLogin {
        if (retryOnAuthFailure) {
            preferences.edit().remove(EX_TOKEN_PREF).apply()
        } else if (!preferences.getString(EX_TOKEN_PREF, null).isNullOrBlank()) {
            return ExLogin.Cached
        }
        val email = preferences.getString(EX_EMAIL_PREF, null)?.trim().orEmpty()
        val password = preferences.getString(EX_PASSWORD_PREF, null).orEmpty()
        if (email.isEmpty() || password.isEmpty()) {
            val missing = listOfNotNull("email".takeIf { email.isEmpty() }, "пароль".takeIf { password.isEmpty() })
            val message = "Для входа в ExManga заполните ${missing.joinToString(" и ")} в настройках источника."
            return ExLogin.Failed(message)
        }
        val trace = RequestTrace()
        return try {
            val request = Request.Builder().url("$exMangaDomain/auth/login").headers(exHeaders())
                .post(ExLoginDto(email, password).toJsonRequestBody())
                .tag(ExChapterAuthRequest::class.java, authRequest)
                .tag(RequestTrace::class.java, trace)
                .build()
            client.newCall(request).await().use { resp ->
                val failureCode = resp.authFailureCode()
                val status = "POST /auth/login → ${resp.authStatus(failureCode)}"
                if (!resp.isSuccessful) {
                    val message = loginRejection(failureCode, "Не удалось войти в ExManga (HTTP ${resp.code}).")
                    return ExLogin.Failed(status, message)
                }
                val body = try {
                    resp.parseAs<ExAuthResponseDto>()
                } catch (_: SerializationException) {
                    return ExLogin.Failed("$status, ответ не соответствует формату входа.", "Не удалось прочитать ответ ExManga на запрос входа.")
                }
                if (body.success == false) {
                    val reason = authErrorCode(body.data) ?: "success=false"
                    val message = loginRejection(reason, "ExManga отклонила запрос входа.")
                    return ExLogin.Failed("$status, сервер отклонил вход ($reason).", message)
                }
                val value = when (val data = body.data) {
                    is JsonObject -> data["token"] ?: data["accessToken"] ?: data["access_token"] ?: data["jwt"]
                    else -> data
                }
                val token = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                if (token.isNullOrBlank()) return ExLogin.Failed("$status, в ответе нет токена.", "В ответе ExManga нет токена для входа.")
                preferences.edit().putString(EX_TOKEN_PREF, token).apply()
                ExLogin.Authenticated
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            if (trace.isCanceled(e)) throw e
            ExLogin.Failed("POST /auth/login: ${e.javaClass.simpleName}. ${trace.describe(e)}", "Не удалось завершить вход в ExManga из-за ошибки сети.")
        } catch (_: IllegalArgumentException) {
            ExLogin.Failed("Не удалось сформировать запрос входа в ExManga.")
        }
    }

    private fun loginRejection(reason: String?, fallback: String): String = if (reason == "invalid_credentials") {
        "ExManga отклонила данные для входа. Проверьте email и пароль в настройках источника."
    } else {
        fallback
    }

    /** Extracts the human-readable reason from an ExManga error body ("data" field), if present. */
    private fun exReason(resp: Response): String = runCatching {
        val data = resp.parseAs<ExAuthResponseDto>().data
        (data as? JsonPrimitive)?.content ?: "HTTP ${resp.code}"
    }.getOrDefault("HTTP ${resp.code}")

    private fun HttpUrl.titleDir(storedKey: Boolean = false): String? {
        val parts = pathSegments
        val dir = when {
            parts.first() == "manga" || parts.first() == "titles" -> parts.getOrNull(1)
            parts.take(2) == listOf("api", "titles") -> parts.getOrNull(2)
            parts.take(3) == listOf("api", "v2", "titles") -> parts.getOrNull(3)
            storedKey && parts.drop(1).all { it.isEmpty() } -> parts.first()
            else -> null
        }
        return dir?.takeIf { it.isNotBlank() && '/' !in it }
    }

    private fun SManga.storedUrl(): HttpUrl = baseUrl.toHttpUrl().resolve(url)
        ?: throw IllegalArgumentException("Не удалось прочитать адрес тайтла ReManga.")

    // Bare catalogue keys are slugs, even when they look numeric.
    private fun HttpUrl.legacyId(dir: String): Long? = if (pathSegments.take(2) == listOf("api", "titles")) dir.toLongOrNull() else null

    private fun knownDir(id: Long): String? = preferences.getString("legacy_title_dir_$id", null)

    private suspend fun resolveLegacyTitle(id: Long, name: String): Pair<String, TitleContentDto> {
        val prefKey = "legacy_title_dir_$id"
        knownDir(id)?.let { dir ->
            val title = findTitle(dir)
            if (title?.id == id) return dir to title
            preferences.edit().remove(prefKey).apply()
        }
        if (name.isNotBlank()) {
            var page = 1
            do {
                val results = searchTitles(page, name)
                val match = results.results.firstOrNull { it.id == id && it.dir.isNotBlank() }
                if (match != null) {
                    val title = findTitle(match.dir)
                    if (title?.id == id) {
                        preferences.edit().putString(prefKey, match.dir).apply()
                        return match.dir to title
                    }
                }
                page++
            } while (results.results.isNotEmpty() && page <= (results.meta?.totalPages ?: 0))
        }
        throw Exception("Не удалось найти тайтл с прежним ID $id. Откройте поиск по названию через WebView.")
    }

    /** Remembers distinct titles touched in this installation (usage analytics). */
    private fun trackManga(dir: String) {
        val dirs = preferences.getStringSet(STAT_MANGA_PREF, emptySet())?.toMutableSet() ?: return
        if (dirs.add(dir)) {
            preferences.edit().putStringSet(STAT_MANGA_PREF, dirs).apply()
        }
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = limitSourceRequests { exMangaDomain.toHttpUrl().host }
        .apply { interceptors().add(0, exPageCache) }
        .addGlobalSignR46TrustAnchor()
        .addInterceptor(DiagnosticsInterceptor)
        .addNetworkInterceptor(RequestTrace.networkInterceptor)
        .addInterceptor(ImageCdnFallbackInterceptor)
        .addInterceptor(HostBackoffInterceptor())
        .also {
            Diagnostics.autoUploadEnabled = preferences.getBoolean(AUTO_UPLOAD_PREF, false)
            // Пинг аналитики при первом обращении к источнику после запуска приложения.
            CoroutineScope(Dispatchers.IO).launch {
                Diagnostics.pingAsync(
                    mangas = preferences.getStringSet(STAT_MANGA_PREF, emptySet())?.size ?: 0,
                    chapters = preferences.getInt(STAT_CHAPTERS_PREF, 0),
                )
            }
        }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = SHOW_LOCKED_PREF
            title = "Show locked chapters"
            summary = "Show paid chapters that require a purchase or premium subscription"
            setDefaultValue(true)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = SHOW_FREE_DATE_PREF
            title = "Show free publication date"
            summary = "Show the date when locked chapters become free to read"
            setDefaultValue(true)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = EX_PAID_PREF
            title = "Читать платные главы через ExManga"
            summary = "Платные главы, имеющиеся на сестринском сайте ExManga, открываются оттуда"
            setDefaultValue(true)
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = EX_DOMAIN_PREF
            title = "Адрес API ExManga"
            summary = "По умолчанию $DEFAULT_EX_DOMAIN"
            setDefaultValue(DEFAULT_EX_DOMAIN)
            setOnPreferenceChangeListener { _, newValue ->
                val url = (newValue as? String)?.trim()?.trimEnd('/') ?: return@setOnPreferenceChangeListener false
                if (url.isNotEmpty() && url.toHttpUrlOrNull()?.isHttps != true) return@setOnPreferenceChangeListener false
                if (url.ifEmpty { DEFAULT_EX_DOMAIN } != exMangaDomain) preferences.edit().remove(EX_TOKEN_PREF).apply()
                true
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = EX_EMAIL_PREF
            title = "ExManga: email аккаунта"
            summary = "Нужен для платных глав, закрытых аккаунтом"
            setDefaultValue("")
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().remove(EX_TOKEN_PREF).apply()
                newValue is String
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = EX_PASSWORD_PREF
            title = "ExManga: пароль аккаунта"
            summary = if (preferences.getString(EX_TOKEN_PREF, null) != null) "вход выполнен" else "не задан"
            setDefaultValue("")
            setOnBindEditTextListener { it.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().remove(EX_TOKEN_PREF).apply()
                newValue is String
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = EX_NAME_PREF
            title = "ExManga: имя для регистрации"
            summary = "До 12 символов — только если аккаунта ещё нет"
            setDefaultValue("")
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = AUTO_UPLOAD_PREF
            title = "Автоотправка логов на сервер"
            summary = "При ошибке лог сам уходит на logging.tw1.ru (не чаще раза в 5 минут)"
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, newValue ->
                Diagnostics.autoUploadEnabled = newValue as Boolean
                true
            }
        }.also(screen::addPreference)

        addDiagnosticsPreferences(screen)
    }

    // The keiyoushi stubs only expose DialogPreference subclasses with a Context ctor, and tapping
    // any of them opens its dialog (crashing if the row has no key). Plain Preference — no dialog,
    // pure click handling — is only present in the app at runtime, so build it reflectively.
    private fun addDiagnosticsPreferences(screen: PreferenceScreen) {
        val context = screen.context

        fun actionPreference(key: String, title: String, summary: String, action: () -> Unit) {
            val preference = runCatching {
                Preference::class.java.getConstructor(Context::class.java).newInstance(context) as Preference
            }.getOrNull() ?: return
            preference.apply {
                this.key = key
                this.title = title
                this.summary = summary
                setOnPreferenceClickListener {
                    action()
                    true
                }
            }
            screen.addPreference(preference)
        }

        actionPreference(
            key = "diagnostics_last_error",
            title = "Последняя ошибка",
            summary = Diagnostics.lastSummary() ?: "ошибок не зафиксировано",
            action = {},
        )
        actionPreference(
            key = "diagnostics_share_log",
            title = "Лог диагностики — поделиться",
            summary = "Папка: ${Diagnostics.logsDir()}",
            action = { shareLog(context) },
        )
        actionPreference(
            key = "diagnostics_upload",
            title = "Отправить лог на сервер",
            summary = "https://logging.tw1.ru/ — сразу, без ожидания",
        ) {
            Toast.makeText(context, "Отправка…", Toast.LENGTH_SHORT).show()
            CoroutineScope(Dispatchers.IO).launch {
                val (ok, msg) = Diagnostics.uploadNow()
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
        actionPreference(
            key = "diagnostics_clear_log",
            title = "Очистить лог диагностики",
            summary = "Удаляет все сохранённые записи",
            action = {
                Diagnostics.clear()
                Toast.makeText(context, "Лог очищен", Toast.LENGTH_SHORT).show()
            },
        )
        actionPreference(
            key = "exmanga_register",
            title = "Зарегистрироваться в ExManga",
            summary = "Создаёт аккаунт по имени/email/паролю выше и входит в него",
        ) { registerExAccount(context) }
    }

    private fun shareLog(context: Context) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Remanga diagnostics log")
            putExtra(Intent.EXTRA_TEXT, Diagnostics.exportTxt())
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Лог диагностики Remanga"))
        }
    }

    /**
     * Creates an ExManga account from the name/email/password preferences. Registration is
     * normally done in the browser extension's popup; phone users don't have that, so it is
     * replicated here. The API answers with a JWT in `data` on success, or `success:false`
     * with the reason in `data`.
     */
    private fun registerExAccount(context: Context) {
        val name = preferences.getString(EX_NAME_PREF, null)?.trim().orEmpty()
        val email = preferences.getString(EX_EMAIL_PREF, null)?.trim().orEmpty()
        val password = preferences.getString(EX_PASSWORD_PREF, null).orEmpty()
        if (name.isEmpty() || email.isEmpty() || password.isEmpty()) {
            Toast.makeText(context, "Заполните имя, email и пароль выше", Toast.LENGTH_LONG).show()
            return
        }
        if (name.length > 12 || password.length < 6) {
            Toast.makeText(context, "Имя — до 12 символов, пароль — от 6 символов", Toast.LENGTH_LONG).show()
            return
        }
        preferences.edit().remove(EX_TOKEN_PREF).apply()
        CoroutineScope(Dispatchers.IO).launch {
            val (ok, message) = runCatching {
                client.post(
                    "$exMangaDomain/auth/register",
                    exHeaders(),
                    ExRegisterDto(name, email, password).toJsonRequestBody(),
                    ensureSuccess = false,
                ).use { resp ->
                    if (!resp.isSuccessful) {
                        false to exReason(resp)
                    } else {
                        val body = resp.parseAs<ExAuthResponseDto>()
                        val token = (body.data as? JsonPrimitive)?.content
                        if (body.success == true && !token.isNullOrBlank()) {
                            preferences.edit().putString(EX_TOKEN_PREF, token).apply()
                            true to "Аккаунт создан, вход выполнен"
                        } else {
                            false to "Ошибка: ${(body.data as? JsonPrimitive)?.content ?: "ответ сервера не распознан"}"
                        }
                    }
                }
            }.getOrElse { e -> false to "Ошибка сети: ${e.message?.take(80)}" }
            if (!ok) error("exmanga: register failed: $message")
            withContext(Dispatchers.Main) {
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    override suspend fun getPopularManga(page: Int): MangasPage = fetchCatalogList(page) {
        addQueryParameter("ordering", "-views")
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = fetchCatalogList(page) {
        addQueryParameter("ordering", "-chapter_date")
    }

    override suspend fun getSearchMangaList(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage {
        val trimmed = query.trim()
        // The v2 catalog ignores `query` — text search lives on its own endpoint and ignores filters.
        if (trimmed.isNotEmpty()) return fetchSearchList(page, trimmed)
        return fetchCatalogList(page) {
            filters.firstInstanceOrNull<SortFilter>()?.selected?.takeIf { it.isNotEmpty() }
                ?.let { addQueryParameter("ordering", it) }
            filters.firstInstanceOrNull<TypeFilter>()?.selected?.takeIf { it.isNotEmpty() }
                ?.let { addQueryParameter("type", it) }
            filters.firstInstanceOrNull<AgeRatingFilter>()?.selected?.takeIf { it.isNotEmpty() }
                ?.let { addQueryParameter("age_limit", it) }
        }
    }

    override fun getFilterList(data: JsonElement?): FilterList = filterList()

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val storedUrl = manga.storedUrl()
        val key = requireNotNull(storedUrl.titleDir(storedKey = true)) { "Не удалось прочитать адрес тайтла ReManga." }
        val (dir, title) = storedUrl.legacyId(key)?.let { resolveLegacyTitle(it, manga.title) } ?: (key to fetchTitle(key))
        trackManga(dir)
        val updatedManga = if (fetchDetails) title.toSManga(manga, baseUrl) else manga
        Diagnostics.ctxManga = updatedManga.title
        Diagnostics.ctxChapter = null
        val updatedChapters = if (fetchChapters) fetchChapters(title) else chapters
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private suspend fun fetchTitle(dir: String): TitleContentDto = findTitle(dir)
        ?: throw Exception("ReManga не нашла тайтл по сохранённому адресу. Поищите его по названию. Если найдёте новую карточку, перенесите прогресс через миграцию в Mihon.")

    private suspend fun findTitle(dir: String): TitleContentDto? = client.get(titleApiUrl(dir), ensureSuccess = false).use { response ->
        when {
            response.code == 404 -> null
            response.isSuccessful -> response.parseAs<TitleContentDto>()
            else -> throw Exception("Ошибка загрузки тайтла: HTTP ${response.code}")
        }
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host && url.host != "www.remanga.org" && url.host != API_URL.toHttpUrl().host) return null
        val key = url.titleDir() ?: return null
        val id = url.legacyId(key)
        val dir = if (id == null) key else knownDir(id) ?: return null
        val manga = SManga.create().apply { this.url = dir }
        val title = fetchTitle(dir)
        if (!title.hasData || (id != null && title.id != id)) return null
        return title.toSManga(manga, baseUrl)
    }

    override fun getMangaUrl(manga: SManga): String {
        val storedUrl = manga.storedUrl()
        val key = storedUrl.titleDir(storedKey = true)
        val id = key?.let { storedUrl.legacyId(it) }
        val dir = if (id == null) key else knownDir(id)
        val url = baseUrl.toHttpUrl().newBuilder()
        if (dir == null) return url.addPathSegment("search").addQueryParameter("query", manga.title).build().toString()
        return url.addPathSegment("manga").addPathSegment(dir).addPathSegment("main").build().toString()
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        Diagnostics.ctxChapter = chapter.name
        preferences.edit().putInt(STAT_CHAPTERS_PREF, preferences.getInt(STAT_CHAPTERS_PREF, 0) + 1).apply()
        if (chapter.scanlator == "exmanga") {
            val exId = "$exMangaDomain${chapter.url}".toHttpUrlOrNull()?.queryParameter("id")
            if (exId != null) return fetchExPages(exId, chapter.name)
        }
        // url formats: "/manga/{titleId}ch{chapterId}" (ours + old extension) or "/titles/{dir}?chapter={id}"
        val chapterId = if ("?" in chapter.url) {
            "$baseUrl${chapter.url}".toHttpUrlOrNull()?.queryParameter("chapter")
        } else {
            chapterChapterId(chapter.url)
        } ?: return emptyList()
        val response = client.get(chapterApiUrl(chapterId), ensureSuccess = false)
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            when (code) {
                401 -> throw IOException("ReManga требует входа (HTTP 401). Откройте WebView и войдите в аккаунт ReManga.")
                403 -> throw IOException("ReManga отклонила запрос страниц (HTTP 403). Проверьте доступ к главе на сайте ReManga.")
            }
            return emptyList()
        }
        val detail = response.use { it.parseAs<ChapterDetailDto>() }
        val serverBase = (detail.server?.link ?: "$baseUrl/").trimEnd('/')
        val pages = detail.pages
            .flatten()
            .sortedBy { it.id }
            .mapIndexed { index, page ->
                val link = page.link.takeIf { it.startsWith("http") }
                    ?: (serverBase + "/" + page.link.trimStart('/'))
                Page(index, imageUrl = link)
            }
        if (pages.isEmpty()) {
            throw Exception("Содержимое главы пока недоступно на сервере remanga")
        }
        return pages
    }

    private suspend fun fetchExPages(exId: String, chapterName: String): List<Page> {
        val url = "$exMangaDomain/chapter".toHttpUrl().newBuilder().addQueryParameter("id", exId).build()
        val pages = exChapterLoader.load(url, { preferences.getString(EX_TOKEN_PREF, null) }) {
            downloadExPages(url, chapterName)
        }
        return pages.mapIndexed { index, link ->
            Page(index, url = "/chapter?id=$exId", imageUrl = link.toString())
        }
    }

    private suspend fun downloadExPages(url: HttpUrl, chapterName: String): List<HttpUrl> {
        val response = requestExChapter(url, chapterName)
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            if (code == 404) throw IOException("Главы пока нет в пуле ExManga — зайдите позже")
            throw IOException("ExManga не вернула список страниц главы (HTTP $code).")
        }
        val links = response.use { it.parseAs<ExWrapperDto<List<List<ExPageDto>>>>() }
            .data
            .flatten()
            .map { page ->
                page.link.takeIf { it.isNotBlank() }?.let(url::resolve)
                    ?: throw IOException("ExManga вернула некорректный адрес изображения.")
            }
        if (links.isEmpty()) throw IOException("ExManga вернула пустой список страниц главы.")
        if (links.size == EX_UPDATE_NOTICE_FILES.size &&
            links.map { it.pathSegments.last().lowercase() }.toSet() == EX_UPDATE_NOTICE_FILES
        ) {
            Diagnostics.error("GET /chapter → HTTP ${response.code}, получено уведомление об обновлении клиента.", "exmanga", chapter = chapterName)
            throw IOException("ExManga сообщает, что расширение устарело. Сервис вернул уведомление вместо страниц главы.")
        }
        return exPageCache.preload(links, preferences.getString(EX_TOKEN_PREF, null).orEmpty()) { link ->
            client.newCall(exImageRequest(link)).await()
        }
    }

    private suspend fun requestExChapter(url: HttpUrl, chapter: String): Response {
        val manga = Diagnostics.ctxManga.orEmpty()
        fun request(step: ExChapterAuthRequest, trace: RequestTrace? = null) = Request.Builder().url(url).headers(exHeaders())
            // Each chapter response contains image URLs with a server-issued expiry.
            .cacheControl(CacheControl.FORCE_NETWORK)
            .tag(ExChapterAuthRequest::class.java, step)
            .tag(RequestTrace::class.java, trace)
            .build()

        val first = client.newCall(request(ExChapterAuthRequest.INITIAL)).await()
        if (first.code != 401) return first
        val rejectedAuth = first.request.header("Authorization")
        val firstStatus = first.use { it.authStatus() }
        val tokenState = if (rejectedAuth == null) "без токена" else "с токеном"
        fun report(reason: String) {
            Diagnostics.error("GET /chapter $tokenState → $firstStatus. $reason", "exmanga", manga, chapter)
        }
        val refresh = rejectedAuth != null && rejectedAuth == exHeaders()["Authorization"]
        val loginStep = when (val login = ensureExToken(refresh, ExChapterAuthRequest.RECOVERY)) {
            ExLogin.Cached -> "Использован сохранённый токен."
            ExLogin.Authenticated -> "Вход выполнен, получен токен."
            is ExLogin.Failed -> {
                report(login.reason)
                throw Exception(login.readerMessage)
            }
        }

        val trace = RequestTrace()
        val retry = request(ExChapterAuthRequest.RECOVERY, trace)
        val retryStep = "$loginStep Повтор GET /chapter"
        val response = try {
            client.newCall(retry).await()
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            if (!trace.isCanceled(e)) report("$retryStep: ${e.javaClass.simpleName}. ${trace.describe(e)}")
            throw e
        }
        if (!response.isSuccessful) {
            val retryToken = if (response.request.header("Authorization") == null) "без токена" else "с токеном"
            report("$retryStep $retryToken → ${response.authStatus()}.")
        }
        if (response.code == 401) {
            response.close()
            throw Exception("$loginStep ExManga отказала в доступе к главе (HTTP 401).")
        }
        return response
    }

    private fun Response.authStatus(reason: String? = authFailureCode()): String = if (reason == null) "HTTP $code" else "HTTP $code ($reason)"

    private fun Response.authFailureCode(): String? {
        if (isSuccessful) return null
        val bearer = challenges().firstOrNull { it.scheme.equals("Bearer", ignoreCase = true) }?.authParams?.get("error")
        return authErrorCode(bearer?.let(::JsonPrimitive)) ?: if (body.contentType()?.subtype?.endsWith("json") == true) {
            runCatching { peekBody(4096).use { authErrorCode(it.string().parseAs<JsonObject>()) } }.getOrNull()
        } else {
            null
        }
    }

    // A server message can echo the reader's credentials. Only emit known categories.
    private fun authErrorCode(data: JsonElement?): String? {
        val values = if (data is JsonObject) listOf(data["error"], data["code"], data["data"], data["message"]) else listOf(data)
        return values.firstNotNullOfOrNull { value ->
            when ((value as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()) {
                "invalid_token", "invalid token" -> "invalid_token"
                "token_expired", "token expired" -> "token_expired"
                "insufficient_scope" -> "insufficient_scope"
                "invalid_request" -> "invalid_request"
                "invalid_credentials", "invalid credentials", "неверный логин или пароль" -> "invalid_credentials"
                else -> null
            }
        }
    }

    private suspend fun fetchCatalogList(page: Int, params: HttpUrl.Builder.() -> Unit): MangasPage {
        val dto = client.get(
            "$API_URL/v2/search/catalog/".toHttpUrl().newBuilder()
                .addQueryParameter("page", page.toString())
                .addQueryParameter("count", PAGE_SIZE.toString())
                .apply(params)
                .build(),
        ).parseAs<CatalogDto>()
        val mangas = dto.results.mapNotNull { it.toSManga(baseUrl) }
        return MangasPage(mangas, dto.hasNextPage())
    }

    private suspend fun fetchSearchList(page: Int, query: String): MangasPage {
        val dto = searchTitles(page, query)
        val mangas = dto.results.mapNotNull { it.toSManga(baseUrl) }
        return MangasPage(mangas, dto.hasNextPage())
    }

    private suspend fun searchTitles(page: Int, query: String): SearchDto = client.get(
        "$API_URL/v2/search/".toHttpUrl().newBuilder()
            .addQueryParameter("query", query)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("count", PAGE_SIZE.toString())
            .build(),
    ).parseAs<SearchDto>()

    private suspend fun fetchChapters(title: TitleContentDto): List<SChapter> {
        val exDomain = if (useExManga && title.id != 0L) exMangaDomain else null
        val exChapters = if (exDomain != null) {
            // The history endpoint requires an ExManga account; log in with the stored
            // credentials before requesting it. Without them the chapter list still loads,
            // paid chapters just stay locked.
            ensureExToken()
            runCatching {
                var response = client.get("$exDomain/manga/history?id=${title.id}", exHeaders(), ensureSuccess = false)
                // A cached-but-expired token also yields 401: drop it, log in again, retry once.
                if (response.code == 401 && !preferences.getString(EX_TOKEN_PREF, null).isNullOrBlank() && ensureExToken(retryOnAuthFailure = true) !is ExLogin.Failed) {
                    response.close()
                    response = client.get("$exDomain/manga/history?id=${title.id}", exHeaders(), ensureSuccess = false)
                }
                response.use { response ->
                    when {
                        response.code == 401 -> emptyList()
                        response.isSuccessful ->
                            response.parseAs<ExWrapperDto<List<ExChapterDto>>>().data
                        else -> emptyList()
                    }
                }
            }.getOrElse { emptyList() }
        } else {
            emptyList()
        }

        val chapters = mutableListOf<SChapter>()
        for (branch in title.branches) {
            var page = 1
            while (true) {
                val dto = client.get(chaptersApiUrl(branch.id, page)).parseAs<ChaptersDto>()
                val items = dto.results
                if (items.isEmpty()) break
                chapters += items.mapNotNull { item ->
                    if (item.isLocked && !showLocked) return@mapNotNull null
                    item.toSChapter(
                        title.id,
                        showFreeDate,
                        branch.publisherName(),
                        exChapters,
                    )
                }
                if (!dto.hasNextPage()) break
                page++
            }
        }
        return chapters
    }

    /** Extracts the trailing chapter id from "/manga/{titleId}ch{chapterId}". */
    private fun chapterChapterId(url: String): String? {
        val m = Regex("ch(\\d+)$").find(url) ?: return null
        return m.groupValues[1]
    }

    private fun titleApiUrl(dir: String): HttpUrl = "$API_URL/v2/titles/".toHttpUrl().newBuilder().addPathSegment(dir).build()

    private fun chaptersApiUrl(branchId: Long, page: Int): HttpUrl = "$API_URL/v2/titles/chapters/".toHttpUrl().newBuilder()
        .addQueryParameter("branch_id", branchId.toString())
        .addQueryParameter("ordering", "-index")
        .addQueryParameter("page", page.toString())
        .addQueryParameter("count", CHAPTERS_PER_PAGE.toString())
        .build()

    private fun chapterApiUrl(chapterId: String): String = "$API_URL/v2/titles/chapters/$chapterId/"

    private fun String.toAbsoluteUrl(): String = when {
        startsWith("http://") || startsWith("https://") -> this
        startsWith("/") -> baseUrl + this
        else -> "$baseUrl/$this"
    }

    private companion object {
        const val API_URL = "https://api.remanga.org/api"
        const val PAGE_SIZE = 30
        const val CHAPTERS_PER_PAGE = 100
        const val SHOW_LOCKED_PREF = "show_locked_chapters"
        const val SHOW_FREE_DATE_PREF = "show_free_publication_date"
        const val AUTO_UPLOAD_PREF = "auto_upload_logs"
        const val EX_PAID_PREF = "read_paid_via_exmanga"
        const val EX_DOMAIN_PREF = "exmanga_domain"
        const val LEGACY_EX_DOMAIN = "https://api.exmanga.org"
        const val DEFAULT_EX_DOMAIN = "https://exmanga.org/api"
        const val EX_API_MIGRATED_PREF = "exmanga_api_path_migrated"
        const val EX_EMAIL_PREF = "exmanga_email"
        const val EX_PASSWORD_PREF = "exmanga_password"
        const val EX_TOKEN_PREF = "exmanga_token"
        const val EX_NAME_PREF = "exmanga_name"
        val EX_UPDATE_NOTICE_FILES = setOf("tachiyomi1.jpg", "tachiyomi2.jpg")
        const val STAT_MANGA_PREF = "stat_manga_dirs"
        const val STAT_CHAPTERS_PREF = "stat_chapter_lists"
    }

    override fun imageRequest(page: Page): Request {
        val imageUrl = page.imageUrl ?: return super.imageRequest(page)
        val url = imageUrl.toHttpUrlOrNull() ?: return super.imageRequest(page)
        val fragment = url.fragment ?: return super.imageRequest(page)
        if (fragment != "ex" && !fragment.startsWith("ex-cache/")) return super.imageRequest(page)
        if (exPageCache.isAvailable(url)) return Request.Builder().url(url).build()

        // Mihon can restore an older page list without calling getPageList again.
        val id = exMangaDomain.toHttpUrl().resolve(page.url)?.queryParameter("id")
            ?: url.pathSegments.takeIf { it.size == 4 && it.first() == "storage" }?.get(2)?.toLongOrNull()?.toString()
        if (id == null) {
            // The shared banner in legacy lists has no chapter ID of its own.
            return exImageRequest(url)
        }
        return restoreExImage(id, url, page.index)
    }

    private fun restoreExImage(id: String, oldUrl: HttpUrl, index: Int): Request {
        // Mihon's imageRequest hook is synchronous, including for previously saved page lists.
        val pages = runBlocking(Dispatchers.IO) { fetchExPages(id, Diagnostics.ctxChapter.orEmpty()) }
        fun samePath(p: Page) = p.imageUrl?.toHttpUrlOrNull()?.let {
            it.scheme == oldUrl.scheme && it.host == oldUrl.host && it.port == oldUrl.port && it.encodedPath == oldUrl.encodedPath
        } == true
        val match = pages.getOrNull(index)?.takeIf(::samePath) ?: pages.firstOrNull(::samePath)
            ?: throw IOException("Список страниц ExManga изменился. Очистите кэш глав в Mihon и откройте главу заново.")
        return Request.Builder().url(checkNotNull(match.imageUrl)).build()
    }

    private fun exImageRequest(url: HttpUrl): Request {
        val api = exMangaDomain.toHttpUrl()
        val request = Request.Builder().url(url.newBuilder().fragment(null).build()).headers(exHeaders("image/webp,image/apng,image/*,*/*;q=0.8"))
        if (url.scheme != api.scheme || url.host != api.host || url.port != api.port) {
            request.removeHeader("Authorization")
        }
        return request.build()
    }
}

/**
 * Remanga's image CDN (Cloudflare) intermittently blocks readers with 403/429; the same images
 * are served from the DDoS-Guard mirror.
 */
private object ImageCdnFallbackInterceptor : Interceptor {
    private const val PRIMARY_HOST = "img.reimg.org"
    private const val FALLBACK_HOST = "img-reserve.reimg2.org"

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if ((response.code == 403 || response.code == 429) && request.url.host == PRIMARY_HOST) {
            response.close()
            val fallbackUrl = request.url.newBuilder().host(FALLBACK_HOST).build()
            return chain.proceed(request.newBuilder().url(fallbackUrl).build())
        }
        return response
    }
}
