package eu.kanade.tachiyomi.extension.ru.remanga

import eu.kanade.tachiyomi.source.model.Filter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton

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
        val index = ExChapterIndex(listOf(ExChapterDto(1, 2, "3"), ExChapterDto(2, 2, "3"), ExChapterDto(7, 4, "5")))
        assertEquals(2L, index.match(2, 2, "3")?.id)
        assertNull(index.match(3, 2, "3"))
        assertEquals(7L, index.match(3, 4, "5")?.id)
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
    fun appliedTagsAreGroupedInTheHeadingAndReturnToAlphabeticalOrderWhenCleared() {
        Injekt.addSingleton<Json>(Json)
        val options = Json.parseToJsonElement(
            """{"types":[],"age_limit":[],"status":[],"translate_status":[],
            "genres":[{"name":"Юмор","id":9},{"name":"Боевик","id":3},{"name":"Арт","id":1}],
            "categories":[{"name":"Спорт","id":12}]}""",
        )
        val filters = filterList(options)
        fun group(i: Int = 0) = filters.filterIsInstance<Filter.Group<*>>()[i]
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
