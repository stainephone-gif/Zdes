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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import app.zdes.data.*

@Composable
fun OfflineDialog(vm: AppViewModel, close: () -> Unit) {
    var confirm by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importPack(uri)
    }
    if (confirm != null) {
        val remove = confirm == "remove"
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(when {
                remove && vm.hasBundle -> "Вернуть встроенный каталог?"
                remove -> "Убрать каталог?"
                else -> "Заменить каталог?"
            }) },
            text = { Text("Личные эталоны из загруженного файла исчезнут при его удалении или успешной замене.") },
            confirmButton = { TextButton(onClick = {
                confirm = null
                if (remove) vm.removePack() else picker.launch(arrayOf("*/*"))
            }) { Text(if (remove && vm.hasBundle) "Вернуть" else if (remove) "Убрать" else "Выбрать файл") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Отмена") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Каталог на телефоне") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(vm.packTitle ?: "Выберите файл каталога «Здесь» в формате JSON.")
                Spacer(Modifier.height(12.dp))
                Text("Камера сначала ищет рядом, затем по всему каталогу. Галерея сразу ищет по всем фотоэталонам. Без геопозиции поиск работает на телефоне.")
                if (vm.packTitle != null) {
                    TextButton(onClick = { vm.localSearch(true); close() }, enabled = !vm.installing) {
                        Text("Весь каталог")
                    }
                }
                vm.importMessage?.let { Text(it) }
                TextButton(onClick = {
                    if (!vm.imported) picker.launch(arrayOf("*/*")) else confirm = "replace"
                }, enabled = !vm.installing) {
                    Text(when {
                        vm.installing -> "Проверяем…"
                        vm.imported -> "Заменить каталог"
                        vm.hasBundle -> "Открыть другой каталог"
                        else -> "Открыть JSON"
                    })
                }
                if (vm.imported) TextButton(onClick = { confirm = "remove" }, enabled = !vm.installing) {
                    Text(if (vm.hasBundle) "Вернуть встроенный каталог" else "Убрать локальную копию")
                }
                HorizontalDivider()
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text("Разрешить поиск на сервере", Modifier.weight(1f))
                    Switch(checked = !vm.offline, enabled = !vm.installing,
                        onCheckedChange = { vm.setLocalMode(!it) })
                }
                Text("Если включить, при отсутствии совпадения снимок камеры с координатами получат сервер и GigaChat. Фото из галереи можно отправлять только при отсутствии каталога, без координат.",
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Готово") } },
    )
}

@Composable
fun OfflineList(data: LocalResults, onPick: (LocalPlaque) -> Unit, all: () -> Unit, camera: () -> Unit) {
    if (data.fromPhoto) {
        PhotoReview(data, onPick, all, camera)
        return
    }
    var filter by rememberSaveable { mutableStateOf("") }
    val matches = remember(data, filter) {
        val words = searchWords(filter).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) data.hits else data.hits.filter { hit -> words.all { it in hit.index } }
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
        if (filter.isNotBlank() && matches.isNotEmpty()) Text("Найдено · ${matches.size}")
        if (matches.isEmpty()) Text("Совпадений нет")
        LazyColumn {
            items(matches, key = { it.plaque.key }) { hit ->
                CardRow(hit.plaque.name, listOfNotNull(hit.plaque.address,
                    hit.meters?.let { "около $it м" },
                    if (hit.plaque.features.isNotEmpty()) "Есть фотоэталон" else null
                ).joinToString(" · ")) { onPick(hit.plaque) }
            }
        }
    }
}

@Composable
private fun PhotoReview(data: LocalResults, onPick: (LocalPlaque) -> Unit, all: () -> Unit, camera: () -> Unit) {
    var index by rememberSaveable { mutableStateOf(0) }
    val candidate = data.hits.getOrNull(index) ?: data.hits.firstOrNull()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Text(if (candidate == null) "Доска не распознана" else "Это та доска?",
            style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text(data.message)
        Spacer(Modifier.height(18.dp))
        if (candidate != null) {
            Text(candidate.plaque.name, style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            Text(candidate.plaque.address, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(20.dp))
            Button(onClick = { onPick(candidate.plaque) }) { Text("Открыть карточку") }
            if (data.hits.size > 1) TextButton(onClick = { index = (index + 1) % data.hits.size }) {
                Text("Другой вариант")
            }
        } else {
            Button(onClick = camera) { Text("Снять ещё раз") }
        }
        OutlinedButton(onClick = all) { Text("Найти вручную") }
        if (candidate != null) TextButton(onClick = camera) { Text("Снять ещё раз") }
    }
}

@Composable
fun OfflineCard(card: Screen.LocalCard, changeReference: () -> Unit, back: () -> Unit,
                camera: () -> Unit, all: () -> Unit) {
    val p = card.plaque
    val browser = LocalUriHandler.current
    val portal = "https://data.mos.ru/opendata/2801"
    var confirm by remember(p.key) { mutableStateOf(false) }
    var linkError by remember { mutableStateOf(false) }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(if (p.personal) "Удалить личный эталон?" else "Это доска с последнего снимка?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(p.name)
                Text(p.address)
                if (!p.personal) Text("Сверьте надпись и адрес. На телефоне сохранятся только признаки изображения. Они привязаны к текущему каталогу.")
            }
        },
        confirmButton = { TextButton(onClick = { confirm = false; changeReference() }) {
            Text(if (p.personal) "Удалить" else "Да, сохранить")
        } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
    )
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Text("ИЗ КАТАЛОГА НА ТЕЛЕФОНЕ", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(12.dp))
        Text(p.name, style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(16.dp))
        p.text.split("\n\n").forEach { part ->
            val title = part.substringBefore('\n')
            if (title in listOf("Надпись по данным города", "О доске", "О месте") && '\n' in part) {
                SectionTitle(title)
                Text(part.substringAfter('\n'), style = MaterialTheme.typography.bodyLarge)
            } else Text(part, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(8.dp))
        }
        SectionTitle("Место")
        Text(p.address)
        if (p.personal || (card.sample != null && p.features.isEmpty())) {
            OutlinedButton(onClick = { confirm = true }, enabled = !card.busy) {
                Text(if (p.personal) "Удалить личный эталон" else "Сохранить эталон")
            }
        } else if (p.features.isNotEmpty()) Text("Фотоэталон из каталога")
        else Text("Для поиска по фото сделайте снимок и выберите эту доску в списке.")
        if (card.busy) Text("Обновляем каталог…")
        card.note?.let { Text(it) }
        SectionTitle("Источник")
        Text(p.source, style = MaterialTheme.typography.bodySmall)
        if (portal in p.source) {
            TextButton(onClick = {
                linkError = runCatching { browser.openUri(portal) }.isFailure
            }) { Text("Открыть набор № 2801 в браузере") }
            if (linkError) Text("Не удалось открыть браузер")
        }
        Spacer(Modifier.height(16.dp))
        if (card.direct) {
            Button(onClick = camera, enabled = !card.busy) { Text("Ещё снимок") }
            TextButton(onClick = all, enabled = !card.busy) { Text("Найти вручную") }
        } else {
            OutlinedButton(onClick = back, enabled = !card.busy) { Text("Назад") }
            TextButton(onClick = camera, enabled = !card.busy) { Text("Ещё снимок") }
        }
    }
}
