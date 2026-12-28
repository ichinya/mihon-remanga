package eu.kanade.tachiyomi.extension.ru.remanga

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.LocalDate

@Serializable
internal class LogReceipt(val accepted: List<String>, val duplicates: List<String>)

internal enum class LogWrite { SAVED, ROTATED, FAILED }

internal class DiagnosticLog(private val dir: File, private val legacyDir: File? = null) {
    private var migrated = false

    private fun files(): List<File> {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Не удалось создать папку логов.")
        if (!migrated && legacyDir != null) {
            // Never split or delete mixed files in the host's shared logs directory.
            legacyDir.listFiles()?.filter { it.isJournal() }?.forEach { old ->
                val target = dir.resolve(old.name)
                if (!target.exists() && old.length() in 1..MAX_FILE_BYTES.toLong()) {
                    try {
                        val lines = old.readLines()
                        if (lines.isNotEmpty() && lines.all(::isLegacyEntry)) Files.move(old.toPath(), target.toPath())
                    } catch (_: IOException) {
                        // An inaccessible legacy file must not block new diagnostics.
                    }
                }
            }
            migrated = true
        }
        return dir.listFiles()?.filter { it.isJournal() } ?: throw IOException("Не удалось прочитать папку логов.")
    }

    private fun File.isJournal() = isFile && !Files.isSymbolicLink(toPath()) && extension == "jsonl" &&
        runCatching { LocalDate.parse(nameWithoutExtension) }.isSuccess

    private fun isLegacyEntry(line: String): Boolean {
        val entry = parse(line) ?: return false
        fun field(key: String) = (entry[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return field("ver")?.startsWith("remanga-v") == true && field("source") in setOf("remanga", "exmanga") &&
            field("level") in setOf("INFO", "ERROR") && !field("id").isNullOrBlank() &&
            (entry["ts"] as? JsonPrimitive)?.longOrNull != null && field("msg") != null
    }

    @Synchronized
    fun append(entry: JsonObject, today: LocalDate = LocalDate.now()): LogWrite = try {
        val oldest = today.minusDays(6)
        files().filter { LocalDate.parse(it.nameWithoutExtension) < oldest }.forEach { it.delete() }
        val file = dir.resolve("$today.jsonl")
        val bytes = (entry.toString() + "\n").toByteArray()
        when {
            bytes.size > MAX_LINE_BYTES || Files.isSymbolicLink(file.toPath()) -> LogWrite.FAILED
            file.length() + bytes.size <= MAX_FILE_BYTES -> {
                file.appendBytes(bytes)
                LogWrite.SAVED
            }
            else -> {
                // Leave headroom so a burst of errors does not rewrite the file on every append.
                val previous = file.readBytes()
                val start = previous.indexOfNewlineAfter(previous.size - MAX_FILE_BYTES * 3 / 4)
                replace(file, previous.copyOfRange(start, previous.size) + bytes)
                LogWrite.ROTATED
            }
        }
    } catch (_: IOException) {
        LogWrite.FAILED
    } catch (_: SecurityException) {
        LogWrite.FAILED
    }

    private fun ByteArray.indexOfNewlineAfter(offset: Int): Int {
        for (i in offset.coerceAtLeast(0) until size) if (this[i] == '\n'.code.toByte()) return i + 1
        return size
    }

    @Synchronized
    fun clear(): Boolean = files().map { it.delete() }.all { it }

    @Synchronized
    fun recentText(format: (JsonObject) -> String): String {
        val result = ArrayDeque<String>()
        var remaining = 48_000
        for (file in files().sortedByDescending { it.name }) {
            for (line in file.readLines().asReversed()) {
                val entry = parse(line) ?: continue
                val text = format(entry)
                if (text.length + 1 > remaining) return result.joinToString("\n")
                result.addFirst(text)
                remaining -= text.length + 1
            }
        }
        return result.joinToString("\n")
    }

    // Keep the original file until a receipt arrives. Only remove acknowledged lines
    // from the snapshot, keeping any new entries appended while the request was in flight.
    fun upload(send: (ByteArray) -> LogReceipt): String {
        val pending = synchronized(this) { files().sortedBy { it.name }.take(8) }
        var sent = 0
        var retained = 0
        for (file in pending) {
            val snapshot = synchronized(this) { if (file.exists()) file.readText() else null } ?: continue
            val lines = snapshot.lineSequence().filterNot { it.isBlank() }.toList()
            val confirmed = mutableSetOf<String>()
            val batch = ByteArrayOutputStream()
            val ids = mutableSetOf<String>()
            fun flush() {
                if (ids.isEmpty()) return
                val receipt = send(batch.toByteArray())
                confirmed += receipt.accepted.filter { it in ids }
                confirmed += receipt.duplicates.filter { it in ids }
                ids.clear()
                batch.reset()
            }
            val lineIds = lines.map { line ->
                val entry = parse(line) ?: return@map null
                val id = (entry["id"] as? JsonPrimitive)?.contentOrNull ?: return@map null
                val bytes = line.toByteArray()
                if (bytes.size > MAX_LINE_BYTES) return@map null
                if (batch.size() + bytes.size + 1 > MAX_FILE_BYTES || ids.size >= 1000) flush()
                batch.write(bytes)
                batch.write('\n'.code)
                ids.add(id)
                id
            }
            flush()
            val left = lines.filterIndexed { index, _ -> lineIds[index] !in confirmed }
            retained += left.size
            sent += lines.size - left.size
            if (confirmed.isNotEmpty()) removeConfirmed(file, snapshot, left)
        }
        return when {
            retained > 0 -> "Подтверждено записей: $sent. Сохранено без подтверждения: $retained."
            sent > 0 -> "Отправлено записей: $sent"
            else -> "Логов нет"
        }
    }

    private fun parse(line: String): JsonObject? = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()

    @Synchronized
    private fun removeConfirmed(file: File, snapshot: String, left: List<String>) {
        if (!file.exists()) return
        val current = file.readText()
        if (!current.startsWith(snapshot)) return
        val updated = left.joinToString("") { "$it\n" } + current.substring(snapshot.length)
        if (updated.isEmpty()) {
            if (!file.delete()) throw IOException("Не удалось обновить журнал.")
            return
        }
        replace(file, updated.toByteArray())
    }

    private fun replace(file: File, bytes: ByteArray) {
        val temp = File.createTempFile("journal-", ".tmp", dir)
        try {
            temp.writeBytes(bytes)
            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private companion object {
        const val MAX_FILE_BYTES = 512 * 1024
        const val MAX_LINE_BYTES = 32 * 1024
    }
}
