package eu.kanade.tachiyomi.extension.ru.remanga

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.LocalDate

@Serializable
internal class LogReceipt(val accepted: List<String>, val duplicates: List<String>)

internal class DiagnosticLog(private val dir: File) {
    private fun files() = dir.listFiles { file -> file.extension == "jsonl" } ?: throw IOException("Не удалось прочитать папку логов.")

    @Synchronized
    fun append(entry: JsonObject, today: LocalDate = LocalDate.now()) {
        val oldest = today.minusDays(6)
        files().forEach { file ->
            val day = runCatching { LocalDate.parse(file.nameWithoutExtension) }.getOrNull()
            if (day != null && day < oldest) file.delete()
        }
        val file = dir.resolve("$today.jsonl")
        val bytes = (entry.toString() + "\n").toByteArray()
        if (file.length() + bytes.size <= MAX_FILE_BYTES) file.appendBytes(bytes)
    }

    @Synchronized
    fun clear() = files().forEach { it.delete() }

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
        val temp = File.createTempFile("upload-", ".tmp", dir)
        try {
            temp.writeText(updated)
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
