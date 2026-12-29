package eu.kanade.tachiyomi.extension.ru.remanga

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TitleRecoveryTest {
    @Test
    fun restoresTheExactAddressReportedBySearch() = runBlocking {
        for ((oldDir, dir, id) in listOf(
            Triple("tower_of_god", "tower_of_god_", 160L),
            Triple("19651-with-god-up-level", "19651-with-god-up-level_", 19651L),
            Triple("crying-disgust", "<29.04.2026>crying-disgust_", 85389L),
            Triple("<01.02.2025>title_", "<02.03.2026>title", 42L),
        )) {
            val item = CatalogItemDto(dir, id)
            val title = TitleContentDto(id)
            val result = recoverTitle(null, "Old name", oldDir, find = {
                assertEquals(dir, it)
                title
            }) { _, _ ->
                SearchDto(results = listOf(CatalogItemDto("${oldDir}-spin-off", 99), item, item))
            }
            assertEquals(dir to title, result)
        }
    }

    @Test
    fun refusesOtherEditionsAmbiguousOrIncompleteSearchesAndInvalidIds() = runBlocking {
        val item = CatalogItemDto("tower_of_god_", 160)
        for (results in listOf(
            SearchDto(results = listOf(CatalogItemDto("tower-of-god_", 160))),
            SearchDto(results = listOf(CatalogItemDto("tower_of_god__", 160))),
            SearchDto(results = listOf(item, CatalogItemDto("<01.01.2026>tower_of_god", 123))),
            SearchDto(results = listOf(item, CatalogItemDto(item.dir, 123))),
            SearchDto(SearchMetaDto(totalPages = 2), listOf(item)),
            SearchDto(results = listOf(CatalogItemDto(item.dir, 0))),
            SearchDto(results = listOf(CatalogItemDto(item.dir))),
        )) {
            assertNull(recoverTitle(null, "Tower of God", "tower_of_god", { error("Unexpected lookup") }) { _, _ -> results })
        }
    }

    @Test
    fun refusesAChangedIdBetweenSearchAndDetails() = runBlocking {
        val results = SearchDto(results = listOf(CatalogItemDto("tower_of_god_", 160)))
        assertNull(recoverTitle(null, "Tower of God", "tower_of_god", { TitleContentDto(99) }) { _, _ -> results })
    }

    @Test
    fun verifiesRenamedTitleAgainstCurrentSearchWithoutDownloadingDetailsTwice() = runBlocking {
        val dir = "i-am-alone-with-bugs_"
        val title = TitleContentDto(10090, mainName = "Одиночный игрок-багоюзер")
        val searches = mutableListOf<String>()
        val lookups = mutableListOf<String>()
        val result = recoverTitle(null, "I am alone with bugs", "i-am-alone-with-bugs", {
            lookups.add(it)
            title
        }) { _, query ->
            searches.add(query)
            if (query == title.displayName) SearchDto(results = listOf(CatalogItemDto(dir, title.id))) else SearchDto()
        }
        assertEquals(dir to title, result)
        assertEquals(listOf("I am alone with bugs", title.displayName), searches)
        assertEquals(listOf(dir), lookups)
    }

    @Test
    fun alternateAddressAloneIsNotEnoughToRecoverATitle() = runBlocking {
        val title = TitleContentDto(42, mainName = "New name")
        for (results in listOf(
            SearchDto(),
            SearchDto(results = listOf(CatalogItemDto("old_", 24))),
            SearchDto(results = listOf(CatalogItemDto("<02.03.2026>old_", 42))),
            SearchDto(SearchMetaDto(totalPages = 2), listOf(CatalogItemDto("old_", 42))),
        )) {
            assertNull(recoverTitle(null, "Old", "old", { title }) { _, query ->
                if (query == title.displayName) results else SearchDto()
            })
        }
        assertNull(recoverTitle(24, "Old", "old", { title }) { _, _ -> SearchDto() })
    }

    @Test
    fun savedIdWinsAcrossPagesAndSearchRemainsBounded() = runBlocking {
        val title = TitleContentDto(42)
        val result = recoverTitle(42, "Old", "old", { title }) { page, _ ->
            val item = if (page == 1) CatalogItemDto("old_", 24) else CatalogItemDto("different", 42)
            SearchDto(SearchMetaDto(page, 2), listOf(item))
        }
        assertEquals("different" to title, result)

        var calls = 0
        assertNull(recoverTitle(42, "Old", "old", { error("Unexpected lookup") }) { page, _ ->
            calls++
            SearchDto(SearchMetaDto(page, 100), listOf(CatalogItemDto("old_", 24)))
        })
        assertEquals(5, calls)
    }
}
