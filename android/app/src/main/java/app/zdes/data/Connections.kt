package app.zdes.data

import kotlin.math.*

data class Connection(
    val kind: String, val title: String, val explanation: String,
    val target: LocalPlaque? = null, val person: RelationItem? = null,
)

fun LocalPlaque.heading() = name.removePrefix("Мемориальная доска ").ifBlank { name }
fun LocalPlaque.streetAddress() = address.split(", ").dropWhile {
    it.endsWith("АО") || it.startsWith("муниципальный округ ")
}.joinToString(", ").ifBlank { address }

private val fields = setOf("Скульптор", "Архитектор", "Художник", "Год установки", "Материал")
private fun LocalPlaque.metadata() = text.substringAfter("О доске\n", "").substringBefore("\n\n")
    .lineSequence().filter { it.substringBefore(" — ") in fields }
    .associate { it.substringBefore(" — ") to it.substringAfter(" — ").trim() }
    .filterValues { it.isNotBlank() && it.first().isLetterOrDigit() && !it.startsWith("неизвест", true) }

// These edges describe the plaques, never inferred friendships between their subjects.
fun plaqueLinks(focus: LocalPlaque, all: List<LocalPlaque>): List<Connection> {
    val out = mutableListOf<Connection>()
    val linked = mutableSetOf(focus.key)
    val place = focus.address.trim()
    fun link(p: LocalPlaque, label: String, reason: String) {
        if (linked.add(p.key)) out += Connection(label, p.heading(), reason, target = p)
    }
    if (place.any { it.isDigit() } && "ориентир" !in place && "требует сверки" !in place) {
        all.filter { it.address.trim().equals(place, ignoreCase = true) }
            .forEach { link(it, "Один адрес", place) }
    }
    val meta = focus.metadata()
    for (role in listOf("Скульптор", "Архитектор", "Художник")) {
        val credit = meta[role]?.takeIf { it.length >= 4 } ?: continue
        out += Connection(role, credit, "Авторство указано в описании доски «${focus.heading()}».")
        val line = "$role — $credit"
        all.filter { it.key !in linked && line in it.text && it.metadata()[role] == credit }
            .forEach { link(it, role, "Обе доски подписаны одинаково.\n$role — $credit") }
    }
    // Allow exploration even from addresses with only one plaque. Use catalog points only.
    val lat = focus.lat
    val lon = focus.lon
    if (lat != null && lon != null) {
        val scale = cos(Math.toRadians(lat))
        all.asSequence().filter { it.key !in linked && it.lat != null && it.lon != null }
            .map { it to hypot(it.lat!! - lat, (it.lon!! - lon) * scale) * 111_200 }
            .filter { it.second in 1.0..500.0 }.sortedBy { it.second }.take(4)
            .forEach { (p, d) ->
                link(p, "Рядом", "Около ${d.roundToInt()} м между точками каталога по прямой.\n${p.address}")
            }
    }
    if (place.isNotBlank()) out += Connection("Место", focus.streetAddress(), place)
    meta["Год установки"]?.let { out += Connection("Установка", it, "Год установки доски по данным каталога.") }
    meta["Материал"]?.let { out += Connection("Материал", it, "Из этого материала выполнена доска.") }
    if (out.size < 4 && focus.text.isNotBlank()) out += Connection("Текст", "О доске", focus.text)
    if (out.size < 4) out += Connection("Источник", "Откуда данные", focus.source)
    return out
}

fun PersonCard.connections(): List<Connection> = buildList {
    relations.filter { it.caption.isNotBlank() }.forEach {
        add(Connection(if (it.toType == "person") "Человек" else "Связь", it.caption, it.caption,
            person = it.takeIf { it.toType == "person" }))
    }
    plaques.forEach {
        add(Connection("Место", it.address ?: "Доска №${it.plaqueId}",
            listOfNotNull(it.relationYears, it.inscription, if (it.provisional) "Место уточняется" else null)
                .joinToString("\n").ifEmpty { "Адрес из карточки" }))
    }
    works.forEach { add(Connection("Постройка", it.title, it.builtYear?.toString() ?: "Из карточки")) }
    fact?.let { add(Connection("Факт", "О человеке", it)) }
    sources.forEach { add(Connection("Источник", it.title ?: "Подробнее", it.url)) }
}
