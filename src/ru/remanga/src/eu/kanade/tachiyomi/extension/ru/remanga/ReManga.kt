package eu.kanade.tachiyomi.extension.ru.remanga

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.LruCache
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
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
import keiyoushi.network.DEFAULT_CACHE_CONTROL
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.KeiSource
import keiyoushi.utils.applicationContext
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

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

    private val preferEnglish get() = preferences.getString(TITLE_LANGUAGE_PREF, "ru") == "en"
    private val showRating get() = preferences.getBoolean(SHOW_RATING_PREF, true)

    private val useExManga get() = preferences.getBoolean(EX_PAID_PREF, true)

    private val exPageCache by lazy { ExMangaPageCache(applicationContext.cacheDir.resolve("remanga-ex-pages"), ::exCacheAccount) }
    private val exChapterLoader by lazy { ExMangaChapterLoader(exPageCache::isAvailable) }
    private class MissingTitle(val name: String, val id: Long?, val until: Long)
    private val missingTitles = LruCache<String, MissingTitle>(128)
    private val exLoginLock = Mutex()
    private val exAccountRevision = AtomicLong()
    private var lastRejectedLogin: RejectedLogin? = null

    private val siteUrl by lazy { baseUrl.toHttpUrl() }

    @Volatile
    private var cachedExUrl: Pair<String, HttpUrl>? = null

    private fun exApiUrl(): HttpUrl {
        val domain = exMangaDomain
        return cachedExUrl?.takeIf { it.first == domain }?.second ?: domain.toHttpUrl().also { cachedExUrl = domain to it }
    }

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
        class Failed(val reason: String, val readerMessage: String = reason, val credentialsRejected: Boolean = false) : ExLogin
    }

    private data class LoginSettings(val domain: String, val email: String, val password: String, val revision: Long)
    private class RejectedLogin(val settings: LoginSettings, val message: String, val delay: Long, val retryAt: Long)

    private fun loginSettings() = LoginSettings(
        exMangaDomain,
        preferences.getString(EX_EMAIL_PREF, null)?.trim().orEmpty(),
        preferences.getString(EX_PASSWORD_PREF, null).orEmpty(),
        exAccountRevision.get(),
    )

    // A manual login checks the credentials even if the reader still has a cached token.
    private suspend fun ensureExToken(
        rejectedAuth: String? = null,
        authRequest: ExChapterAuthRequest? = null,
        manualSettings: LoginSettings? = null,
    ): ExLogin = exLoginLock.withLock {
        val settings = loginSettings()
        if (manualSettings != null && manualSettings != settings) return@withLock ExLogin.Failed(ACCOUNT_CHANGED)
        val token = preferences.getString(EX_TOKEN_PREF, null)
        if (manualSettings == null && !token.isNullOrBlank() && "Bearer $token" != rejectedAuth) {
            lastRejectedLogin = null
            return@withLock ExLogin.Cached
        }
        if (token != null && manualSettings == null) preferences.edit().remove(EX_TOKEN_PREF).apply()
        val previous = lastRejectedLogin?.takeIf { it.settings == settings }
        if (previous != null && SystemClock.elapsedRealtime() < previous.retryAt) {
            return@withLock ExLogin.Failed("Повтор входа отложен после отказа ExManga.", previous.message)
        }
        val result = login(settings, authRequest)
        lastRejectedLogin = if (result is ExLogin.Failed && result.credentialsRejected) {
            if (manualSettings != null && token != null) preferences.edit().remove(EX_TOKEN_PREF).apply()
            val delay = nextRetryDelaySeconds(previous?.delay ?: 0)
            RejectedLogin(settings, result.readerMessage, delay, SystemClock.elapsedRealtime() + delay * 1000)
        } else {
            null
        }
        result
    }

    private suspend fun login(settings: LoginSettings, authRequest: ExChapterAuthRequest?): ExLogin {
        val (domain, email, password) = settings
        if (email.isEmpty() || password.isEmpty()) {
            val missing = listOfNotNull("email".takeIf { email.isEmpty() }, "пароль".takeIf { password.isEmpty() })
            val message = "Для входа в ExManga заполните ${missing.joinToString(" и ")} в настройках источника."
            return ExLogin.Failed(message)
        }
        val trace = RequestTrace()
        return try {
            val request = Request.Builder().url("$domain/auth/login").headers(exHeaders()).removeHeader("Authorization")
                .post(ExLoginDto(email, password).toJsonRequestBody())
                .tag(ExChapterAuthRequest::class.java, authRequest ?: ExChapterAuthRequest.INITIAL)
                .tag(RequestTrace::class.java, trace)
                .build()
            client.newCall(request).await().use { resp ->
                val failureCode = resp.authFailureCode()
                val status = "POST /auth/login → ${resp.authStatus(failureCode)}"
                if (!resp.isSuccessful) {
                    val fallback = if (resp.code == 400 || resp.code == 401) {
                        "ExManga отклонила запрос входа (HTTP ${resp.code}). Проверьте email и пароль в настройках источника."
                    } else {
                        "Не удалось войти в ExManga (HTTP ${resp.code})."
                    }
                    val message = loginRejection(failureCode, fallback)
                    return ExLogin.Failed(status, message, credentialsRejected = resp.code == 400 || resp.code == 401)
                }
                val body = try {
                    resp.parseAs<ExAuthResponseDto>()
                } catch (_: SerializationException) {
                    return ExLogin.Failed("$status, ответ не соответствует формату входа.", "Не удалось прочитать ответ ExManga на запрос входа.")
                }
                if (body.success == false) {
                    val reason = authErrorCode(body.data) ?: "success=false"
                    val message = loginRejection(reason, "ExManga отклонила запрос входа.")
                    return ExLogin.Failed("$status, сервер отклонил вход ($reason).", message, credentialsRejected = reason == "invalid_credentials")
                }
                val token = authToken(body.data)
                if (token.isNullOrBlank()) return ExLogin.Failed("$status, в ответе нет токена.", "В ответе ExManga нет токена для входа.")
                if (!saveExToken(settings, token)) return ExLogin.Failed(ACCOUNT_CHANGED)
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
        (data as? JsonPrimitive)?.contentOrNull ?: "HTTP ${resp.code}"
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

    private fun SManga.storedUrl(): HttpUrl = siteUrl.resolve(url)
        ?: throw IllegalArgumentException("Не удалось прочитать адрес тайтла ReManga.")

    // Bare catalogue keys are slugs, even when they look numeric.
    private fun HttpUrl.legacyId(dir: String): Long? = if (pathSegments.take(2) == listOf("api", "titles")) dir.toLongOrNull() else null

    private fun knownDir(id: Long): String? = preferences.getString("legacy_title_dir_$id", null)

    private suspend fun resolveLegacyTitle(id: Long, name: String): Pair<String, TitleContentDto>? {
        val prefKey = "legacy_title_dir_$id"
        knownDir(id)?.let { dir ->
            val title = findTitle(dir, name)
            if (title?.id == id) return dir to title
            preferences.edit().remove(prefKey).apply()
        }
        return searchMovedTitle(id, name, null)
    }

    private suspend fun searchMovedTitle(id: Long?, name: String, oldDir: String?): Pair<String, TitleContentDto>? {
        val slug = oldDir?.replaceFirst(DIR_DATE, "")
        val slugQuery = slug.orEmpty().replace(SLUG_SEPARATOR, " ").trim()
        val candidate = if (name.isBlank() && !slug.isNullOrBlank() && oldDir != slug) findTitle(slug, name.ifBlank { oldDir.orEmpty() }) else null
        if (id != null && candidate?.id == id && slug != null) {
            preferences.edit().putString("legacy_title_dir_$id", slug).apply()
            return slug to candidate
        }
        val searchName = candidate?.displayName ?: name
        var pagesLeft = MAX_RECOVERY_PAGES
        for (query in listOf(searchName.trim(), slugQuery).filter { it.isNotBlank() }.distinctBy { it.lowercase() }) {
            var page = 1
            do {
                if (pagesLeft-- == 0) return null
                val results = searchTitles(page, query, name.ifBlank { oldDir.orEmpty() })
                val match = if (id != null) {
                    results.results.firstOrNull { it.id == id && it.dir.isNotBlank() && it.dir != oldDir }
                } else {
                    // ReManga adds, changes or removes a <dd.MM.yyyy> prefix. Names alone can match other editions.
                    if (results.hasNextPage()) break
                    val candidates = results.results.filter { it.dir.replaceFirst(DIR_DATE, "") == slug }.distinctBy { it.dir to it.id }
                    if (candidates.size > 1) return null
                    candidates.singleOrNull()?.takeIf { it.dir != oldDir && (it.id ?: 0L) > 0 }
                }
                if (match != null) {
                    val title = if (match.dir == slug && candidate != null) candidate else findTitle(match.dir, name.ifBlank { oldDir.orEmpty() })
                    if (title != null && title.id == match.id) {
                        preferences.edit().putString("legacy_title_dir_${title.id}", match.dir).apply()
                        return match.dir to title
                    }
                }
                page++
            } while (results.results.isNotEmpty() && page <= (results.meta?.totalPages ?: 0))
        }
        return null
    }

    /** Remembers distinct titles touched in this installation (usage analytics). */
    private fun trackManga(dir: String) {
        val dirs = preferences.getStringSet(STAT_MANGA_PREF, emptySet())?.toMutableSet() ?: return
        if (dirs.add(dir)) {
            preferences.edit().putStringSet(STAT_MANGA_PREF, dirs).apply()
        }
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = apply { interceptors().add(0, exPageCache) }
        .cookieJar(exImageCookieJar(network.client.cookieJar))
        .addGlobalSignR46TrustAnchor()
        .addInterceptor(DiagnosticsInterceptor)
        .addNetworkInterceptor(RequestTrace.networkInterceptor)
        .addInterceptor(ImageCdnFallbackInterceptor())
        .addInterceptor(ReMangaRecoveryInterceptor(baseUrl))
        .addInterceptor(HostBackoffInterceptor())
        .limitSourceRequests { exApiUrl().host }
        .also {
            Diagnostics.autoUploadEnabled = preferences.getBoolean(AUTO_UPLOAD_PREF, false)
            Diagnostics.pingAsync(
                mangas = preferences.getStringSet(STAT_MANGA_PREF, emptySet())?.size ?: 0,
                chapters = preferences.getInt(STAT_CHAPTERS_PREF, 0),
            )
        }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = SHOW_LOCKED_PREF
            title = "Показывать платные главы"
            summary = "Включать в список главы, для которых нужна покупка или подписка"
            setDefaultValue(true)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = SHOW_FREE_DATE_PREF
            title = "Показывать дату бесплатного доступа"
            summary = "Указывать в названии главы, когда её можно будет читать бесплатно"
            setDefaultValue(true)
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = TITLE_LANGUAGE_PREF
            title = "Язык названий"
            entries = arrayOf("Русский", "Английский")
            entryValues = arrayOf("ru", "en")
            summary = "%s. Для тайтлов в библиотеке включите обновление названий в расширенных настройках Mihon и обновите карточку."
            setDefaultValue("ru")
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = SHOW_RATING_PREF
            title = "Показывать рейтинг в начале описания"
            summary = "Оценка по десятибалльной шкале и число голосов. Обновите карточку тайтла после изменения настройки."
            setDefaultValue(true)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = EX_PAID_PREF
            title = "Читать платные главы через ExManga"
            summary = "Платные главы, имеющиеся на сестринском сайте ExManga, открываются оттуда"
            setDefaultValue(true)
        }.also(screen::addPreference)

        var loginButton: Preference? = null
        fun resetLogin() {
            clearExSession()
            loginButton?.summary = LOGIN_HINT
        }

        EditTextPreference(screen.context).apply {
            key = EX_DOMAIN_PREF
            title = "Адрес API ExManga"
            summary = "По умолчанию $DEFAULT_EX_DOMAIN"
            setDefaultValue(DEFAULT_EX_DOMAIN)
            setOnPreferenceChangeListener { _, newValue ->
                val url = (newValue as? String)?.trim()?.trimEnd('/') ?: return@setOnPreferenceChangeListener false
                if (url.isNotEmpty() && !validExApi(url)) return@setOnPreferenceChangeListener false
                if (url.ifEmpty { DEFAULT_EX_DOMAIN } != exMangaDomain) resetLogin()
                true
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = EX_EMAIL_PREF
            title = "ExManga: email аккаунта"
            summary = "Укажите email и пароль, затем нажмите «Войти в ExManga»"
            setDefaultValue("")
            setOnPreferenceChangeListener { _, newValue ->
                if (newValue !is String) return@setOnPreferenceChangeListener false
                if (newValue.trim() != loginSettings().email) resetLogin()
                true
            }
        }.also(screen::addPreference)

        fun passwordStatus(password: String) = if (password.isEmpty()) "Пароль не задан" else "Пароль сохранён"

        EditTextPreference(screen.context).apply {
            key = EX_PASSWORD_PREF
            title = "ExManga: пароль аккаунта"
            summary = passwordStatus(loginSettings().password)
            setDefaultValue("")
            setOnBindEditTextListener { it.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
            setOnPreferenceChangeListener { _, newValue ->
                if (newValue !is String) return@setOnPreferenceChangeListener false
                if (newValue != loginSettings().password) resetLogin()
                summary = passwordStatus(newValue)
                true
            }
        }.also(screen::addPreference)

        loginButton = screen.actionPreference(
            key = "exmanga_login",
            title = "Войти в ExManga",
            summary = if (preferences.getString(EX_TOKEN_PREF, null).isNullOrBlank()) LOGIN_HINT else "Сеанс сохранён. Нажмите, чтобы войти заново",
        ) { loginFromSettings(screen.context, it) }

        EditTextPreference(screen.context).apply {
            key = EX_NAME_PREF
            title = "ExManga: имя для регистрации"
            summary = "До 12 символов — только если аккаунта ещё нет"
            setDefaultValue("")
        }.also(screen::addPreference)

        screen.actionPreference(
            key = "exmanga_register",
            title = "Зарегистрироваться в ExManga",
            summary = "Создать аккаунт по указанным имени, email и паролю и войти в него",
        ) { registerExAccount(screen.context, it, loginButton) }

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
    private fun PreferenceScreen.actionPreference(key: String, title: String, summary: String, action: (Preference) -> Unit): Preference? {
        val preference = runCatching {
            Preference::class.java.getConstructor(Context::class.java).newInstance(context) as Preference
        }.getOrNull() ?: return null
        preference.key = key
        preference.title = title
        preference.summary = summary
        preference.setOnPreferenceClickListener {
            action(preference)
            true
        }
        addPreference(preference)
        return preference
    }

    private fun addDiagnosticsPreferences(screen: PreferenceScreen) = with(screen) {
        val lastError = actionPreference(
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
                val msg = Diagnostics.uploadNow()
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
                val cleared = Diagnostics.clear()
                if (cleared) lastError?.summary = "ошибок не зафиксировано"
                Toast.makeText(context, if (cleared) "Лог очищен" else "Не удалось очистить журнал", Toast.LENGTH_SHORT).show()
            },
        )
    }

    private fun loginFromSettings(context: Context, button: Preference) {
        val settings = loginSettings()
        button.setEnabled(false)
        button.summary = "Выполняется вход…"
        CoroutineScope(Dispatchers.Main).launch {
            val message = try {
                when (val result = withContext(Dispatchers.IO) { ensureExToken(manualSettings = settings) }) {
                    is ExLogin.Failed -> result.readerMessage
                    else -> "Вход в ExManga выполнен"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                "Не удалось завершить вход в ExManga из-за ошибки сети."
            } finally {
                button.setEnabled(true)
            }
            if (settings != loginSettings()) return@launch
            button.summary = message
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun shareLog(context: Context) {
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val text = withContext(Dispatchers.IO) { Diagnostics.exportTxt() }
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Remanga diagnostics log")
                    putExtra(Intent.EXTRA_TEXT, text)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(Intent.createChooser(intent, "Лог диагностики Remanga"))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(context, "Не удалось поделиться журналом.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Creates an ExManga account from the name/email/password preferences. Registration is
     * normally done in the browser extension's popup; phone users don't have that, so it is
     * replicated here. The API answers with a JWT in `data` on success, or `success:false`
     * with the reason in `data`.
     */
    private fun registerExAccount(context: Context, button: Preference, loginButton: Preference?) {
        val name = preferences.getString(EX_NAME_PREF, null)?.trim().orEmpty()
        val settings = loginSettings()
        val (domain, email, password) = settings
        if (name.isEmpty() || email.isEmpty() || password.isEmpty()) {
            Toast.makeText(context, "Заполните имя, email и пароль выше", Toast.LENGTH_LONG).show()
            return
        }
        if (name.length > 12 || password.length < 6) {
            Toast.makeText(context, "Имя — до 12 символов, пароль — от 6 символов", Toast.LENGTH_LONG).show()
            return
        }
        button.setEnabled(false)
        CoroutineScope(Dispatchers.IO).launch {
            val (ok, message) = runCatching {
                exLoginLock.withLock {
                    if (settings != loginSettings()) return@withLock false to ACCOUNT_CHANGED
                    client.post(
                        "$domain/auth/register",
                        exHeaders().newBuilder().removeAll("Authorization").build(),
                        ExRegisterDto(name, email, password).toJsonRequestBody(),
                        ensureSuccess = false,
                    ).use { resp ->
                        if (!resp.isSuccessful) {
                            false to exReason(resp)
                        } else {
                            val body = resp.parseAs<ExAuthResponseDto>()
                            val token = authToken(body.data)
                            if (body.success == true && !token.isNullOrBlank()) {
                                if (saveExToken(settings, token)) {
                                    lastRejectedLogin = null
                                    true to "Аккаунт создан, вход выполнен"
                                } else {
                                    false to ACCOUNT_CHANGED
                                }
                            } else {
                                false to "Ошибка: ${(body.data as? JsonPrimitive)?.contentOrNull ?: "ответ сервера не распознан"}"
                            }
                        }
                    }
                }
            }.getOrElse { e -> false to "Ошибка сети: ${e.message?.take(80)}" }
            withContext(Dispatchers.Main) {
                button.setEnabled(true)
                if (ok && settings == loginSettings()) loginButton?.summary = "Вход в ExManga выполнен"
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
        val bookmarks = filters.filterIsInstance<BookmarkFilter>().firstOrNull()
        if (bookmarks == null || !bookmarks.active) {
            bookmarks?.clear()
            if (trimmed.isNotEmpty()) return fetchSearchList(page, trimmed)
            return fetchCatalogList(page) { addCatalogFilters(filters, refreshLabels = page == 1) }
        }

        val session = bookmarkSession(client.cookieJar.loadForRequest(siteUrl))
        if (session == null) {
            bookmarks.clear()
            throw IOException("Для просмотра закладок войдите на ReManga через WebView и снова примените фильтр.")
        }
        val ids = bookmarks.selection(session.userId, page) {
            val url = "$API_URL/v2/users/${session.userId}/user_bookmarks/".toHttpUrl()
            apiGet(url, session = session).parseAs<BookmarkFolders>().results
        }
        return fetchCatalogList(page, session) {
            addCatalogFilters(filters, refreshLabels = page == 1)
            bookmarks.applyTo(this, ids)
            if (trimmed.isNotEmpty()) addQueryParameter("search", trimmed)
        }
    }

    override val supportsFilterFetching = true

    override suspend fun fetchFilterData(): JsonElement = apiGet(catalogFormUrl(API_URL)).parseCatalogForm()

    override fun getFilterList(data: JsonElement?): FilterList = filterList(data)

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val storedUrl = manga.storedUrl()
        val key = requireNotNull(storedUrl.titleDir(storedKey = true)) { "Не удалось прочитать адрес тайтла ReManga." }
        val legacyId = storedUrl.legacyId(key)
        val (dir, title) = if (legacyId != null) {
            resolveLegacyTitle(legacyId, manga.title) ?: throw IOException("ReManga не нашла тайтл с прежним ID $legacyId. Поищите его по названию в WebView.")
        } else {
            resolveStoredTitle(key, manga.title, chapters) ?: throw IOException(MISSING_TITLE)
        }
        if (title.id > 0 && knownDir(title.id) != dir) preferences.edit().putString("legacy_title_dir_${title.id}", dir).apply()
        trackManga(dir)
        val updatedManga = if (fetchDetails) title.toSManga(manga, siteUrl, showRating, preferEnglish) else manga
        val updatedChapters = if (fetchChapters) fetchChapters(title) else chapters
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private suspend fun resolveStoredTitle(key: String, name: String, chapters: List<SChapter>, lookup: Boolean = false): Pair<String, TitleContentDto>? {
        val idKey = "title_id_$key"
        val rememberedId = preferences.getLong(idKey, 0L).takeIf { it > 0 }
        val id = rememberedId ?: chapters.asSequence()
            .mapNotNull { SAVED_CHAPTER.matchEntire(it.url)?.groupValues?.get(1)?.toLongOrNull() }
            .distinct().take(2).toList().singleOrNull()?.takeIf { it > 0 }
        val mapped = id?.let(::knownDir)?.takeIf { it != key }
        if (mapped != null) {
            val title = findTitle(mapped, name)
            if (title != null && title.id == id) {
                if (rememberedId == null) preferences.edit().putLong(idKey, title.id).apply()
                return mapped to title
            }
            preferences.edit().remove("legacy_title_dir_$id").apply()
        }
        if (recentMiss(key)?.let { it.id == id && it.name == name } == true) return null
        val title = findTitle(key, name)
        if (title != null && (id == null || title.id == id)) {
            if (title.id > 0 && rememberedId != title.id) preferences.edit().putLong(idKey, title.id).apply()
            return key to title
        }
        val resolved = searchMovedTitle(id, name, key)
        if (resolved == null) {
            if (lookup) return null
            if (title != null) throw IOException("По этому адресу теперь другой тайтл. Найдите исходный тайтл по названию и воспользуйтесь миграцией в Mihon.")
            throw missingTitle(key, name, id)
        }
        preferences.edit().putLong(idKey, resolved.second.id).apply()
        return resolved
    }

    private fun recentMiss(dir: String): MissingTitle? = missingTitles.get(dir)?.takeIf { it.until > SystemClock.elapsedRealtime() }

    private fun missingTitle(dir: String, name: String, id: Long?): IOException {
        val report = recentMiss(dir) == null
        missingTitles.put(dir, MissingTitle(name, id, SystemClock.elapsedRealtime() + 60_000))
        if (report) {
            Diagnostics.error("GET ${titleApiUrl(dir)} → HTTP 404. Тайтл не найден.", source = "remanga", manga = name.ifBlank { dir }, chapter = "")
        }
        return IOException(MISSING_TITLE)
    }

    private suspend fun findTitle(dir: String, name: String): TitleContentDto? {
        if (recentMiss(dir) != null) return null
        return apiGet(titleApiUrl(dir), allowNotFound = true, context = TitleContext(name.ifBlank { dir })).use { response ->
            if (response.code == 404) {
                null
            } else {
                response.parseAs<TitleContentDto>().validated()
            }
        }
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != siteUrl.host && url.host != "www.remanga.org" && url.host != API_URL.toHttpUrl().host) return null
        val key = url.titleDir() ?: return null
        val legacyId = url.legacyId(key)
        val (dir, title) = if (legacyId == null) {
            resolveStoredTitle(key, "", emptyList(), lookup = true) ?: return null
        } else {
            resolveLegacyTitle(legacyId, "") ?: return null
        }
        val manga = SManga.create().apply {
            this.url = if (legacyId == null) key else dir
            this.title = dir
        }
        return title.toSManga(manga, siteUrl, showRating, preferEnglish)
    }

    override fun getMangaUrl(manga: SManga): String {
        val storedUrl = manga.storedUrl()
        val key = storedUrl.titleDir(storedKey = true)
        val id = key?.let { storedUrl.legacyId(it) }
        val dir = if (id != null) {
            knownDir(id)
        } else {
            key?.let {
                knownDir(preferences.getLong("title_id_$it", 0L)) ?: it.takeIf { dir -> recentMiss(dir) == null }
            }
        }
        val url = siteUrl.newBuilder()
        if (dir == null) return url.addPathSegment("search").addQueryParameter("query", manga.title).build().toString()
        return url.addPathSegment("manga").addPathSegment(dir).addPathSegment("main").build().toString()
    }

    private fun chapterDir(url: String): String? {
        val titleId = SAVED_CHAPTER.matchEntire(url)?.groupValues?.get(1)?.toLongOrNull()
        if (titleId != null) return knownDir(titleId)
        val parsed = siteUrl.resolve(url) ?: return null
        val exId = parsed.queryParameter("id")?.toLongOrNull()
        if (exId != null) return knownDir(preferences.getLong("ex_title_$exId", 0))
        return parsed.titleDir()
    }

    override fun getChapterUrl(chapter: SChapter): String {
        val url = chapter.url
        val parsed = siteUrl.resolve(url)
        val exId = parsed?.queryParameter("id")?.toLongOrNull()
        val id = if (exId != null) {
            preferences.getLong("ex_web_chapter_$exId", exId).toString()
        } else {
            chapterChapterId(url) ?: parsed?.queryParameter("chapter")
        }
        val dir = chapterDir(url)
        if (dir == null || id?.toLongOrNull() == null) return baseUrl
        return siteUrl.newBuilder().addPathSegment("manga").addPathSegment(dir).addPathSegment(id).build().toString()
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        preferences.edit().putInt(STAT_CHAPTERS_PREF, preferences.getInt(STAT_CHAPTERS_PREF, 0) + 1).apply()
        if (chapter.scanlator == "exmanga") {
            val exId = siteUrl.resolve(chapter.url)?.queryParameter("id")
                ?: chapterChapterId(chapter.url)?.let { id ->
                    preferences.getLong("ex_for_$id", id.toLong()).toString()
                }
            if (exId != null) return fetchExPages(exId, chapter.name)
        }
        // url formats: "/manga/{titleId}ch{chapterId}" (ours + old extension) or "/titles/{dir}?chapter={id}"
        val chapterId = if ("?" in chapter.url) {
            "$baseUrl${chapter.url}".toHttpUrlOrNull()?.queryParameter("chapter")
        } else {
            chapterChapterId(chapter.url)
        } ?: return emptyList()
        val dir = chapterDir(chapter.url)
        val response = apiGet(chapterApiUrl(chapterId).toHttpUrl(), context = TitleContext(dir, chapter.name))
        val detail = response.use { it.parseAs<ChapterDetailDto>() }
        val serverBase = detail.server?.link?.let { siteUrl.resolve(it.trimEnd('/') + "/") } ?: siteUrl
        val servers = listOfNotNull(detail.server?.link, detail.server?.fallbackLink)
            .mapNotNull { it.toHttpUrlOrNull() }.filter { it.isImageCdn && it.encodedPath == "/" }.distinctBy { it.host }
        val pages = detail.pages
            .flatten()
            .sortedBy { it.id }
            .mapIndexed { index, page ->
                val link = serverBase.resolve(page.link)?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
                    ?: throw IOException("Некорректный адрес страницы ReManga.")
                val host = link.host
                val alternate = if (servers.size == 2 && servers.any { it.host == host }) servers.first { it.host != host } else null
                Page(index, url = alternate?.toString().orEmpty(), imageUrl = link.toString())
            }
        if (pages.isEmpty()) {
            throw Exception("Содержимое главы пока недоступно на сервере remanga")
        }
        return pages
    }

    private fun exCacheAccount(): String {
        val token = preferences.getString(EX_TOKEN_PREF, null)
        val email = preferences.getString(EX_EMAIL_PREF, null)?.trim()
        return when {
            token.isNullOrBlank() -> "guest"
            !email.isNullOrBlank() -> "$exMangaDomain/account/$email"
            else -> "$exMangaDomain/token/$token"
        }
    }

    private suspend fun fetchExPages(exId: String, chapterName: String): List<Page> {
        val url = "$exMangaDomain/chapter".toHttpUrl().newBuilder().addQueryParameter("id", exId).build()
        val revision = exAccountRevision.get()
        val pages = exChapterLoader.load(url, { "${exAccountRevision.get()}:${exCacheAccount()}" }) {
            if (revision != exAccountRevision.get()) throw IOException(ACCOUNT_CHANGED)
            downloadExPages(url, chapterName, revision)
        }
        if (revision != exAccountRevision.get()) throw IOException(ACCOUNT_CHANGED)
        return pages.mapIndexed { index, link ->
            Page(index, url = "/chapter?id=$exId", imageUrl = link.toString())
        }
    }

    @Synchronized
    private fun saveExToken(settings: LoginSettings, token: String): Boolean {
        if (settings != loginSettings()) return false
        preferences.edit().putString(EX_TOKEN_PREF, token).apply()
        return true
    }

    @Synchronized
    private fun clearExSession() {
        preferences.edit().remove(EX_TOKEN_PREF).apply()
        exAccountRevision.incrementAndGet()
    }

    private suspend fun downloadExPages(url: HttpUrl, chapterName: String, revision: Long): List<HttpUrl> {
        val response = requestExChapter(url, chapterName)
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            if (code == 404) throw ExMangaChapterMissingException()
            throw IOException("ExManga не вернула список страниц главы (HTTP $code).")
        }
        val links = response.use { it.parseAs<ExWrapperDto<List<List<ExPageDto>>>>() }
            .data
            .flatten()
            .map { page ->
                page.link.takeIf { it.isNotBlank() }?.let(url::resolve)
                    ?: throw IOException("ExManga вернула некорректный адрес изображения.")
            }
        if (links.size == EX_UPDATE_NOTICE_FILES.size &&
            links.map { it.pathSegments.last().lowercase() }.toSet() == EX_UPDATE_NOTICE_FILES
        ) {
            Diagnostics.error("GET /chapter → HTTP ${response.code}, получено уведомление об обновлении клиента.", "exmanga", chapter = chapterName)
            throw IOException("ExManga сообщает, что расширение устарело. Сервис вернул уведомление вместо страниц главы.")
        }
        val storageDir = links.firstNotNullOfOrNull {
            it.pathSegments.takeIf { parts -> parts.size == 4 && parts.first() == "storage" }?.get(1)
        }.orEmpty()
        val logChapter = ExLogChapter(storageDir, chapterName)
        if (revision != exAccountRevision.get()) throw IOException(ACCOUNT_CHANGED)
        return exPageCache.preload(links, url.toString()) { link ->
            if (revision != exAccountRevision.get()) throw IOException(ACCOUNT_CHANGED)
            // Reader requests waiting for local pages can occupy every async slot for this host.
            // Use the same interceptors and rate limiter on the cache's IO worker.
            client.newCall(exImageRequest(link, logChapter)).execute()
        }
    }

    private suspend fun requestExChapter(url: HttpUrl, chapter: String): Response {
        fun request(step: ExChapterAuthRequest, trace: RequestTrace? = null) = Request.Builder().url(url).headers(exHeaders())
            // Each chapter response contains image URLs with a server-issued expiry.
            .cacheControl(CacheControl.FORCE_NETWORK)
            .tag(ExChapterAuthRequest::class.java, step)
            .tag(ExLogChapter::class.java, ExLogChapter("", chapter))
            .tag(RequestTrace::class.java, trace)
            .build()

        val first = client.newCall(request(ExChapterAuthRequest.INITIAL)).await()
        if (first.code != 401) return first
        val rejectedAuth = first.request.header("Authorization")
        val firstStatus = first.use { it.authStatus() }
        val tokenState = if (rejectedAuth == null) "без токена" else "с токеном"
        fun report(reason: String) {
            Diagnostics.error("GET /chapter $tokenState → $firstStatus. $reason", "exmanga", "", chapter)
        }
        val loginStep = when (val login = ensureExToken(rejectedAuth, ExChapterAuthRequest.RECOVERY)) {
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
                "invalid_credentials", "invalid credentials", "invalid email or password", "неверный email или пароль", "неверный логин или пароль" -> "invalid_credentials"
                else -> null
            }
        }
    }

    private suspend fun fetchCatalogList(page: Int, session: BookmarkSession? = null, params: HttpUrl.Builder.() -> Unit): MangasPage {
        val dto = apiGet(
            "$API_URL/v2/search/catalog/".toHttpUrl().newBuilder()
                .addQueryParameter("page", page.toString())
                .addQueryParameter("count", PAGE_SIZE.toString())
                .apply(params)
                .build(),
            session = session,
        ).parseAs<CatalogDto>()
        val english = preferEnglish
        val mangas = dto.results.map { it.toSManga(siteUrl, english) }
        return MangasPage(mangas, dto.hasNextPage())
    }

    private suspend fun fetchSearchList(page: Int, query: String): MangasPage {
        val dto = searchTitles(page, query)
        val english = preferEnglish
        val mangas = dto.results.map { it.toSManga(siteUrl, english) }
        return MangasPage(mangas, dto.hasNextPage())
    }

    private suspend fun searchTitles(page: Int, query: String, title: String? = null): SearchDto = apiGet(
        "$API_URL/v2/search/".toHttpUrl().newBuilder()
            .addQueryParameter("query", query)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("count", PAGE_SIZE.toString())
            .build(),
        context = title?.let { TitleContext(it) },
    ).parseAs<SearchDto>()

    private suspend fun fetchChapters(title: TitleContentDto): List<SChapter> {
        val exDomain = if (useExManga && title.id != 0L) exMangaDomain else null
        val exChapters = if (exDomain != null) {
            // The history endpoint requires an ExManga account; log in with the stored
            // credentials before requesting it. Without them the chapter list still loads,
            // paid chapters just stay locked.
            try {
                fetchExHistory(exDomain, title.id)
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                emptyList()
            } catch (_: SerializationException) {
                emptyList()
            }
        } else {
            emptyList()
        }

        val originals = linkedMapOf<Long, Pair<ChapterItemDto, String?>>()
        for (branch in title.branches) {
            var page = 1
            while (true) {
                val dto = apiGet(chaptersApiUrl(branch.id, page), context = TitleContext(title.displayName)).parseAs<ChaptersDto>()
                for (item in dto.results) originals.putIfAbsent(item.id, item to branch.publisherName())
                if (dto.results.isEmpty() || !dto.hasNextPage()) break
                page++
            }
        }
        val index = ExChapterIndex(exChapters, originals.values.map { it.first })
        val editor = preferences.edit()
        val includeLocked = showLocked
        val freeDate = showFreeDate
        val chapters = originals.values.mapNotNull { (item, publisher) ->
            if (item.isLocked && !includeLocked) return@mapNotNull null
            val match = item.match(index)
            if (match != null) {
                val exId = match.id
                if (preferences.getLong("ex_title_$exId", 0) != title.id) editor.putLong("ex_title_$exId", title.id)
                if (preferences.getLong("ex_web_chapter_$exId", exId) != item.id) editor.putLong("ex_web_chapter_$exId", item.id)
                if (preferences.getLong("ex_for_${item.id}", item.id) != exId) editor.putLong("ex_for_${item.id}", exId)
            }
            item.toSChapter(title.id, freeDate, publisher, match)
        }
        editor.apply()
        return chapters
    }

    private suspend fun fetchExHistory(domain: String, titleId: Long): List<ExChapterDto> {
        val revision = exAccountRevision.get()
        val url = "$domain/manga/history?id=$titleId"
        suspend fun request(): Response? {
            val headers = exHeaders()
            if (headers["Authorization"] == null || revision != exAccountRevision.get() || domain != exMangaDomain) return null
            return client.get(url, headers, cacheControl = CacheControl.FORCE_NETWORK, ensureSuccess = false)
        }
        if (ensureExToken() is ExLogin.Failed) return emptyList()
        var response = request() ?: return emptyList()
        if (response.code == 401) {
            val rejected = response.request.header("Authorization")
            response.close()
            if (revision != exAccountRevision.get() || ensureExToken(rejected) is ExLogin.Failed) return emptyList()
            response = request() ?: return emptyList()
        }
        return response.use {
            if (it.isSuccessful && revision == exAccountRevision.get()) it.parseAs<ExWrapperDto<List<ExChapterDto>>>().data else emptyList()
        }
    }

    /** Extracts the trailing chapter id from "/manga/{titleId}ch{chapterId}". */
    private fun chapterChapterId(url: String): String? {
        val m = CHAPTER_ID.find(url) ?: return null
        return m.groupValues[1]
    }

    private suspend fun apiGet(
        url: HttpUrl,
        allowNotFound: Boolean = false,
        context: TitleContext? = null,
        session: BookmarkSession? = null,
    ): Response {
        val response = if (session != null) {
            client.newCall(session.request(url, headers)).await()
        } else if (allowNotFound || context != null) {
            val request = Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL)
                .tag(TitleLookup::class.java, TitleLookup.takeIf { allowNotFound })
                .tag(TitleContext::class.java, context).build()
            client.newCall(request).await()
        } else {
            client.get(url, ensureSuccess = false)
        }
        if (response.isSuccessful || (allowNotFound && response.code == 404)) return response
        response.use {
            if (session != null && (it.code == 401 || it.code == 403)) {
                throw IOException("Не удалось открыть закладки (HTTP ${it.code}). Войдите заново на ReManga через WebView.")
            }
            val message = when (it.code) {
                401 -> "Откройте WebView и войдите в аккаунт ReManga."
                403 -> "ReManga отклонила запрос. Проверьте доступ к этой странице в WebView."
                404 -> "Страница пока не найдена на ReManga."
                429 -> "Слишком много запросов к ReManga. Попробуйте позже."
                in 500..599 -> "Сервер ReManga временно недоступен. Попробуйте позже."
                else -> "Не удалось получить данные ReManga."
            }
            throw IOException("$message (HTTP ${it.code})")
        }
    }

    private fun titleApiUrl(dir: String): HttpUrl = "$API_URL/v2/titles/".toHttpUrl().newBuilder().addPathSegment(dir).addPathSegment("").build()

    private fun chaptersApiUrl(branchId: Long, page: Int): HttpUrl = "$API_URL/v2/titles/chapters/".toHttpUrl().newBuilder()
        .addQueryParameter("branch_id", branchId.toString())
        .addQueryParameter("ordering", "-index")
        .addQueryParameter("page", page.toString())
        .addQueryParameter("count", CHAPTERS_PER_PAGE.toString())
        .build()

    private fun chapterApiUrl(chapterId: String): String = "$API_URL/v2/titles/chapters/$chapterId/"

    private companion object {
        const val MAX_RECOVERY_PAGES = 5
        val SLUG_SEPARATOR = Regex("[-_]+")
        val CHAPTER_ID = Regex("""ch(\d+)$""")
        const val MISSING_TITLE = "ReManga не нашла тайтл по сохранённому адресу. Поищите его по названию. Если найдёте новую карточку, перенесите прогресс через миграцию в Mihon."
        val SAVED_CHAPTER = Regex("""/manga/(\d+)ch\d+""")
        val DIR_DATE = Regex("""^<\d{2}\.\d{2}\.\d{4}>""")
        const val API_URL = "https://api.remanga.org/api"
        const val PAGE_SIZE = 30
        const val CHAPTERS_PER_PAGE = 100
        const val SHOW_LOCKED_PREF = "show_locked_chapters"
        const val SHOW_FREE_DATE_PREF = "show_free_publication_date"
        const val TITLE_LANGUAGE_PREF = "title_language"
        const val SHOW_RATING_PREF = "show_rating"
        const val AUTO_UPLOAD_PREF = "auto_upload_logs"
        const val EX_PAID_PREF = "read_paid_via_exmanga"
        const val EX_DOMAIN_PREF = "exmanga_domain"
        const val LEGACY_EX_DOMAIN = "https://api.exmanga.org"
        const val DEFAULT_EX_DOMAIN = "https://exmanga.org/api"
        const val EX_API_MIGRATED_PREF = "exmanga_api_path_migrated"
        const val EX_EMAIL_PREF = "exmanga_email"
        const val ACCOUNT_CHANGED = "Настройки ExManga изменились во время входа. Повторите запрос."
        const val LOGIN_HINT = "Нажмите, чтобы войти с указанными email и паролем"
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
        if (url.isImageCdn) {
            val request = super.imageRequest(page)
            val mirror = page.url.toHttpUrlOrNull()?.takeIf { it.isImageCdn && it.host != url.host && it.encodedPath == "/" }
                ?: return request
            return request.newBuilder().tag(ImageMirror::class.java, ImageMirror(mirror.host)).build()
        }
        val fragment = url.fragment ?: return super.imageRequest(page)
        if (fragment != "ex" && !fragment.startsWith("ex-cache/")) return super.imageRequest(page)
        if (exPageCache.isAvailable(url)) return Request.Builder().url(url).build()

        // Mihon can restore an older page list without calling getPageList again.
        val id = exApiUrl().resolve(page.url)?.queryParameter("id")
            ?: url.pathSegments.takeIf { it.size == 4 && it.first() == "storage" }?.get(2)?.toLongOrNull()?.toString()
        if (id == null) {
            if (url.isExMangaBanner) throw IOException("В Mihon сохранён старый список страниц ExManga. Очистите кэш глав в Mihon и откройте главу заново.")
            return exImageRequest(url)
        }
        return restoreExImage(id, url, page.index)
    }

    private fun restoreExImage(id: String, oldUrl: HttpUrl, index: Int): Request {
        // Mihon's imageRequest hook is synchronous, including for previously saved page lists.
        val pages = runBlocking(Dispatchers.IO) { fetchExPages(id, "") }
        fun matches(p: Page) = p.imageUrl?.toHttpUrlOrNull()?.let {
            // Old Mihon lists may still place the rotating banner before the manga.
            (oldUrl.isExMangaBanner && it.isExMangaBanner) ||
                (it.scheme == oldUrl.scheme && it.host == oldUrl.host && it.port == oldUrl.port && it.encodedPath == oldUrl.encodedPath)
        } == true
        val match = pages.getOrNull(index)?.takeIf(::matches) ?: pages.firstOrNull(::matches)
            ?: throw IOException("Список страниц ExManga изменился. Очистите кэш глав в Mihon и откройте главу заново.")
        return Request.Builder().url(checkNotNull(match.imageUrl)).build()
    }

    private fun HttpUrl.isExMangaOrigin(): Boolean {
        val api = exApiUrl()
        return scheme == api.scheme && host == api.host && port == api.port
    }

    private fun exImageCookieJar(delegate: CookieJar): CookieJar = object : CookieJar by delegate {
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val cookies = delegate.loadForRequest(url)
            if (!url.isHttps || !url.encodedPath.startsWith("/storage/") || !url.isExMangaOrigin()) return cookies
            val token = preferences.getString(EX_TOKEN_PREF, null)?.takeIf { it.isNotBlank() } ?: return cookies
            // Storage authenticates the signed image request with a cookie. Let OkHttp scope it on each redirect.
            val session = Cookie.Builder().name("token").value(token).hostOnlyDomain(url.host).path("/storage/").secure().build()
            return cookies.filterNot { it.name == session.name } + session
        }
    }

    private fun exImageRequest(url: HttpUrl, chapter: ExLogChapter? = null): Request {
        val request = Request.Builder().url(url.newBuilder().fragment(null).build()).headers(exHeaders("image/webp,image/apng,image/*,*/*;q=0.8"))
            .tag(ExLogChapter::class.java, chapter)
        if (url.encodedPath.startsWith("/storage/") || !url.isExMangaOrigin()) {
            request.removeHeader("Authorization")
        }
        return request.build()
    }
}

internal fun validExApi(value: String): Boolean {
    val url = value.toHttpUrlOrNull() ?: return false
    return url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null
}

internal fun authToken(data: JsonElement?): String? {
    val value = if (data is JsonObject) data["token"] ?: data["accessToken"] ?: data["access_token"] ?: data["jwt"] else data
    return (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
