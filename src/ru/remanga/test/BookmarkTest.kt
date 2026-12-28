package eu.kanade.tachiyomi.extension.ru.remanga

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Cookie
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import java.io.IOException

class BookmarkTest {
    private val catalog = "https://api.remanga.org/api/v2/search/catalog/".toHttpUrl()

    @Before
    fun setupJson() {
        Injekt.addSingleton<Json>(Json)
    }

    private fun cookie(name: String, value: String) = Cookie.Builder().domain("remanga.org").name(name).value(value).build()

    @Test
    fun webViewLoginIsScopedToPrivateRemangaApiRequests() {
        val user = cookie("auth:user", "%7B%22id%22%3A543%2C%22username%22%3A%22reader%22%7D")
        val session = requireNotNull(bookmarkSession(listOf(user, cookie("auth:token", "abc%2Bdef%3D"))))
        assertEquals(543L, session.userId)
        val request = session.request(catalog, Headers.Builder().build())
        assertEquals("Bearer abc+def=", request.header("Authorization"))
        assertTrue(request.cacheControl.noCache && request.cacheControl.noStore)
        assertFalse(request.url.toString().contains("abc"))
        assertEquals(BookmarkRequest, request.tag(BookmarkRequest::class.java))
        for (url in listOf("https://exmanga.org/api/", "http://api.remanga.org/api/v2/", "https://api.remanga.org:8999/api/v2/")) {
            assertThrows(IllegalArgumentException::class.java) { session.request(url.toHttpUrl(), request.headers) }
        }
    }

    @Test
    fun missingOrBrokenLoginNeverUsesPartialCredentials() {
        val user = cookie("auth:user", """{"id":"12"}""")
        val token = cookie("auth:token", "valid")
        assertNull(bookmarkSession(emptyList()))
        assertNull(bookmarkSession(listOf(user, cookie("token", "legacy"))))
        assertNull(bookmarkSession(listOf(user, cookie("auth:token", "abc%0Abad"))))
        assertNull(bookmarkSession(listOf(cookie("auth:user", "%xx"), token)))
        assertNull(bookmarkSession(listOf(cookie("auth:user", """{"id":0}"""), token)))
        assertEquals(12L, bookmarkSession(listOf(user, token))?.userId)
        assertEquals(42L, bookmarkSession(listOf(cookie("user", """{"id":42}"""), cookie("token", "old")))?.userId)
    }

    @Test
    fun includeOrExcludeActualFoldersAlongsideCatalogSorting() = runBlocking {
        val filters = filterList(null)
        val mode = filters.filterIsInstance<BookmarkFilter>().single()
        assertFalse(mode.active)
        mode.state = 1
        val sort = filters.filterIsInstance<Filter.Select<*>>().first()
        sort.state = sort.values.indexOfFirst { it == "Сначала больше глав" }
        var calls = 0
        suspend fun request(page: Int) = mode.selection(17, page) {
            calls++
            Json.decodeFromString<BookmarkFolders>(
                """{"results":[{"id":42,"name":"Читаю"},{"id":559,"name":"Мой список"}]}""",
            ).results
        }.let { selected ->
            catalog.newBuilder().apply {
                addCatalogFilters(filters)
                mode.applyTo(this, selected)
            }.build()
        }
        assertEquals(listOf("42", "559"), request(1).queryParameterValues("bookmarks"))
        val folders = filters.filterIsInstance<Filter.Group<*>>().single().state.filterIsInstance<Filter.CheckBox>()
        assertEquals(listOf("Читаю", "Мой список"), folders.map { it.name })
        folders.last().state = true
        mode.state = 2
        val url = request(1)
        assertNull(url.queryParameter("bookmarks"))
        assertEquals(listOf("559"), url.queryParameterValues("exclude_bookmarks"))
        assertEquals("-count_chapters", url.queryParameter("ordering"))
        assertEquals(url, request(2))
        assertEquals(1, calls)
        mode.state = 0
        assertTrue(request(1).queryParameterNames.none { it.endsWith("bookmarks") })
        mode.clear()
        assertTrue(mode.folderGroup.state.isEmpty())
    }

    @Test
    fun coldFilterCopySeesSelectionsAndAccountChanges() = runBlocking {
        val copy = FilterList(buildList {
            addAll(filterList(null))
            add(Filter.Separator())
            add(Filter.Header("Reset"))
        })
        val mode = copy.filterIsInstance<BookmarkFilter>().single()
        val group = copy.filterIsInstance<Filter.Group<*>>().single()
        mode.selection(1, 1) { listOf(BookmarkFolder(3, "A"), BookmarkFolder(4, "B")) }
        val boxes = group.state.filterIsInstance<Filter.CheckBox>()
        assertEquals(listOf("A", "B"), boxes.map { it.name })
        boxes.last().state = true
        assertEquals(listOf(4L), mode.selection(1, 2) { error("reloaded") })
        mode.selection(2, 1) { listOf(BookmarkFolder(5, "C")) }
        assertEquals("C", (group.state.single() as Filter.CheckBox).name)
        mode.clear()
        assertTrue(group.state.isEmpty())
    }

    @Test
    fun newAccountDoesNotReusePreviousFoldersOrContinuePreviousPage() {
        val filter = BookmarkFilter()
        runBlocking { filter.selection(1, 1) { listOf(BookmarkFolder(3, "Old")) } }
        assertThrows(IOException::class.java) { runBlocking { filter.selection(2, 2) { error("must restart") } } }
        assertThrows(IOException::class.java) { runBlocking { filter.selection(2, 1) { emptyList() } } }
        assertEquals(listOf(8L), runBlocking { filter.selection(2, 1) { listOf(BookmarkFolder(8, "New")) } })
    }
}
