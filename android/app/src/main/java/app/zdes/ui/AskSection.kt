package app.zdes.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import app.zdes.BuildConfig
import app.zdes.data.Answer
import app.zdes.data.Api
import app.zdes.data.AskRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AskSection(personId: Int, plaqueId: Int) {
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val history = remember { mutableStateListOf<Pair<String, Answer>>() }
    var question by remember { mutableStateOf("") }
    var waiting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    SectionTitle("Спросить о человеке")
    Text(
        "GigaChat отвечает по материалам карточки. Вопросы передаются сервису и не меняют общий текст.",
        style = MaterialTheme.typography.bodyMedium,
    )
    history.forEach { (asked, result) ->
        Spacer(Modifier.height(16.dp))
        Text(asked, style = MaterialTheme.typography.titleMedium)
        Text(result.answer)
        result.quote?.let { Text("«$it»", style = MaterialTheme.typography.bodyMedium) }
        result.source?.let { source ->
            val label = listOfNotNull(source.title, source.license).joinToString(" · ")
            val url = source.url
            if (url != null && url.startsWith("https://")) {
                TextButton(onClick = { uriHandler.openUri(url) }) { Text(label) }
            } else Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
    OutlinedTextField(
        value = question, onValueChange = { question = it.take(500) }, enabled = !waiting,
        label = { Text("Ваш вопрос") }, maxLines = 4,
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
    )
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Button(enabled = !waiting && question.isNotBlank(), onClick = {
            waiting = true
            error = null
            val request = AskRequest(question.trim(), plaqueId, history.takeLast(3).map { it.first })
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) { Api.ask(personId, request) }
                    history.add(request.question to result)
                    question = ""
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    error = "Не удалось получить ответ. Повторите позже."
                } finally {
                    waiting = false
                }
            }
        }) { Text(if (waiting) "Ищем ответ…" else "Спросить") }
        if (history.isNotEmpty()) {
            TextButton(onClick = { history.clear() }, enabled = !waiting) { Text("Очистить") }
        }
    }
}

@Composable
fun ServerDialog(dismiss: () -> Unit) {
    val context = LocalContext.current
    var input by remember { mutableStateOf(Api.currentServer()) }
    var invalid by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Сервер «Здесь»") },
        text = {
            Column {
                Text("Укажите адрес своего стенда. Через HTTP используйте только доверенную локальную сеть. Ключ GigaChat на телефоне не нужен.")
                OutlinedTextField(
                    value = input, onValueChange = { input = it; invalid = false },
                    singleLine = true, isError = invalid, label = { Text("Адрес сервера") },
                )
                if (invalid) Text("Нужен адрес HTTPS или локальный IP с портом.", color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { input = BuildConfig.API_BASE }) { Text("Адрес эмулятора") }
            }
        },
        confirmButton = {
            Button(onClick = {
                if (Api.configure(input)) {
                    context.getSharedPreferences("server", Context.MODE_PRIVATE).edit()
                        .putString("url", Api.currentServer()).apply()
                    dismiss()
                } else invalid = true
            }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Отмена") } },
    )
}
