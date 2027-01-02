package eu.kanade.tachiyomi.extension.ru.remanga

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class TitleRecoveryTest {
    @Test
    fun limitsRepeatedReportsButAllowsResetAndClockCorrections() {
        val now = 1_798_800_000_000L
        val day = 86_400_000L
        assertTrue(shouldReportMissingTitle(0L, now))
        assertFalse(shouldReportMissingTitle(now, now))
        assertFalse(shouldReportMissingTitle(now, now + day - 1))
        assertTrue(shouldReportMissingTitle(now, now + day))
        assertTrue(shouldReportMissingTitle(now, now - 1))
    }

    @Test
    fun skipsAnOverlyBroadQueryAndChecksTheCompleteSlugSearch() = runBlocking {
        val queries = mutableListOf<String>()
        val title = TitleContentDto(42)
        val result = recoverTitle(null, "Common name", "specific-title", { title }) { page, query ->
            queries.add(query)
            if (query == "Common name") {
                SearchDto(SearchMetaDto(page, 25), listOf(CatalogItemDto("similar", 15)))
            } else {
                SearchDto(results = listOf(CatalogItemDto("specific-title_", 42)))
            }
        }
        assertEquals(listOf("Common name", "specific title"), queries)
        assertEquals("specific-title_" to title, result)
    }

    @Test
    fun reportsWhyRecoveryFailedWithoutConvertingNetworkFailuresToMissingTitles() = runBlocking {
        val item = CatalogItemDto("name_", 42)
        val reasons = mutableListOf<TitleMiss>()
        suspend fun attempt(results: SearchDto, title: TitleContentDto? = null) {
            assertNull(recoverTitle(null, "Name", "name", { title }, { reasons.add(it) }) { _, _ -> results })
        }
        attempt(SearchDto())
        attempt(SearchDto(results = listOf(CatalogItemDto("other", 77))))
        attempt(SearchDto(results = listOf(item, CatalogItemDto("name_", 21))))
        attempt(SearchDto(SearchMetaDto(1, 6), listOf(item)))
        attempt(SearchDto(results = listOf(item)))
        attempt(SearchDto(results = listOf(item)), TitleContentDto(21))
        val failure = IOException("HTTP 403")
        val error = runCatching {
            recoverTitle(null, "Name", "name", { null }, { reasons.add(it) }) { _, _ -> throw failure }
        }.exceptionOrNull()
        assertEquals(failure, error)
        assertEquals(TitleMiss.entries.toList(), reasons)
    }

    @Test
    fun rejectsReusedAddressesAndOnlyLooksUpEachCandidateOnce() = runBlocking {
        val lookups = mutableListOf<String>()
        val title = TitleContentDto(42)
        val result = recoverTitle(42, "Previous", "old", { dir ->
            lookups.add(dir)
            if (dir == "new") title else TitleContentDto(77)
        }) { _, query ->
            SearchDto(results = listOf(CatalogItemDto(if (query == "Previous") "old_" else "new", 42)))
        }
        assertEquals("new" to title, result)
        assertEquals(listOf("old_", "new"), lookups)
    }

    @Test
    fun skipsTheAddressAlreadyRejectedByTheSavedMapping() = runBlocking {
        val title = TitleContentDto(42)
        val result = recoverTitle(42, "Old", "old", {
            assertEquals("new", it)
            title
        }, rejectedDir = "old_") { page, _ ->
            val item = if (page == 1) CatalogItemDto("old_", 42) else CatalogItemDto("new", 42)
            SearchDto(SearchMetaDto(page, 2), listOf(item))
        }
        assertEquals("new" to title, result)
    }

    @Test
    fun verifiesRenamedAlternateAcrossAllPagesAndReusesItsDetails() = runBlocking {
        val title = TitleContentDto(42, mainName = "Current name")
        var lookups = 0
        val result = recoverTitle(null, "Old", "old", {
            lookups++
            title
        }) { page, query ->
            if (query != title.displayName) {
                SearchDto()
            } else {
                val item = if (page == 1) CatalogItemDto("unrelated", 76) else CatalogItemDto("old_", 42)
                SearchDto(SearchMetaDto(page, 2), listOf(item))
            }
        }
        assertEquals("old_" to title, result)
        assertEquals(1, lookups)
    }

    @Test
    fun verifiesAnUnambiguousMoveOnTheLastSearchPage() = runBlocking {
        val pages = mutableListOf<Int>()
        val lookups = mutableListOf<String>()
        val title = TitleContentDto(42)
        val result = recoverTitle(null, "Old", "old", {
            lookups.add(it)
            title
        }) { page, _ ->
            pages.add(page)
            val item = if (page == 1) CatalogItemDto("old-story", 81) else CatalogItemDto("<01.01.2027>old_", 42)
            SearchDto(SearchMetaDto(page, 2), listOf(item))
        }
        assertEquals(listOf(1, 2), pages)
        assertEquals(listOf("<01.01.2027>old_"), lookups)
        assertEquals("<01.01.2027>old_" to title, result)
    }

    @Test
    fun refusesConflictingEditionsAndTruncatedResultsAcrossPages() = runBlocking {
        for (lastPage in listOf(
            SearchDto(SearchMetaDto(2, 2), listOf(CatalogItemDto("<01.01.2027>old", 94))),
            SearchDto(SearchMetaDto(2, 2), listOf(CatalogItemDto("old_", 94))),
            SearchDto(SearchMetaDto(2, 2), emptyList()),
            SearchDto(SearchMetaDto(2, 3), listOf(CatalogItemDto("other", 94))),
            SearchDto(SearchMetaDto(1, 2), listOf(CatalogItemDto("old_", 42))),
        )) {
            val pages = mutableListOf<Int>()
            val result = recoverTitle(null, "Old", "old", { error("Unverified lookup") }) { page, _ ->
                pages.add(page)
                if (page == 1) SearchDto(SearchMetaDto(1, 2), listOf(CatalogItemDto("old_", 42))) else lastPage
            }
            assertNull(result)
            assertEquals(listOf(1, 2), pages)
        }
    }

    @Test
    fun verifiesSavedIdBeforeSearchingForAChangedName() = runBlocking {
        val title = TitleContentDto(42)
        val result = recoverTitle(42, "Old", "old", { dir ->
            assertEquals("old_", dir)
            title
        }) { _, _ -> error("The exact saved ID already confirms the alternate URL") }
        assertEquals("old_" to title, result)
    }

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
        val result = recoverTitle(42, "Old", "old", { dir ->
            if (dir == "old_") TitleContentDto(24) else title
        }) { page, _ ->
            val item = if (page == 1) CatalogItemDto("old_", 24) else CatalogItemDto("different", 42)
            SearchDto(SearchMetaDto(page, 2), listOf(item))
        }
        assertEquals("different" to title, result)

        var calls = 0
        assertNull(recoverTitle(42, "Old", "old", { dir ->
            assertEquals("old_", dir)
            TitleContentDto(24)
        }) { page, _ ->
            calls++
            SearchDto(SearchMetaDto(page, 100), listOf(CatalogItemDto("old_", 24)))
        })
        assertEquals(5, calls)
    }
}
