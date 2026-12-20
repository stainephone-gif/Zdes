package app.zdes

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import app.zdes.ui.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val vm: AppViewModel = viewModel()
            val stack by vm.stack.collectAsState()
            val current = stack.last()
            val camera = current is Screen.Camera
            SideEffect {
                val bars = WindowCompat.getInsetsController(window, window.decorView)
                bars.isAppearanceLightStatusBars = !camera
                bars.isAppearanceLightNavigationBars = !camera
            }
            BackHandler(enabled = stack.size > 1) { vm.back() }
            if (camera) ZdesTheme {
                CameraScreen(vm, vm::recognize, vm::openNearby, vm::collection)
            } else FieldTheme {
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).systemBarsPadding()) {
                    val locked = (current as? Screen.LocalCard)?.busy == true
                    val showHistory = current !is Screen.History && current !is Screen.Entry &&
                        current !is Screen.Processing && current !is Screen.Miss && !locked
                    Masthead({ vm.back() }, { if (!locked) vm.toCamera() }, if (showHistory) vm::history else null)
                    val saved = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                    var depth by remember { mutableIntStateOf(stack.size) }
                    LaunchedEffect(stack.size) {
                        for (i in (stack.size + 1)..depth) saved.removeState(i)
                        depth = stack.size
                    }
                    saved.SaveableStateProvider(stack.size) {
                        key(current::class) { Page(current, vm) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Page(screen: Screen, vm: AppViewModel) {
    val finds by vm.finds.collectAsState()
    when (screen) {
        is Screen.Camera -> Unit
        is Screen.LocalList -> OfflineList(screen, vm)
        is Screen.LocalCard -> OfflineCard(screen, vm)
        is Screen.History -> HistoryPage(vm)
        is Screen.Entry -> EntryPage(vm, screen.id)
        is Screen.Miss -> EntryPage(vm, requireNotNull(screen.attempt), screen.reason)
        is Screen.Graph -> GraphPage(screen, vm)
        is Screen.Collection -> CollectionScreen(finds, { vm.openPerson(it.personId, it.plaqueId) }, vm::toggle)
        is Screen.Processing -> ProcessingScreen(screen.stage)
        is Screen.Person -> PersonScreen(screen, vm, finds, vm::toggle)
        is Screen.Nearby -> NearbyScreen(screen.items, screen.note) { person, plaque -> vm.openPerson(person, plaque) }
        is Screen.Failure -> FailureScreen(screen.message, screen.note, vm::toCamera, vm::openNearby)
    }
}
