package eu.kanade.tachiyomi.extension.ru.remanga

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
