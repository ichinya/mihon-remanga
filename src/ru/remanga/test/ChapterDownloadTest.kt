package eu.kanade.tachiyomi.extension.ru.remanga

import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChapterDownloadTest {
    private val paid = chapter(isPaid = true)
    private val mirror = ExChapterDto(777, 2, "7")

    @Test
    fun downloadSurvivesUnlockPurchaseAndMissingHistory() {
        val downloaded = paid.refresh(history = listOf(mirror))
        assertEquals(777L, downloaded.exMangaId { error("Old mapping used") })
        assertEquals("/manga/900ch101", downloaded.url)
        assertEquals("Том 2. Глава 7 Финал", downloaded.name)
        assertEquals("Переводчик", downloaded.scanlator)

        val outage = paid.refresh(previous = downloaded)
        val restored = paid.refresh(previous = outage, history = listOf(mirror), showDate = false)
        assertSameDownload(downloaded, outage)
        assertSameDownload(downloaded, restored)
        assertNull(outage.exMangaId { error("Old mapping used") })
        assertEquals(777L, restored.exMangaId { error("Old mapping used") })

        for (item in listOf(chapter(isPaid = false), chapter(isPaid = true, isBought = true))) {
            val unlocked = item.refresh(previous = restored, history = listOf(mirror))
            assertSameDownload(downloaded, unlocked)
            assertSameDownload(downloaded, item.refresh())
            assertNull(unlocked.exMangaId { error("Old mapping used") })
        }
    }

    @Test
    fun existingExMangaArchiveKeepsItsNameButPagesSwitchToReManga() {
        val old = TestChapter().apply {
            url = "/manga/900ch101"
            name = "Том 2. Глава 7 Финал (бесплатно с 02.01.2027)"
            scanlator = "exmanga"
        }
        assertEquals(777L, old.exMangaId { 777L })
        val matched = paid.refresh(previous = old, history = listOf(ExChapterDto(101)), showDate = false)
        assertSameDownload(old, matched)
        assertEquals(101L, matched.exMangaId { 777L })
        val free = chapter(isPaid = false).refresh(previous = matched, history = listOf(mirror))
        assertSameDownload(old, free)
        assertNull(free.exMangaId { error("Stale ExManga mapping used") })
        val next = chapter(isPaid = false).refresh(previous = free)
        assertSameDownload(old, next)
        assertNull(next.exMangaId { error("Stale ExManga mapping used") })
    }

    @Test
    fun neverAvailableChaptersKeepLockAndOptionalDateUntilReadable() {
        val locked = paid.refresh()
        assertEquals("⏳ Том 2. Глава 7 Финал (бесплатно с 02.01.2027)", locked.name)
        val hiddenDate = paid.refresh(previous = locked, showDate = false)
        assertEquals("⏳ Том 2. Глава 7 Финал", hiddenDate.name)
        val available = paid.refresh(previous = hiddenDate, history = listOf(mirror))
        assertSameDownload(chapter(isPaid = false).refresh(), available)
    }

    @Test
    fun otherTitlesAndTranslationsCannotSupplyAnOldDownloadName() {
        for (other in listOf("/manga/900ch202", "/manga/901ch101")) {
            val unrelated = TestChapter().apply {
                url = other
                name = "Другой перевод"
                scanlator = "exmanga"
            }
            val result = paid.refresh(previous = unrelated, history = listOf(mirror))
            assertSameDownload(chapter(isPaid = false).refresh(), result)
            assertEquals(777L, result.exMangaId { error("Old mapping used") })
        }
    }

    private fun chapter(isPaid: Boolean, isBought: Boolean = false) = ChapterItemDto(
        id = 101,
        tome = 2,
        chapter = "7",
        name = "Финал",
        isPaid = isPaid,
        isBought = isBought,
        pubDate = "2027-01-02T10:00:00Z",
    )

    private fun ChapterItemDto.refresh(
        previous: SChapter? = null,
        history: List<ExChapterDto> = emptyList(),
        showDate: Boolean = true,
    ) = populateChapter(
        TestChapter(),
        titleId = 900,
        showFreeDate = showDate,
        branchPublisher = "Переводчик",
        exMatch = match(ExChapterIndex(history, listOf(this))),
        previousByUrl = listOfNotNull(previous).associateBy { it.url },
    )

    private fun assertSameDownload(expected: SChapter, actual: SChapter) {
        assertEquals(expected.url, actual.url)
        assertEquals(expected.name, actual.name)
        assertEquals(expected.scanlator, actual.scanlator)
    }

    private class TestChapter : SChapter {
        override var url = ""
        override var name = ""
        override var scanlator: String? = null
        override var chapter_number = -1f
        override var date_upload = 0L
        override var memo = JsonObject(emptyMap())
    }
}
