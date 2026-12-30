package eu.kanade.tachiyomi.extension.ru.remanga

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderInfoTest {
    @Test
    fun serverUsesJarVersionWithoutCallingAndroidStubs() {
        fun androidStub(): Nothing = error("Android API unavailable")
        val reader = ReaderInfo.resolve("Suwayomi-Server", "v2.4.2373", ::androidStub, ::androidStub)
        assertEquals("Suwayomi", reader.name)
        assertEquals("2.4.2373", reader.version)
        assertEquals("Suwayomi 2.4.2373 · Сервер", reader.deviceName(::androidStub))
    }

    @Test
    fun androidUsesTheHostAppAndRetainsTheAndroidVersionSuffix() {
        val reader = ReaderInfo.resolve(null, null, { "Mihon" }, { "0.21.3" })
        assertEquals("Mihon 0.21.3 · Example · Android 16", reader.deviceName { "Example · Android 16" })
        val fork = ReaderInfo.resolve("Another host", "1.0", { "Fork" }, { "2.0-beta" })
        assertEquals("Fork 2.0-beta", fork.label)
    }

    @Test
    fun missingMetadataNeverInventsAReaderOrVersion() {
        val noVersion = ReaderInfo.resolve(null, null, { "Mihon" }, { error("Unavailable") })
        assertEquals("Mihon", noVersion.label)
        val unknown = ReaderInfo.resolve(null, null, { error("Stub!") }, { "1.0" })
        assertEquals("", unknown.label)
        assertEquals("Example", unknown.deviceName { "Example" })
    }
}
