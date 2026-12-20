package app.zdes.data

import android.content.Context
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class Origin(val label: String) { CAMERA("Камера"), GALLERY("Галерея"), TEXT("Поиск") }

@Serializable
data class Attempt(
    val id: String = UUID.randomUUID().toString(),
    val time: Long = System.currentTimeMillis(),
    val origin: Origin,
    val query: String = "",
    val name: String = "",
    val address: String = "",
    val key: String? = null,
    val person: Int? = null,
    val plaque: Int? = null,
    val reason: String = "",
    val note: String = "",
    val attached: Boolean = false,
) {
    val missed get() = reason.isNotEmpty()
    val title get() = query.ifBlank { name.ifBlank { note.ifBlank { "Доска не найдена" } } }
}

// Small bounded local journal. Neither recognition descriptors nor device positions are serialized.
class Journal(context: Context) {
    private val prefs = context.getSharedPreferences("journal-v1", Context.MODE_PRIVATE)
    private val directory = context.noBackupFilesDir
    private val rows = MutableStateFlow(runCatching {
        Json.decodeFromString<List<Attempt>>(prefs.getString("rows", "[]")!!)
    }.getOrDefault(emptyList()))
    val entries = rows.asStateFlow()

    fun file(id: String) = File(directory, "scan-${UUID.fromString(id)}.jpg")

    private fun store(next: List<Attempt>) {
        val keep = next.take(100)
        val ids = keep.mapTo(mutableSetOf()) { it.id }
        rows.value.filter { it.attached && it.id !in ids }.forEach { file(it.id).delete() }
        prefs.edit().putString("rows", Json.encodeToString(keep)).apply()
        rows.value = keep
    }

    @Synchronized fun add(item: Attempt) = store(listOf(item) + rows.value.filterNot { it.id == item.id })
    @Synchronized fun remove(id: String) = store(rows.value.filterNot { it.id == id })
    @Synchronized fun clear() = store(emptyList())
    @Synchronized fun edit(id: String, change: (Attempt) -> Attempt) =
        store(rows.value.map { if (it.id == id) change(it) else it })

    // Only on explicit request, using the rotated, resized and re-encoded camera/gallery JPEG.
    @Synchronized fun attach(id: String, jpeg: ByteArray) {
        require(rows.value.any { it.id == id && it.missed && !it.attached })
        val target = file(id)
        try {
            target.writeBytes(jpeg)
            edit(id) { it.copy(attached = true) }
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }
}

fun journalCsv(entries: List<Attempt>): String = buildString {
    append("\uFEFF")
    fun row(vararg values: String) {
        append(values.joinToString(";") {
            val safe = if (it.trimStart().firstOrNull() in listOf('=', '+', '-', '@')) "'$it" else it
            "\"" + safe.replace("\"", "\"\"") + "\""
        })
        append("\r\n")
    }
    row("Дата и время", "Откуда", "Запрос", "Статус", "Результат", "Адрес доски", "Причина", "Заметка")
    for (a in entries) row(java.time.Instant.ofEpochMilli(a.time).toString(), a.origin.label, a.query,
        if (a.missed) "Не найдено" else "Найдено", a.name, a.address, a.reason, a.note)
}
