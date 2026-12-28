package eu.kanade.tachiyomi.extension.ru.remanga

import eu.kanade.tachiyomi.source.model.Filter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import java.io.IOException

class RegressionTest {
    @Test
    fun paginationHandlesBooleansNumbersAndLinks() {
        for (next in listOf(null, JsonNull, JsonPrimitive(false), JsonPrimitive(0), JsonPrimitive("false"))) {
            assertFalse(hasNext(next))
        }
        for (next in listOf(JsonPrimitive(true), JsonPrimitive(3), JsonPrimitive("/page/2"))) {
            assertTrue(hasNext(next))
        }
    }

    @Test
    fun malformedCreatorsDoNotHideValidNames() {
        val creators = Json.parseToJsonElement("""{"1":null,"2":[1,null,{"name":[]},{"name":"A"},{"name":"A"}]}""")
        assertEquals("" to "A", extractCreators(creators))
        assertEquals("B" to "", extractCreators(Json.parseToJsonElement("""[{"name":"B"},{}]""")))
    }

    @Test
    fun exactIdWinsAndAmbiguousChapterNumberIsIgnored() {
        val first = ChapterItemDto(2, 2, "3")
        val ambiguous = ChapterItemDto(3, 2, "3")
        val unique = ChapterItemDto(4, 4, "5")
        val index = ExChapterIndex(
            listOf(ExChapterDto(1, 2, "3"), ExChapterDto(2, 2, "3"), ExChapterDto(7, 4, "5")),
            listOf(first, ambiguous, unique),
        )
        assertEquals(2L, first.match(index)?.id)
        assertNull(ambiguous.match(index))
        assertEquals(7L, unique.match(index)?.id)
    }

    @Test
    fun chapterIdentitySurvivesHistoryOutageAndTranslationsNeverShareAFallback() {
        val a = ChapterItemDto(101, 2, "7", isPaid = true)
        val b = ChapterItemDto(202, 2, "7", isPaid = true)
        val originals = listOf(b, a)
        val history = listOf(ExChapterDto(101, 2, "7"))
        val index = ExChapterIndex(history, originals)
        assertNull(b.match(index))
        assertEquals(101L, a.match(index)?.id)
        assertNull(a.match(ExChapterIndex(emptyList(), originals)))
        assertEquals(listOf("/manga/900ch202", "/manga/900ch101"), originals.map { it.chapterUrl(900) })
        assertNull(b.match(ExChapterIndex(history, listOf(b, ChapterItemDto(101, 1, "1")))))
        assertNull(b.match(ExChapterIndex(history + ExChapterDto(5, 2, "7"), listOf(b))))
        assertNull(ChapterItemDto(101, isBought = true).match(index))
        assertNull(ChapterItemDto(101, isPaid = false).match(index))
    }

    @Test
    fun rejectIncompleteDetailsButAcceptATitleWithoutChapters() {
        for (payload in listOf("{}", """{"id":900}""", """{"id":900,"main_name":" "}""", """{"main_name":"A"}""")) {
            assertThrows(IOException::class.java) { Json.decodeFromString<TitleContentDto>(payload).validated() }
        }
        val title = Json.decodeFromString<TitleContentDto>("""{"id":900,"main_name":"A","branches":[]}""")
        assertTrue(title.validated().branches.isEmpty())
    }

    @Test
    fun validateExApiAndParseLoginAndRegistrationTokens() {
        assertTrue(validExApi("https://example.org/api"))
        for (bad in listOf("http://example.org", "https://a@example.org", "https://example.org?x", "https://example.org#x")) {
            assertFalse(validExApi(bad))
        }
        assertNull(authToken(JsonNull))
        assertEquals("one", authToken(JsonPrimitive("one")))
        assertEquals("two", authToken(Json.parseToJsonElement("""{"access_token":"two"}""")))
    }

    @Test
    fun filtersBelongToApiButArbitraryUrlsDoNot() {
        assertTrue(catalogFormUrl("https://api.remanga.org/api").isRemangaApi)
        assertTrue("https://api.remanga.org/api/v2/titles/".toHttpUrl().isRemangaApi)
        assertFalse("https://other.example/api/forms/titles/".toHttpUrl().isRemangaApi)
        assertFalse("https://api.remanga.org/api/forms/users/".toHttpUrl().isRemangaApi)
    }

    @Test
    fun ratingUsesNumberOfRatingsAndHandlesMissingValues() {
        val title = Json.decodeFromString<TitleContentDto>("""{"avg_rating":"9.7","count_rating":6588}""")
        assertEquals("Рейтинг — 9,7 ★ (голосов: 6588)", title.ratingLabel())
        assertEquals("Рейтинг — 10 ★", TitleContentDto(avgRating = JsonPrimitive(10)).ratingLabel())
        assertNull(TitleContentDto(avgRating = JsonPrimitive(0)).ratingLabel())
        assertNull(TitleContentDto(avgRating = JsonPrimitive(11)).ratingLabel())
        assertNull(TitleContentDto(avgRating = JsonPrimitive("bad")).ratingLabel())
    }

    @Test
    fun preferredTitleFallsBackWhenTheSelectedLanguageIsMissing() {
        assertEquals("Фогленд", preferredTitle(" Фогленд ", "Fogland", preferEnglish = false))
        assertEquals("Fogland", preferredTitle("Фогленд", " Fogland ", preferEnglish = true))
        assertEquals("Фогленд", preferredTitle("Фогленд", " ", preferEnglish = true))
        assertEquals("Fogland", preferredTitle(null, "Fogland", preferEnglish = false))
        assertNull(preferredTitle(" ", null, preferEnglish = true))
    }

    @Test
    fun alternativesFollowTheRatingAndSynopsisWithoutRepeatingTheDisplayedTitle() {
        val url = "https://remanga.org".toHttpUrl()
        val title = Json.decodeFromString<TitleContentDto>(
            """{"main_name":"Фогленд","secondary_name":"Fogland","another_name":"포그랜드 / fogland / ФОГЛЕНД / 포그랜드",
                "description":"<p>Текст</p>","avg_rating":"9.7","count_rating":42}""",
        )
        assertEquals(
            "Рейтинг — 9,7 ★ (голосов: 42)\n\nТекст\n\nАльтернативные названия\nFogland\n포그랜드",
            title.descriptionFor("Фогленд", url, showRating = true),
        )
        assertEquals(
            "Текст\n\nАльтернативные названия\nФогленд\n포그랜드",
            title.descriptionFor("Fogland", url, showRating = false),
        )
    }

    @Test
    fun missingNamesOmitTheSectionAndSlashesInsideNamesArePreserved() {
        val url = "https://remanga.org".toHttpUrl()
        val title = TitleContentDto(mainName = "Фогленд", secondaryName = " ", anotherName = " Фогленд ")
        assertNull(title.descriptionFor("Фогленд", url, showRating = false))
        val aliases = TitleContentDto(anotherName = "Fate/stay night / A, B /  / Синоним")
        assertEquals(
            "Альтернативные названия\nFate/stay night\nA, B\nСиноним",
            aliases.descriptionFor("Название", url, showRating = true),
        )
    }

    @Test
    fun chapterSortingUsesServerOrderingEvenBeforeTheFilterFormLoads() {
        val filters = filterList(null)
        val sort = filters.filterIsInstance<Filter.Select<*>>().first { it.name == "Сортировка" }
        fun ordering(): String? = "https://example.org".toHttpUrl().newBuilder()
            .apply { addCatalogFilters(filters) }.build().queryParameter("ordering")
        assertEquals("-views", ordering())
        sort.state = sort.values.indexOfFirst { it == "Сначала больше глав" }
        assertEquals("-count_chapters", ordering())
        sort.state = sort.values.indexOfFirst { it == "Сначала меньше глав" }
        assertEquals("count_chapters", ordering())
    }

    @Test
    fun appliedTagsAreGroupedInTheHeadingAndReturnToAlphabeticalOrderWhenCleared() {
        Injekt.addSingleton<Json>(Json)
        val options = Json.parseToJsonElement(
            """{"types":[],"age_limit":[],"status":[],"translate_status":[],
            "genres":[{"name":"Юмор","id":9},{"name":"Боевик","id":3},{"name":"Арт","id":1}],
            "categories":[{"name":"Спорт","id":12}]}""",
        )
        val filters = filterList(options)
        fun group(i: Int = 0) = filters.filterIsInstance<Filter.Group<*>>().filter { it.state.firstOrNull() is Filter.TriState }[i]
        fun tags(i: Int = 0) = group(i).state.filterIsInstance<Filter.TriState>()
        fun query() = "https://example.org".toHttpUrl().newBuilder().apply { addCatalogFilters(filters) }.build()
        assertEquals(listOf("Арт", "Боевик", "Юмор"), tags().map { it.name })
        tags()[2].state = Filter.TriState.STATE_INCLUDE
        tags()[1].state = Filter.TriState.STATE_EXCLUDE
        tags(1)[0].state = Filter.TriState.STATE_EXCLUDE
        val url = query()
        assertEquals("9", url.queryParameter("genres"))
        assertEquals("3", url.queryParameter("exclude_genres"))
        assertEquals("12", url.queryParameter("exclude_categories"))
        assertEquals("Жанры\nВключены: Юмор\nИсключены: Боевик", group().name)
        assertEquals("Категории\nИсключены: Спорт", group(1).name)
        assertEquals(listOf("Юмор", "Боевик", "Арт"), tags().map { it.name })
        tags().forEach { it.state = Filter.TriState.STATE_IGNORE }
        assertNull(query().queryParameter("genres"))
        assertEquals("Жанры", group().name)
        assertEquals(listOf("Арт", "Боевик", "Юмор"), tags().map { it.name })
    }
}
