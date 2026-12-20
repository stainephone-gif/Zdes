package app.zdes.data

import app.zdes.ui.Screen
import app.zdes.ui.destination
import app.zdes.ui.confirmed
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.location.Location
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageUtilsTest {
    private fun jpeg(w: Int, h: Int, seed: Long = 2026, rectangles: Int = 150): ByteArray {
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.BLACK)
        val paint = Paint().apply { color = Color.WHITE }
        val rng = Random(seed)
        repeat(rectangles) {
            val x = rng.nextInt(w - 40).toFloat()
            val y = rng.nextInt(h - 40).toFloat()
            canvas.drawRect(x, y, x + 5 + rng.nextInt(30), y + 5 + rng.nextInt(30), paint)
        }
        val bytes = ByteArrayOutputStream()
        check(image.compress(Bitmap.CompressFormat.JPEG, 95, bytes))
        image.recycle()
        return bytes.toByteArray()
    }

    @Test fun sampleIsPositiveAndBounded() {
        for (side in 1..40000) {
            val n = ImageUtils.decodeSample(side)
            check(n > 0 && n and (n - 1) == 0 && side <= 3200 * n)
        }
        assertEquals(1, ImageUtils.decodeSample(3200))
        assertEquals(2, ImageUtils.decodeSample(3201))
    }

    @Test fun cameraDownsamplesAndRotates() {
        val frame = ImageUtils.prepare(jpeg(4000, 2000), 90)
        val result = requireNotNull(BitmapFactory.decodeByteArray(frame, 0, frame.size))
        assertEquals(800, result.width)
        assertEquals(1600, result.height)
        result.recycle()
    }

    @Test fun invalidInputFailsBeforeRecognition() {
        assertThrows(IllegalArgumentException::class.java) {
            ImageUtils.prepare(byteArrayOf(1, 2, 3), 0)
        }
    }

    @Test fun galleryAndCameraCanFindReferenceFarFromThePhone() {
        val context = RuntimeEnvironment.getApplication()
        val picture = File(context.cacheDir, "screen.jpg").apply { writeBytes(jpeg(480, 640)) }
        val file = File(context.cacheDir, "catalog.json").apply {
            writeText("""{"version":1,"title":"Тест","items":[{"key":"test/1","name":"Доска",
                "address":"Москва","text":"Тест","source":"Макет","lat":55.75,"lon":37.63}]}""")
        }
        val catalog = OfflineCatalog(context)
        try {
            catalog.install(Uri.fromFile(file))
            val gallery = ImageUtils.fromGallery(context, Uri.fromFile(picture))
            val camera = ImageUtils.prepare(picture.readBytes(), 0)
            val farAway = fix(56.0, 38.0)
            runBlocking {
                val trial = catalog.find(gallery, null)
                assertTrue(trial.fromPhoto && trial.hits.isEmpty())
                val item = catalog.find(null, null).hits.single().plaque
                catalog.updateReference(item, requireNotNull(trial.sample))
                assertNull(catalog.find(null, farAway).hits.firstOrNull())
                assertEquals(item.key, catalog.find(camera, farAway).match?.key)
                assertEquals(item.key, catalog.find(camera, null).match?.key)
            }
        } finally {
            catalog.remove()
            picture.delete()
            file.delete()
        }
    }

    @Test fun builtInFirstLaunchImportResetAndPersonalReference() {
        val context = RuntimeEnvironment.getApplication()
        val entry = LocalPlaque("city/1", "Доска", "Дом 1", "Текст", "Тест", 55.75, 37.63)
        fun pack(item: LocalPlaque) = Json.encodeToString(LocalPack(1, "Город", listOf(item)))
        var opens = 0
        fun start() = OfflineCatalog(context) {
            opens++
            pack(entry).byteInputStream()
        }
        val catalog = start()
        val file = File(context.cacheDir, "override.json")
        val overlay = File(context.filesDir, "bundled-references.json")
        try {
            assertNotNull(catalog.defaultTitle)
            assertFalse(catalog.hasImport)
            assertEquals(0, opens)
            runBlocking {
                val frame = ImageUtils.prepare(jpeg(480, 640), 0)
                val trial = catalog.find(frame, null)
                assertTrue(trial.hits.isEmpty())
                assertNotNull(trial.sample)
                assertEquals(entry, catalog.find(null, fix()).hits.single().plaque)
                assertEquals(1, opens)
                val saved = catalog.updateReference(entry, requireNotNull(trial.sample))
                assertTrue(saved.personal)
                assertFalse(catalog.hasImport)
                assertEquals(saved, start().find(frame, null).match)

                file.writeText(pack(entry.copy(key = "other")))
                catalog.install(Uri.fromFile(file))
                assertTrue(catalog.hasImport)
                assertEquals("other", start().find(null, null).hits.single().plaque.key)
                file.writeText("{}")
                assertThrows(IllegalArgumentException::class.java) { catalog.install(Uri.fromFile(file)) }
                assertEquals("other", catalog.find(null, null).hits.single().plaque.key)
                catalog.remove()
                assertEquals(saved, catalog.find(frame, null).match)
                catalog.updateReference(saved, null)
                assertEquals(entry, start().find(null, null).hits.single().plaque)
                assertFalse(catalog.hasImport)
            }
        } finally {
            catalog.remove()
            overlay.delete()
            file.delete()
        }
    }

    @Test fun rejectUntrustedBundleAndSupportStandaloneBuild() {
        val context = RuntimeEnvironment.getApplication()
        assertNull(OfflineCatalog(context, null).defaultTitle)
        val entry = LocalPlaque("a", "А", "Дом", "Текст", "Тест",
            features = Base64.encodeToString(ByteArray(160), Base64.NO_WRAP), personal = true)
        val fake = OfflineCatalog(context) {
            Json.encodeToString(LocalPack(1, "Тест", listOf(entry))).byteInputStream()
        }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { fake.find(null, null) } }
    }

    private fun fix(lat: Double = 55.75, lon: Double = 37.63) = Location("test").apply {
        latitude = lat
        longitude = lon
        accuracy = 10f
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }

    @Test fun locationMustBeCurrentAndAccurate() {
        assertTrue(DeviceLocation.usable(fix()))
        assertFalse(DeviceLocation.usable(fix().apply { accuracy = 300f }))
        assertFalse(DeviceLocation.usable(fix().apply { removeAccuracy() }))
        assertFalse(DeviceLocation.usable(fix().apply { elapsedRealtimeNanos -= 31_000_000_000L }))
        assertFalse(DeviceLocation.usable(fix().apply { latitude = 99.0 }))
    }

    @Test fun scanHasNoRouteToTheList() {
        val p = LocalPlaque("a", "А", "Дом 1", "А", "Тест")
        val trials = LocalResults(listOf(LocalHit(p, null, 9)), "Похожие", fromPhoto = true)
        assertTrue(trials.destination() is Screen.Miss)
        assertThrows(IllegalArgumentException::class.java) { Screen.LocalList(trials) }
        val pair = listOf(PlaqueBrief(10, PersonBrief(1, "A")), PlaqueBrief(11, PersonBrief(2, "B")))
        assertEquals(10, Recognition("matched", pair).confirmed()?.plaqueId)
        assertNull(Recognition("ambiguous", pair).confirmed())
        assertNull(Recognition("not_found", pair).confirmed())
        assertNull(Recognition("matched").confirmed())
    }

    @Test fun graphDistinguishesAddressesCreditsAndProximity() {
        val a = LocalPlaque("a", "А", "Дом 1", "О доске\nСкульптор — Автор А.", "Тест", 55.75, 37.63)
        val b = a.copy(key = "b", name = "Б")
        val c = a.copy(key = "c", name = "В", address = "Дом 2")
        val d = c.copy(key = "d", name = "Г", text = "", lat = 55.751)
        val e = d.copy(key = "e", lat = 56.0)
        val nodes = plaqueLinks(a, listOf(a, b, c, d, e)).filter { it.target != null }
        assertEquals(listOf("b", "c", "d"), nodes.map { it.target?.key })
        assertEquals(listOf("Один адрес", "Скульптор", "Рядом"), nodes.map { it.kind })
        assertTrue(plaqueLinks(e, listOf(e)).none { it.target != null })
    }

    @Test fun journalPersistsAndRemovesOptInPhotos() {
        val context = RuntimeEnvironment.getApplication()
        val log = Journal(context)
        log.clear()
        val a = Attempt(origin = Origin.GALLERY, reason = "Нет совпадений")
        log.add(a)
        assertFalse(log.file(a.id).exists())
        log.edit(a.id) { it.copy(note = "=1+2") }
        log.attach(a.id, jpeg(200, 200))
        val restored = Journal(context)
        assertTrue(restored.entries.value.single().missed)
        assertTrue(restored.entries.value.single().attached)
        assertTrue(journalCsv(restored.entries.value).contains("'=1+2"))
        assertTrue(restored.file(a.id).exists())
        restored.remove(a.id)
        assertFalse(restored.file(a.id).exists())
        assertTrue(Journal(context).entries.value.isEmpty())
        restored.add(a)
        restored.attach(a.id, jpeg(200, 200))
        repeat(100) { restored.add(Attempt(origin = Origin.CAMERA)) }
        assertEquals(100, restored.entries.value.size)
        assertFalse(restored.file(a.id).exists())
        restored.clear()
    }

    @Test fun localFirstAndAutomaticWidening() {
        val context = RuntimeEnvironment.getApplication()
        val catalog = OfflineCatalog(context)
        val file = File(context.cacheDir, "cases.json")
        fun install(items: List<LocalPlaque>) {
            file.writeText(Json.encodeToString(LocalPack(1, "Тест", items)))
            catalog.install(Uri.fromFile(file))
        }
        val first = LocalPlaque("a", "А", "Дом 1", "А", "Тест", 55.75, 37.63)
        val other = LocalPlaque("b", "Б", "Дом 2", "Б", "Тест", 55.79, 37.68)
        val frame = ImageUtils.prepare(jpeg(480, 640), 0)
        val secondFrame = ImageUtils.prepare(jpeg(480, 640, 53), 0)
        try {
            runBlocking {
                install(listOf(first))
                assertNull(catalog.find(frame, fix()).match)
                val a = first.copy(features = requireNotNull(catalog.find(frame, null).sample))
                val b = other.copy(features = requireNotNull(catalog.find(secondFrame, null).sample))
                install(listOf(a, b))
                val nearby = catalog.find(frame, fix())
                assertEquals("a", nearby.match?.key)
                assertEquals(1, nearby.hits.size)
                val remote = catalog.find(secondFrame, fix())
                assertEquals("b", remote.match?.key)
                assertEquals(other.lat, remote.match?.lat)
                assertEquals(listOf("b"), remote.hits.map { it.plaque.key })
                val card = remote.destination() as Screen.LocalCard
                assertEquals("b", card.plaque.key)
                assertNull(card.sample)
                assertEquals("b", catalog.find(secondFrame, null).match?.key)
                assertEquals("b", catalog.find(secondFrame, fix().apply { accuracy = 300f }).match?.key)
                assertEquals("b", catalog.find(secondFrame, fix().apply { elapsedRealtimeNanos = 0 }).match?.key)
                install(listOf(first, b))
                assertEquals("b", catalog.find(secondFrame, fix()).match?.key)
                install(listOf(a, other.copy(features = a.features), first.copy(key = "no-ref")))
                val ambiguous = catalog.find(frame, fix())
                assertNull(ambiguous.match)
                assertTrue(ambiguous.destination() is Screen.Miss)
                assertTrue(ambiguous.fromPhoto)
                assertTrue(ambiguous.hits.isEmpty())
                assertEquals(3, catalog.find(null, null).hits.size)
                install(listOf(a, b.copy(lat = a.lat, lon = a.lon)))
                assertEquals("b", catalog.find(secondFrame, fix()).match?.key)
                assertEquals(2, catalog.find(null, fix()).hits.size)
                assertEquals("b", catalog.find(secondFrame, fix()).hits.single().plaque.key)
                assertEquals("a", catalog.find(frame, null).hits.single().plaque.key)
                val blank = jpeg(480, 640, rectangles = 0)
                val low = catalog.find(blank, fix())
                assertTrue(low.fromPhoto && low.hits.isEmpty())
                assertTrue(low.destination() is Screen.Miss)
                assertNull(low.sample)
                assertNull(low.match)
                val dummy = Base64.encodeToString(ByteArray(160), Base64.NO_WRAP)
                val many = (1..65).map { first.copy(key = "item/$it", features = dummy) }
                install(many + b.copy(lat = null, lon = null))
                assertEquals("b", catalog.find(secondFrame, null).match?.key)
                assertEquals("b", catalog.find(secondFrame, fix()).match?.key)
                install(many + first)
                val unknown = catalog.find(frame, null)
                assertTrue(unknown.hits.isEmpty())
                assertNotNull(unknown.sample)
                assertEquals(66, catalog.find(null, null).hits.size)
            }
        } finally {
            catalog.remove()
            file.delete()
        }
    }
}
