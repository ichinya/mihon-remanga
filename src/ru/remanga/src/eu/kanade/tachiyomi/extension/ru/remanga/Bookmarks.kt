package eu.kanade.tachiyomi.extension.ru.remanga

import eu.kanade.tachiyomi.source.model.Filter
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Request
import java.io.IOException
import java.net.URLDecoder

@Serializable
internal class BookmarkFolder(val id: Long, val name: String)

@Serializable
internal class BookmarkFolders(val results: List<BookmarkFolder>)

// Keep the token local to one search. Neither the session nor the folder names belong in KeiSource's shared filter cache.
internal class BookmarkSession(val userId: Long, private val token: String) {
    fun request(url: HttpUrl, headers: Headers): Request {
        require(url.isHttps && url.port == 443 && url.isRemangaApi)
        return Request.Builder().url(url).headers(headers)
            .header("Authorization", "Bearer $token")
            .header("x-client-name", "web")
            .cacheControl(CacheControl.Builder().noCache().noStore().build())
            .tag(BookmarkRequest::class.java, BookmarkRequest)
            .build()
    }
}

internal object BookmarkRequest

internal fun bookmarkSession(cookies: List<Cookie>): BookmarkSession? {
    fun read(name: String): String? {
        val raw = cookies.firstOrNull { it.name == name }?.value ?: return null
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrNull()
    }

    val prefix = if (cookies.any { it.name == "auth:token" || it.name == "auth:user" }) "auth:" else ""
    val token = read("${prefix}token")?.takeIf { it.isNotBlank() && it.all { c -> c in '!'..'~' } } ?: return null
    val user = read("${prefix}user") ?: return null
    val id = runCatching { (user.parseAs<JsonObject>()["id"] as? JsonPrimitive)?.longOrNull }.getOrNull() ?: return null
    return if (id > 0) BookmarkSession(id, token) else null
}

private class Folder(val id: Long, name: String) : Filter.CheckBox(name)

private class FolderGroup : Filter.Group<Folder>("Списки закладок (по умолчанию все)", emptyList())

internal class BookmarkFilter :
    Filter.Select<String>(
        "Закладки ReManga",
        arrayOf("Все тайтлы", "Только мои закладки", "Скрыть мои закладки"),
    ) {
    val active: Boolean get() = state != 0
    private var owner: Long? = null

    // KeiSource copies the outer list when the catalog form is unavailable.
    private val group = FolderGroup()
    val folderGroup: Filter.Group<*> get() = group

    fun clear() {
        if (owner == null) return
        owner = null
        group.state = emptyList()
    }

    suspend fun selection(userId: Long, page: Int, load: suspend () -> List<BookmarkFolder>): List<Long> {
        if (owner != userId) {
            clear()
            if (page > 1) throw IOException("Аккаунт ReManga изменился. Примените фильтры заново.")
            val lists = load().distinctBy { it.id }.map { Folder(it.id, it.name) }
            if (lists.isEmpty()) throw IOException("В аккаунте ReManga нет списков закладок.")
            group.state = lists
            owner = userId
        }
        val folders = group.state
        return folders.filter { it.state }.ifEmpty { folders }.map { it.id }
    }

    fun applyTo(url: HttpUrl.Builder, ids: List<Long>) {
        val key = when (state) {
            1 -> "bookmarks"
            2 -> "exclude_bookmarks"
            else -> return
        }
        for (id in ids) url.addQueryParameter(key, id.toString())
    }

    companion object {
        fun hint() = Filter.Header("Войдите на ReManga через WebView. Чтобы выбрать списки, примените фильтр закладок и откройте его снова.")
    }
}
