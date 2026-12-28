package eu.kanade.tachiyomi.extension.ru.remanga

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.time.LocalDate

class DiagnosticLogTest {
    @get:Rule val folder = TemporaryFolder()
    private val today = LocalDate.of(2026, 12, 16)
    private val log by lazy { DiagnosticLog(folder.root) }

    private fun entry(id: String, message: String = "Ошибка входа") = buildJsonObject {
        put("id", id)
        put("ts", 1796143740000L)
        put("msg", message)
    }

    @Test
    fun retentionIncludesTodayAndSixPreviousDays() {
        val expired = folder.newFile("2026-12-09.jsonl")
        val kept = folder.newFile("2026-12-10.jsonl")
        val other = folder.newFile("other.jsonl")
        log.append(entry("new"), today)
        assertFalse(expired.exists())
        assertTrue(kept.exists())
        assertTrue(other.exists())
    }

    @Test
    fun onlyOwnedLegacyJournalsAreMigratedExportedUploadedAndRemoved() {
        val old = folder.newFolder("logs")
        val migrated = DiagnosticLog(old.resolve("remanga"), old)
        val owned = buildJsonObject {
            put("source", "remanga")
            put("ver", "remanga-v1.6.232")
            put("level", "ERROR")
            put("msg", "ours")
            put("id", "ours")
            put("ts", 123L)
        }
        val data = owned.toString() + "\n"
        val mixed = old.resolve("2026-12-14.jsonl").apply { writeText(data + entry("foreign")) }
        val unknown = old.resolve("2026-12-15.jsonl").apply { writeText(entry("foreign").toString()) }
        val valid = old.resolve("2026-12-16.jsonl").apply { writeText(data) }
        val unrelated = old.resolve("other.jsonl").apply { writeText(data) }
        assertEquals(owned.toString(), migrated.recentText { it.toString() })
        assertFalse(valid.exists())
        val nested = old.resolve("remanga/other.jsonl").apply { writeText(entry("other").toString()) }
        val sent = mutableListOf<String>()
        migrated.upload {
            sent.add(it.decodeToString())
            LogReceipt(emptyList(), emptyList())
        }
        assertEquals(listOf(data), sent)
        assertTrue(migrated.clear())
        assertTrue(listOf(mixed, unknown, unrelated, nested).all { it.isFile })
        assertEquals(data + entry("foreign"), mixed.readText())
        assertEquals("", migrated.recentText { it.toString() })
    }

    @Test
    fun overflowKeepsNewestWholeLinesAndWriteErrorsAreReported() {
        val result = (1..70).map { log.append(entry(it.toString(), "Я".repeat(4000)), today) }
        assertTrue(LogWrite.ROTATED in result)
        val file = folder.root.resolve("$today.jsonl")
        assertTrue(file.length() <= 512 * 1024)
        val ids = file.readLines().map { (Json.parseToJsonElement(it) as JsonObject)["id"].toString().trim('"').toInt() }
        assertEquals((ids.first()..70).toList(), ids)
        assertTrue(ids.first() > 1)
        assertEquals(LogWrite.FAILED, log.append(entry("bad", "x".repeat(33000)), today))
        val blocked = DiagnosticLog(folder.newFile("not-a-directory"))
        assertEquals(LogWrite.FAILED, blocked.append(entry("test"), today))
    }

    @Test
    fun partialReceiptKeepsRejectedAndConcurrentAppend() {
        listOf("one", "two", "three").forEach { log.append(entry(it), today) }
        log.upload {
            log.append(entry("four"), today)
            LogReceipt(listOf("one", "four"), listOf("two"))
        }
        assertEquals(listOf(entry("three"), entry("four")).joinToString("\n"), log.recentText { it.toString() })
        log.upload { LogReceipt(listOf("three"), listOf("four")) }
        assertEquals("", log.recentText { it.toString() })
    }

    @Test
    fun noAcknowledgementDoesNotDeleteLocalData() {
        log.append(entry("one"), today)
        assertThrows(IOException::class.java) { log.upload { throw IOException() } }
        log.upload { LogReceipt(emptyList(), emptyList()) }
        assertEquals(entry("one").toString(), log.recentText { it.toString() })
    }

    @Test
    fun clearWhileSendingDoesNotRestoreOldRecords() {
        log.append(entry("one"), today)
        log.upload {
            log.clear()
            log.append(entry("two"), today)
            LogReceipt(listOf("one"), emptyList())
        }
        assertEquals(entry("two").toString(), log.recentText { it.toString() })
    }

    @Test
    fun uploadRespectsUtf8AndKeepsWholeJsonLines() {
        val message = "Я".repeat(4000)
        log.append(entry("one", message), today)
        log.upload { bytes ->
            val json = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as JsonObject
            assertEquals(entry("one")["id"], json["id"])
            assertEquals(entry("one", message), json)
            assertTrue(bytes.size <= 32 * 1024)
            LogReceipt(listOf("one"), emptyList())
        }
    }

    @Test
    fun largeLegacyFilesAreSplitByByteLengthWithoutCuttingLines() {
        val old = folder.newFile("2026-12-15.jsonl")
        old.writeText((0..69).joinToString("\n") { entry("$it", "Я".repeat(4000)).toString() })
        var calls = 0
        log.upload { bytes ->
            calls++
            assertTrue(bytes.size <= 512 * 1024)
            val ids = bytes.decodeToString(throwOnInvalidSequence = true).trimEnd().lines().map {
                (Json.parseToJsonElement(it) as JsonObject)["id"].toString().trim('"')
            }
            LogReceipt(ids, emptyList())
        }
        assertEquals(2, calls)
        assertFalse(old.exists())
    }

    @Test
    fun boundedTextIncludesLatestWholeMessages() {
        repeat(30) { log.append(entry("$it", "x".repeat(3000)), today) }
        val text = log.recentText { it.toString() }
        assertTrue(text.length <= 48000)
        assertEquals(entry("29", "x".repeat(3000)).toString(), text.lines().last())
        text.lines().forEach { Json.parseToJsonElement(it) }
    }
}
