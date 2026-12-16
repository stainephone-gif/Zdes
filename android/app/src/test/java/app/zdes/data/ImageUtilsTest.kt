package app.zdes.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.location.Location
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import kotlinx.coroutines.runBlocking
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
    private fun jpeg(w: Int, h: Int): ByteArray {
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.BLACK)
        val paint = Paint().apply { color = Color.WHITE }
        val rng = Random(2026)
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
            val farAway = Location("test").apply { latitude = 56.0; longitude = 38.0; accuracy = 10f }
            runBlocking {
                val trial = catalog.find(gallery, null)
                val item = trial.hits.single().plaque
                catalog.updateReference(item, requireNotNull(trial.sample))
                assertTrue(catalog.find(camera, farAway).hits.isEmpty())
                assertEquals(item.key, catalog.find(camera, null).match?.key)
            }
        } finally {
            catalog.remove()
            picture.delete()
            file.delete()
        }
    }
}
