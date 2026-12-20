package app.zdes.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.zdes.data.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*

private val dateFormat = DateTimeFormatter.ofPattern("dd.MM.yy  HH:mm")
private fun Attempt.stamp() = dateFormat.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())) +
    "  /  " + origin.label.uppercase()

@Composable
private fun ConfirmDelete(title: String, cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, title = { Text(title) },
        text = { Text("Заметки и прикреплённые снимки тоже удалятся. Каталог и личные эталоны сохранятся.") },
        confirmButton = { TextButton(onClick = confirm) { Text("Удалить") } },
        dismissButton = { TextButton(onClick = cancel) { Text("Отмена") } })
}

@Composable
fun HistoryPage(vm: AppViewModel) {
    val rows by vm.journal.entries.collectAsState()
    var misses by rememberSaveable { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val missed = rows.filter { it.missed }
    val shown = if (misses) missed else rows
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) scope.launch {
            message = try {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                        it.write(journalCsv(shown))
                    }
                }
                "Сохранено записей · ${shown.size}"
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                "Не удалось записать файл"
            }
        }
    }
    if (confirm) ConfirmDelete("Очистить всю историю?", { confirm = false }) {
        vm.journal.clear()
        confirm = false
        message = ""
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp)) {
        item {
            Marker("На этом телефоне")
            Spacer(Modifier.height(10.dp))
            Text("История", style = Display)
            Spacer(Modifier.height(12.dp))
            Text("Последние 100 запросов. Фото сохраняются по твоему выбору. Геопозиция телефона в историю не попадает.",
                style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .border(1.dp, Ink, RoundedCornerShape(12.dp))) {
                listOf("Все · ${rows.size}", "Не найдено · ${missed.size}").forEachIndexed { i, text ->
                    val active = misses == (i == 1)
                    Box(Modifier.weight(if (i == 1) 1.55f else 1f).background(if (active) Ink else Color.White)
                        .clickable { misses = i == 1; message = "" }.heightIn(min = 49.dp).padding(6.dp),
                        contentAlignment = Alignment.Center) {
                        Text(text, color = if (active) Color.White else Ink, fontWeight = FontWeight.Bold)
                    }
                }
            }
            if (rows.isNotEmpty()) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(enabled = shown.isNotEmpty(), onClick = { save.launch(if (misses) "Zdes_missed.csv" else "Zdes_history.csv") }) {
                    Text("Выгрузить CSV")
                }
                TextButton(onClick = { confirm = true }) { Text("Очистить всё") }
            }
            if (message.isNotBlank()) Text(message)
        }
        if (shown.isEmpty()) item {
            Spacer(Modifier.height(26.dp))
            Box(Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(20.dp)).background(Cream)) {
                Contours(Modifier.matchParentSize())
                Text(if (misses) "Пропусков пока нет" else "Здесь появятся твои снимки и поисковые запросы",
                    Modifier.align(Alignment.CenterStart).padding(22.dp), style = MaterialTheme.typography.titleLarge)
            }
            Spacer(Modifier.height(14.dp))
            Action("К камере", click = vm::toCamera)
        }
        items(shown, key = { it.id }) { row ->
            HorizontalDivider(color = Ink)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable { vm.revisit(row) }.padding(vertical = 16.dp)) {
                    Marker(row.stamp(), row.missed)
                    Spacer(Modifier.height(6.dp))
                    Text(row.title, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    val detail = if (row.missed) row.reason else row.address
                    if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (row.note.isNotBlank() && row.note != row.title)
                        Text(row.note, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (row.attached) Text("ФОТО ПРИКРЕПЛЕНО", style = Tag)
                }
                IconButton(onClick = { vm.entry(row.id) }) { Icon(Icons.Default.MoreHoriz, "Заметка и удаление") }
            }
        }
    }
}

@Composable
fun EntryPage(vm: AppViewModel, id: String, reason: String? = null) {
    val rows by vm.journal.entries.collectAsState()
    val row = rows.firstOrNull { it.id == id }
    if (row == null) {
        Column(Modifier.padding(20.dp)) {
            Text("Запись удалена", style = Display)
            Action("К камере", click = vm::toCamera)
        }
        return
    }
    var note by rememberSaveable(id) { mutableStateOf(row.note) }
    var confirm by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val photo = vm.preview(id)
    fun saveNote() {
        if (note != row.note) vm.journal.edit(id) { it.copy(note = note) }
    }
    if (confirm) ConfirmDelete("Удалить запрос?", { confirm = false }) {
        vm.journal.remove(id)
        vm.back()
    }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Marker(row.stamp(), row.missed)
        Text(if (row.missed) "Не найдено" else "Запрос", style = Display)
        if (row.query.isNotBlank()) Text(row.query, style = MaterialTheme.typography.titleMedium)
        if (row.name.isNotBlank()) Text(if (row.missed) "Ошибочный результат · ${row.name}" else row.name,
            style = MaterialTheme.typography.titleMedium)
        if (row.missed) Text(reason ?: row.reason)
        if (row.attached || photo != null) {
            Box(Modifier.clip(RoundedCornerShape(20.dp))) {
                ScanPhoto(if (row.attached) vm.journal.file(id) else requireNotNull(photo))
            }
        }
        if (row.missed && photo != null && !row.attached) {
            Secondary("Прикрепить фото к записи", !busy) {
                busy = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { vm.journal.attach(id, photo) }
                        message = ""
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        message = "Не удалось сохранить фото"
                    } finally { busy = false }
                }
            }
        }
        if (reason != null) Text(if (row.attached) "Фото и запрос сохранены на телефоне."
            else "Запрос сохранён в истории без фото.", style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(value = note, onValueChange = { note = it.take(500); message = "" },
            label = { Text("Заметка") }, placeholder = { Text("Кого или какой адрес искали?") },
            modifier = Modifier.fillMaxWidth(), maxLines = 5)
        if (note != row.note) Action("Сохранить заметку") { saveNote(); message = "Заметка сохранена" }
        if (message.isNotBlank()) Text(message)
        if (row.missed) {
            Action("Снять ещё раз") { saveNote(); vm.toCamera() }
            if (vm.packTitle != null) Secondary("Найти вручную") { saveNote(); vm.localSearch(true, row.query) }
        } else {
            Action("Открыть результат") { saveNote(); vm.revisit(row) }
            if (row.name.isNotBlank()) Secondary("Не та доска") { saveNote(); vm.reject(id) }
        }
        if (reason != null) Secondary("История запросов") { saveNote(); vm.history() }
        TextButton(onClick = { confirm = true }, enabled = !busy) { Text("Удалить запрос") }
    }
}
