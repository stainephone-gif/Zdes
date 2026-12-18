package app.zdes.data

import android.content.Context
import android.graphics.BitmapFactory
import android.location.Location
import android.net.Uri
import android.util.AtomicFile
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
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
    val fromPhoto: Boolean = false,
)

// Rank before filtering. Even a runner-up below the display threshold matters for confidence.
internal fun photoCandidates(ranked: List<LocalHit>): List<LocalHit> {
    val first = ranked.firstOrNull() ?: return emptyList()
    val threshold = max(8, (first.score + 1) / 2)
    return ranked.take(3).takeWhile { it.score >= threshold }
}

// Упаковка и чтение не требуют подключения. Отсутствие точки у записи допустимо для галереи.
private fun bundledCatalog(context: Context): (() -> InputStream)? {
    // Only inspect the APK directory here. Parse the large asset on the search dispatcher.
    val assets = context.assets
    if (assets.list("zdes")?.contains("catalog.json") != true) return null
    return { assets.open("zdes/catalog.json") }
}

class OfflineCatalog(
    private val context: Context,
    private val bundled: (() -> InputStream)? = bundledCatalog(context),
) {
    private val file = AtomicFile(File(context.filesDir, "local-plaques.json"))

    private val additions = AtomicFile(File(context.filesDir, "bundled-references.json"))
    private var cached: LocalPack? = null
    val hasBundle get() = bundled != null
    val hasImport get() = file.baseFile.isFile
    val defaultTitle get() = if (hasBundle) "Встроенный каталог" else null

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

    private fun boundedBytes(stream: InputStream): ByteArray =
        stream.use { input ->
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

    @Synchronized fun install(uri: Uri): String {
        val bytes = boundedBytes(requireNotNull(context.contentResolver.openInputStream(uri)))
        val pack = decode(bytes, importing = true)
        write(file, bytes)
        cached = pack
        return pack.title + " · " + pack.items.size
    }

    private fun write(target: AtomicFile, bytes: ByteArray) {
        require(bytes.size <= 12 * 1024 * 1024)
        val out = target.startWrite()
        try {
            out.write(bytes)
            target.finishWrite(out)
        } catch (e: Exception) {
            target.failWrite(out)
            throw e
        }
    }

    private fun fromBundle(): LocalPack {
        val pack = decode(boundedBytes(requireNotNull(bundled).invoke()), importing = true)
        if (!additions.baseFile.isFile) return pack
        val saved = Json.decodeFromString<Map<String, String>>(additions.readFully().decodeToString())
        // A later APK can supply an official reference or remove a plaque altogether.
        return pack.copy(items = pack.items.map { p ->
            val value = saved[p.key]
            if (p.features.isEmpty() && !value.isNullOrEmpty() && value.length <= 12800 &&
                PlaqueVision.valid(Base64.decode(value, Base64.NO_WRAP))) {
                p.copy(features = value, personal = true)
            } else p
        })
    }

    @Synchronized private fun read(): LocalPack {
        cached?.let { return it }
        val pack = if (hasImport) decode(file.readFully()) else fromBundle()
        cached = pack
        return pack
    }

    @Synchronized fun remove() {
        file.delete()
        cached = null
    }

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
        if (hasImport) {
            write(file, Json.encodeToString(changed).encodeToByteArray())
        } else {
            val saved = changed.items.filter { it.personal }.associate { it.key to it.features }
            write(additions, Json.encodeToString(saved).encodeToByteArray())
        }
        cached = changed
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
            return LocalResults(emptyList(), "Мало деталей. Снимите доску ближе или найдите её по надписи.",
                fromPhoto = true)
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
                return LocalResults(local.take(1), "Совпадение по фото в радиусе $radius м", best, fromPhoto = true)
            }
        }

        // Unknown position, gallery, absent references, weak or ambiguous local result.
        // No 64-reference cutoff. Keep only integer scores, with cancellation between comparisons.
        for (p in pack.items) compare(p)
        // Construct search text only for the few records actually shown. The score
        // comparison still covers the full catalog, including ties away from the GPS fix.
        val nearbyByKey = near.associateBy { it.plaque.key }
        val leaders = pack.items.asSequence()
            .filter { (scores[it.key] ?: 0) > 0 }
            .sortedWith(compareByDescending<LocalPlaque> { scores.getValue(it.key) }
                .thenBy { nearbyByKey[it.key]?.meters ?: Int.MAX_VALUE })
            .take(3)
            .map { LocalHit(it, nearbyByKey[it.key]?.meters, scores.getValue(it.key)) }
            .toList()
        val match = winner(leaders)
        if (match != null) {
            val message = if (gps != null && match.key !in nearbyByKey)
                "Доска найдена по фото за пределами радиуса $radius м"
            else "Совпадение по фото в каталоге"
            return LocalResults(leaders.take(1), message, match, fromPhoto = true)
        }
        val hits = photoCandidates(leaders)
        val message = when {
            hits.isNotEmpty() -> "Сверьте имя и адрес с надписью на доске."
            scores.isEmpty() -> "В каталоге пока нет фотоэталонов. Найдите доску по надписи."
            else -> "Снимите доску крупнее или найдите её по имени и адресу."
        }
        return LocalResults(hits, message, sample = Base64.encodeToString(sample, Base64.NO_WRAP),
            fromPhoto = true)
    }
}
