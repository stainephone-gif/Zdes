package app.zdes.data

import android.content.Context
import android.graphics.BitmapFactory
import android.location.Location
import android.net.Uri
import android.util.AtomicFile
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlin.math.*

@Serializable
data class LocalPlaque(
    val key: String, val name: String, val address: String, val text: String, val source: String,
    val lat: Double? = null, val lon: Double? = null, val features: String = "",
    // Only the installed copy may mark an example as saved on this phone.
    val personal: Boolean = false,
)
@Serializable
data class LocalPack(val version: Int, val title: String, val items: List<LocalPlaque>)

private val separators = Regex("[^а-яa-z0-9/]+")
fun searchWords(value: String) = value.lowercase().replace('ё', 'е').replace(separators, " ").trim()

data class LocalHit(val plaque: LocalPlaque, val meters: Int?, val score: Int = 0) {
    // Build on the search dispatcher once, outside the Compose text input loop.
    val index = searchWords(plaque.name + " " + plaque.address + " " + plaque.text)
}
data class LocalResults(
    val hits: List<LocalHit>, val message: String, val match: LocalPlaque? = null,
    val sample: String? = null,
)

// Упаковка и чтение не требуют подключения. Отсутствие точки у записи допустимо для галереи.
class OfflineCatalog(private val context: Context) {
    private val file = AtomicFile(File(context.filesDir, "local-plaques.json"))

    private fun decode(bytes: ByteArray, importing: Boolean = false): LocalPack {
        val pack = Json.decodeFromString<LocalPack>(bytes.decodeToString(throwOnInvalidSequence = true))
        require(pack.version == 1 && pack.title.length in 1..120 && pack.items.size in 1..3000)
        val keys = mutableSetOf<String>()
        for (p in pack.items) {
            require(p.key.length in 1..150 && keys.add(p.key) && p.name.isNotBlank() && p.name.length <= 450)
            require(p.address.length <= 500 && p.source.length in 1..1000 && p.text.length <= 6000)
            require(!p.personal || (!importing && p.features.isNotEmpty()))
            require((p.lat == null && p.lon == null) ||
                (p.lat != null && p.lon != null && p.lat in -90.0..90.0 && p.lon in -180.0..180.0))
            require(p.features.isEmpty() || (p.features.length <= 12800 &&
                PlaqueVision.valid(Base64.decode(p.features, Base64.NO_WRAP))))
        }
        return pack
    }

    @Synchronized fun install(uri: Uri): String {
        val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            val output = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                require(output.size() + n <= 12 * 1024 * 1024)
                output.write(buf, 0, n)
            }
            output.toByteArray()
        }
        val pack = decode(bytes, importing = true)
        write(bytes)
        return pack.title + " · " + pack.items.size
    }

    private fun write(bytes: ByteArray) {
        require(bytes.size <= 12 * 1024 * 1024)
        val out = file.startWrite()
        try {
            out.write(bytes)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    @Synchronized private fun read(): LocalPack = decode(file.readFully())
    @Synchronized fun remove() = file.delete()

    @Synchronized fun updateReference(item: LocalPlaque, sample: String?): LocalPlaque {
        val pack = read()
        require(pack.items.any { it == item })
        val updated = if (sample == null) {
            require(item.personal)
            item.copy(features = "", personal = false)
        } else {
            require(item.features.isEmpty() && sample.length <= 12800 &&
                PlaqueVision.valid(Base64.decode(sample, Base64.NO_WRAP)))
            require(pack.items.none { it.features == sample })
            item.copy(features = sample, personal = true)
        }
        val changed = pack.copy(items = pack.items.map { if (it.key == item.key) updated else it })
        write(Json.encodeToString(changed).encodeToByteArray())
        return updated
    }

    private fun describe(bytes: ByteArray): ByteArray {
        val bmp = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        return try {
            val w = bmp.width
            val h = bmp.height
            val row = IntArray(w)
            val pixels = ByteArray(w*h)
            for (y in 0 until h) {
                bmp.getPixels(row, 0, w, 0, y, w, 1)
                for (x in row.indices) {
                    val c = row[x]
                    pixels[y*w+x] = ((299*((c shr 16) and 255) + 587*((c shr 8) and 255) +
                        114*(c and 255) + 500)/1000).toByte()
                }
            }
            PlaqueVision.describe(pixels, w, h)
        } finally { bmp.recycle() }
    }

    private fun nearby(pack: LocalPack, gps: Location, radius: Int): List<LocalHit> {
        val distance = FloatArray(1)
        return pack.items.mapNotNull { p ->
            if (p.lat == null || p.lon == null) return@mapNotNull null
            Location.distanceBetween(gps.latitude, gps.longitude, p.lat, p.lon, distance)
            if (distance[0] <= radius) LocalHit(p, distance[0].roundToInt()) else null
        }.sortedBy { it.meters }
    }

    suspend fun find(photo: ByteArray?, location: Location?): LocalResults {
        val pack = read()
        val gps = location?.takeIf(DeviceLocation::usable)
        val radius = if (photo == null) 500 else max(75, 50 + (gps?.accuracy?.roundToInt() ?: 0))
        val near = if (gps == null) emptyList() else nearby(pack, gps, radius)
        fun all() = pack.items.map { LocalHit(it, null) }
        if (photo == null) {
            // Browsing nearby is deliberately limited to the area. Only a photo widens automatically.
            if (gps == null) return LocalResults(all(), "Весь каталог · ${pack.items.size} досок")
            return LocalResults(near, if (near.isEmpty()) "В радиусе $radius м досок нет"
                else "В радиусе $radius м · ${near.size} досок")
        }

        // Extract once. GPS orders comparisons but contributes no votes to a visual match.
        val sample = describe(photo)
        if (!PlaqueVision.valid(sample)) {
            return LocalResults(near.ifEmpty { all() }, "Мало деталей. Снимите ближе или найдите по надписи.")
        }
        val scores = mutableMapOf<String, Int>()
        suspend fun compare(plaque: LocalPlaque) {
            if (plaque.features.isEmpty() || plaque.key in scores) return
            currentCoroutineContext().ensureActive()
            scores[plaque.key] = PlaqueVision.score(sample, Base64.decode(plaque.features, Base64.NO_WRAP))
        }
        fun ranked(hits: List<LocalHit>) = hits.map { hit ->
            val score = scores[hit.plaque.key] ?: 0
            if (score == 0) hit else hit.copy(score = score)
        }.sortedByDescending { it.score }
        fun winner(hits: List<LocalHit>): LocalPlaque? {
            val best = hits.firstOrNull() ?: return null
            return best.plaque.takeIf { PlaqueVision.confident(best.score, hits.getOrNull(1)?.score ?: 0) }
        }

        if (near.isNotEmpty()) {
            for (hit in near) compare(hit.plaque)
            val local = ranked(near)
            val best = winner(local)
            // Use the fast path only for a strong, unique reference. Repeated photos cannot
            // disambiguate two different plaques, even if one is close to the phone.
            if (best != null && local.first().score >= 16 &&
                pack.items.none { it.key != best.key && it.features == best.features }) {
                return LocalResults(local, "Совпадение по фото в радиусе $radius м", best)
            }
        }

        // Unknown position, gallery, absent references, weak or ambiguous local result.
        // No 64-reference cutoff. Keep only integer scores, with cancellation between comparisons.
        for (p in pack.items) compare(p)
        val nearKeys = near.mapTo(hashSetOf()) { it.plaque.key }
        val candidates = if (near.isEmpty()) all() else near + pack.items
            .filterNot { it.key in nearKeys }.map { LocalHit(it, null) }
        val full = ranked(candidates)
        val match = winner(full)
        if (match != null) {
            val message = if (gps != null && match.key !in nearKeys)
                "Доска найдена по фото за пределами радиуса $radius м"
            else "Совпадение по фото в каталоге"
            return LocalResults(full, message, match)
        }
        val message = when {
            scores.isEmpty() -> "В каталоге пока нет фотоэталонов. Выберите по надписи."
            full.first().score >= 8 -> "Есть похожие доски. Сверьте имя и адрес."
            near.isNotEmpty() -> "Точного совпадения нет. Сначала показаны доски рядом."
            else -> "Проверены все фотоэталоны. Попробуйте найти по надписи."
        }
        val hits = if (near.isNotEmpty() && full.first().score < 8) candidates else full
        return LocalResults(hits, message, sample = Base64.encodeToString(sample, Base64.NO_WRAP))
    }
}
