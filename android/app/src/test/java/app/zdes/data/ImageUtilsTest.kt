package app.zdes.data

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
    private fun jpeg(w: Int, h: Int, seed: Long = 2026): ByteArray {
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.BLACK)
        val paint = Paint().apply { color = Color.WHITE }
        val rng = Random(seed)
        repeat(150) {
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
                val item = trial.hits.single().plaque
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
                assertEquals("b", catalog.find(secondFrame, null).match?.key)
                assertEquals("b", catalog.find(secondFrame, fix().apply { accuracy = 300f }).match?.key)
                assertEquals("b", catalog.find(secondFrame, fix().apply { elapsedRealtimeNanos = 0 }).match?.key)
                install(listOf(first, b))
                assertEquals("b", catalog.find(secondFrame, fix()).match?.key)
                install(listOf(a, other.copy(features = a.features)))
                assertNull(catalog.find(frame, fix()).match)
                install(listOf(a, b.copy(lat = a.lat, lon = a.lon)))
                assertEquals("b", catalog.find(secondFrame, fix()).match?.key)
                assertEquals(2, catalog.find(null, fix()).hits.size)
                val dummy = Base64.encodeToString(ByteArray(160), Base64.NO_WRAP)
                val many = (1..65).map { first.copy(key = "item/$it", features = dummy) }
                install(many + b.copy(lat = null, lon = null))
                assertEquals("b", catalog.find(secondFrame, null).match?.key)
                assertEquals("b", catalog.find(secondFrame, fix()).match?.key)
            }
        } finally {
            catalog.remove()
            file.delete()
        }
    }
}
