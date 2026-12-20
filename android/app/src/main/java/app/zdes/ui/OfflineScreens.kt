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
import androidx.compose.ui.Alignment
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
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
fun OfflineList(screen: Screen.LocalList, vm: AppViewModel) {
    val data = screen.data
    val focus = LocalFocusManager.current
    var filter by rememberSaveable { mutableStateOf(screen.query) }
    var logged by rememberSaveable { mutableStateOf("") }
    val words = searchWords(filter).split(' ').filter { it.isNotEmpty() }
    val matches = remember(data, filter) {
        if (words.isEmpty() && screen.manual) emptyList()
        else if (words.isEmpty()) data.hits else data.hits.filter { hit -> words.all { it in hit.index } }
    }
    fun record(pick: LocalPlaque? = null) {
        focus.clearFocus()
        if (words.isEmpty()) return
        val p = pick ?: matches.singleOrNull()?.plaque
        val attempt = Attempt(origin = Origin.TEXT, query = filter.trim(), name = p?.name.orEmpty(),
            address = p?.address.orEmpty(), key = p?.key, reason = if (matches.isEmpty()) "Нет совпадений" else "")
        if (logged.isEmpty()) {
            vm.journal.add(attempt)
            logged = attempt.id
        } else if (pick != null) vm.journal.edit(logged) { attempt.copy(id = logged) }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(20.dp))
        Marker(if (screen.manual) "Поиск по надписи" else data.message)
        Spacer(Modifier.height(10.dp))
        Text(if (screen.manual) "Найти доску" else "Каталог", style = Display)
        Spacer(Modifier.height(14.dp))
        OutlinedTextField(value = filter, onValueChange = { filter = it.take(120); logged = "" },
            label = { Text("Имя, адрес или слова с доски") }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { record() }),
            modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (words.isNotEmpty()) {
                Text("Найдено · ${matches.size}", Modifier.weight(1f), style = Tag)
                TextButton(onClick = { record() }, enabled = logged.isEmpty()) {
                    Text(if (logged.isEmpty()) "В историю" else "В истории")
                }
            } else if (screen.manual) Text("Введите фрагмент надписи.", Modifier.padding(vertical = 16.dp))
            else if (!data.message.startsWith("Весь каталог"))
                TextButton(onClick = { vm.localSearch(true) }) { Text("Весь каталог") }
        }
        if (matches.isEmpty() && words.isNotEmpty()) Text("Попробуйте другую часть имени или адреса.")
        LazyColumn(Modifier.weight(1f)) {
            items(matches, key = { it.plaque.key }) { hit ->
                CardRow(hit.plaque.heading(), listOfNotNull(hit.plaque.streetAddress(),
                    hit.meters?.let { "около $it м" },
                    if (hit.plaque.features.isNotEmpty()) "Есть фотоэталон" else null
                ).joinToString(" · ")) {
                    record(hit.plaque)
                    vm.localDetail(hit.plaque)
                }
            }
        }
    }
}

@Composable
fun OfflineCard(card: Screen.LocalCard, vm: AppViewModel) {
    val p = card.plaque
    val browser = LocalUriHandler.current
    val portal = "https://data.mos.ru/opendata/2801"
    var confirm by remember { mutableStateOf(false) }
    var linkError by remember { mutableStateOf(false) }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(if (p.personal) "Удалить личный эталон?" else "Это доска с последнего снимка?") },
        text = { Text(p.name + "\n" + p.address + if (p.personal) "" else
            "\nСверьте адрес и надпись. В каталоге сохранятся только признаки изображения.") },
        confirmButton = { TextButton(onClick = { confirm = false; vm.changeReference() }) {
            Text(if (p.personal) "Удалить" else "Да, сохранить")
        } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
    )
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        val photo = vm.preview(card.attempt)
        Marker(if (photo != null) "Доска найдена  /  на телефоне" else "Доска  /  из каталога")
        Spacer(Modifier.height(16.dp))
        val parts = p.text.split("\n\n")
        val lead = parts.first().removePrefix("Надпись по данным города\n").takeUnless { it.startsWith("О доске\n") }
        Feature(p.heading(), p.streetAddress(), lead, photo) { vm.graph(card) }
        if (card.attempt != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(enabled = !card.busy, onClick = { vm.reject(card.attempt) }) { Text("Не та доска") }
                TextButton(enabled = !card.busy, onClick = vm::toCamera) { Text("Ещё снимок") }
            }
        }
        if (p.personal || (card.sample != null && p.features.isEmpty())) {
            Spacer(Modifier.height(12.dp))
            Secondary(if (p.personal) "Удалить личный эталон" else "Сохранить эталон", !card.busy) { confirm = true }
        }
        if (card.busy) Text("Обновляем каталог…")
        card.note?.let { Text(it) }
        SectionTitle("В каталоге")
        Text(p.name, style = MaterialTheme.typography.titleMedium)
        Text(p.address)
        parts.forEachIndexed { i, part ->
            val title = part.substringBefore('\n')
            if (title in listOf("Надпись по данным города", "О доске", "О месте") && '\n' in part) {
                SectionTitle(title)
                Text(part.substringAfter('\n'), style = MaterialTheme.typography.bodyLarge)
            } else if (i > 0 || part.length > 140) {
                Spacer(Modifier.height(12.dp))
                Text(part, style = MaterialTheme.typography.bodyLarge)
            }
        }
        SectionTitle("Источник")
        Text(p.source, style = MaterialTheme.typography.bodySmall)
        if (portal in p.source) {
            TextButton(onClick = { linkError = runCatching { browser.openUri(portal) }.isFailure }) {
                Text("Портал открытых данных Москвы ↗")
            }
            if (linkError) Text("Не удалось открыть браузер")
        }
        Spacer(Modifier.height(16.dp))
        Secondary("Найти вручную", !card.busy) { vm.localSearch(true) }
    }
}
