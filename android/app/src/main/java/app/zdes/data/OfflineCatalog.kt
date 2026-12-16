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

    suspend fun find(photo: ByteArray?, location: Location?): LocalResults {
        val pack = read()
        val gps = location?.takeIf { it.hasAccuracy() && it.accuracy in 0f..100f }
        val radius = if (photo == null) 500 else max(75, 50+(gps?.accuracy?.roundToInt() ?: 0))
        val geo = pack.items.mapNotNull { p ->
            if (gps == null) LocalHit(p, null)
            else if (p.lat == null || p.lon == null) null
            else {
                val meters = FloatArray(1)
                Location.distanceBetween(gps.latitude, gps.longitude, p.lat, p.lon, meters)
                if (meters[0] <= radius) LocalHit(p, meters[0].roundToInt()) else null
            }
        }.sortedBy { it.meters }
        val note = if (gps == null) "Без привязки к месту" else "В радиусе $radius м"
        val sample = photo?.let { describe(it) }?.takeIf { PlaqueVision.valid(it) }
        val pending = sample?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
        if (geo.isEmpty()) return LocalResults(emptyList(),
            "$note в этом каталоге досок нет. Проверьте адрес в полном списке.", sample = pending)
        val count = geo.count { it.plaque.features.isNotEmpty() }
        if (sample == null || count !in 1..64) {
            val action = when {
                photo == null -> "Выберите доску"
                sample == null -> "Мало деталей на снимке. Попробуйте снять ближе"
                count == 0 -> "Нет эталонных снимков. Выберите по надписи"
                else -> "Слишком много эталонов. Уточните имя или адрес"
            }
            return LocalResults(geo, "$note · ${geo.size}. $action", sample = pending)
        }
        val ranked = geo.map { hit ->
            currentCoroutineContext().ensureActive()
            if (hit.plaque.features.isEmpty()) hit else hit.copy(
                score = PlaqueVision.score(sample, Base64.decode(hit.plaque.features, Base64.NO_WRAP)))
        }.sortedByDescending { it.score }
        val first = ranked.first()
        val confident = PlaqueVision.confident(first.score, ranked.getOrNull(1)?.score ?: 0)
        return LocalResults(ranked, "$note · ${geo.size}. " +
            if (confident) "Найдено сходство с эталоном" else "Проверьте по имени и адресу",
            if (confident) first.plaque else null, if (confident) null else pending)
    }
}
