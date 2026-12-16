package app.zdes.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.zdes.data.*

@Composable
fun OfflineDialog(vm: AppViewModel, close: () -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importPack(uri)
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Каталог на телефоне") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(vm.packTitle ?: "Выберите файл каталога «Здесь» в формате JSON.")
                Spacer(Modifier.height(12.dp))
                Text("В режиме офлайн снимки и координаты остаются на телефоне. Для узнавания по фото нужны эталоны. Список и поиск по имени работают и без них.")
                if (vm.packTitle != null) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("Только офлайн", Modifier.weight(1f))
                        Switch(checked = vm.offline, enabled = !vm.installing,
                            onCheckedChange = vm::setLocalMode)
                    }
                    if (!vm.offline) Text("В сетевом режиме фото передаётся серверу и в GigaChat.")
                    TextButton(onClick = { vm.localSearch(null, true); close() }, enabled = !vm.installing) {
                        Text("Весь каталог")
                    }
                }
                vm.importMessage?.let { Text(it) }
                TextButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !vm.installing) {
                    Text(if (vm.installing) "Проверяем…" else if (vm.packTitle != null)
                        "Заменить каталог" else "Открыть JSON")
                }
                if (vm.packTitle != null) TextButton(onClick = vm::removePack, enabled = !vm.installing) {
                    Text("Убрать локальную копию")
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Готово") } },
    )
}

@Composable
fun OfflineList(data: LocalResults, onPick: (LocalPlaque) -> Unit, all: () -> Unit, camera: () -> Unit) {
    var filter by remember { mutableStateOf("") }
    val matches = remember(data, filter) {
        data.hits.filter {
            val p = it.plaque
            filter.isBlank() || (p.name+" "+p.address+" "+p.text).contains(filter.trim(), ignoreCase=true)
        }
    }
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text("Доски · офлайн", style = MaterialTheme.typography.headlineMedium)
        Text(data.message)
        OutlinedTextField(value = filter, onValueChange = { filter=it.take(120) },
            label = { Text("Имя, адрес или слова с доски") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row {
            TextButton(onClick = all) { Text("Весь каталог") }
            TextButton(onClick = camera) { Text("К камере") }
        }
        if (matches.isEmpty()) Text("Совпадений нет")
        LazyColumn {
            items(matches, key = { it.plaque.key }) { hit ->
                CardRow(hit.plaque.name, listOfNotNull(hit.plaque.address,
                    hit.meters?.let { "около $it м" }).joinToString(" · ")) { onPick(hit.plaque) }
            }
        }
    }
}

@Composable
fun OfflineCard(p: LocalPlaque, back: () -> Unit, camera: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Text("ИЗ КАТАЛОГА НА ТЕЛЕФОНЕ", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(12.dp))
        Text(p.name, style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(16.dp))
        Text(p.text, style = MaterialTheme.typography.bodyLarge)
        SectionTitle("Место")
        Text(p.address)
        SectionTitle("Источник")
        Text(p.source, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = back) { Text("К списку досок") }
        TextButton(onClick = camera) { Text("Ещё снимок") }
    }
}
