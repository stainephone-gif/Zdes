package app.zdes.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Looper
import org.robolectric.Shadows.shadowOf
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.zdes.Page
import app.zdes.ui.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w390dp-h844dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowTest {
    @get:Rule val ui = createComposeRule()

    private fun awaitScreen(condition: () -> Boolean) {
        // IO/Default resume the ViewModel on Android's paused main looper.
        // Advancing only the Compose frame clock leaves those callbacks pending.
        ui.waitUntil(15000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        ui.waitForIdle()
    }

    @Test fun oneFrameOneCardThenGraphAndRejectedAttempt() {
        val app = RuntimeEnvironment.getApplication()
        val img = Bitmap.createBitmap(480, 640, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(img)
        canvas.drawColor(Color.BLACK)
        val paint = Paint().apply { color = Color.WHITE }
        val random = Random(2026)
        repeat(180) {
            val x = random.nextInt(450).toFloat()
            val y = random.nextInt(610).toFloat()
            canvas.drawRect(x, y, x + random.nextInt(20) + 4, y + random.nextInt(20) + 4, paint)
        }
        val jpeg = ByteArrayOutputStream().let {
            img.compress(Bitmap.CompressFormat.JPEG, 90, it)
            it.toByteArray()
        }
        img.recycle()
        val a = LocalPlaque("a", "Первая доска", "Бульвар, дом 8", "История дома", "Тест")
        val b = a.copy(key = "b", name = "Вторая доска")
        val catalog = OfflineCatalog(app)
        val file = File(app.cacheDir, "test.json")
        file.writeText(Json.encodeToString(LocalPack(1, "Город", listOf(a, b))))
        catalog.install(Uri.fromFile(file))
        val sample = runBlocking { catalog.find(jpeg, null).sample }
        catalog.updateReference(a, requireNotNull(sample))
        val vm = AppViewModel(app)
        vm.journal.clear()
        ui.setContent {
            val screen = vm.stack.collectAsState().value.last()
            FieldTheme { Page(screen, vm) }
        }
        ui.runOnIdle { vm.recognize(jpeg, false, false) }
        awaitScreen { vm.current !is Screen.Processing }
        assertTrue(vm.current is Screen.LocalCard)
        assertEquals(2, vm.stack.value.size)
        ui.onNodeWithText("Вторая доска").assertDoesNotExist()
        ui.onNodeWithText("Граф связей").performScrollTo().performClick()
        awaitScreen { vm.current is Screen.Graph }
        ui.onNodeWithText("Перейти к этой доске").performScrollTo().performClick()
        awaitScreen { vm.current is Screen.Graph && vm.stack.value.size == 4 }
        assertEquals(b, ((vm.current as Screen.Graph).focus as Screen.LocalCard).plaque)
        ui.runOnIdle { vm.back(); vm.back() }
        ui.onNodeWithText("Не та доска").performScrollTo().performClick()
        ui.onNodeWithText("Не найдено").assertExists()
        assertTrue(vm.journal.entries.value.single().missed)
        ui.runOnIdle { vm.back() }
        assertEquals(Screen.Camera, vm.current)
        ui.runOnIdle { vm.recognize(byteArrayOf(0), false, true) }
        awaitScreen { vm.current is Screen.Miss }
        assertEquals(2, vm.journal.entries.value.size)
        ui.onNodeWithText("Вторая доска").assertDoesNotExist()
        ui.onNodeWithText("История запросов").performScrollTo().performClick()
        ui.onNodeWithText("Не найдено · 2").performClick()
        assertEquals(Origin.GALLERY, vm.journal.entries.value.first().origin)
        catalog.remove()
        file.delete()
    }
}
