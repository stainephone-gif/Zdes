package app.zdes.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.zdes.data.PlaqueBrief

@Composable
fun ProcessingScreen(stage: String) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Marker("Здесь  /  поиск")
        Spacer(Modifier.height(22.dp))
        LinearProgressIndicator(Modifier.fillMaxWidth(), color = Signal, trackColor = Cream)
        Spacer(Modifier.height(20.dp))
        Text("$stage…", style = Display, textAlign = TextAlign.Center)
    }
}

@Composable
fun NearbyScreen(items: List<PlaqueBrief>, note: String?, onPick: (Int, Int) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
    ) {
        Text("Таблички рядом", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(16.dp))
        if (items.isEmpty()) {
            Text(
                note ?: "Здесь мы пока ничего не знаем",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items.forEach { item ->
            CardRow(
                title = item.person?.fullName ?: item.inscription.orEmpty().take(60),
                subtitle = listOfNotNull(
                    item.distanceM?.let { "$it м" },
                    item.person?.occupation,
                ).joinToString(" · ").ifEmpty { null },
                onClick = { item.person?.id?.let { onPick(it, item.plaqueId) } },
            )
        }
        Spacer(Modifier.height(40.dp))
    }
}

/**
 * Экран неудачи с тремя выходами (FR-3.4). Пустой экран здесь недопустим:
 * это самый частый момент, когда пользователь бросает приложение.
 */
@Composable
fun FailureScreen(
    message: String,
    note: String?,
    onRetry: () -> Unit,
    onNearby: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
        note?.let {
            Spacer(Modifier.height(12.dp))
            Text(
                it,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(28.dp))
        Action("Снять ещё раз", click = onRetry)
        Spacer(Modifier.height(10.dp))
        Secondary("Таблички рядом", click = onNearby)
    }
}

@Composable
fun CollectionScreen(items: List<Bookmark>, onPick: (Bookmark) -> Unit, onRemove: (Bookmark) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Text("Мои находки", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(16.dp))
        if (items.isEmpty()) Text("Откройте карточку у доски и нажмите «Сохранить находку».")
        items.forEach { item ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    CardRow(item.name, onClick = { onPick(item) })
                }
                TextButton(onClick = { onRemove(item) }) { Text("Убрать") }
            }
        }
    }
}
