package app.zdes.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import app.zdes.data.*
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException

data class Bookmark(val personId: Int, val plaqueId: Int, val name: String) {
    val key get() = "$personId/$plaqueId"
}

sealed interface Screen {
    data object Collection : Screen
    data object Camera : Screen
    data object History : Screen
    data class Entry(val id: String) : Screen
    data class LocalList(val data: LocalResults, val manual: Boolean = false, val query: String = "") : Screen {
        init { require(!data.fromPhoto) }
    }

    // The photo pipeline cannot return a list, even on a server error.
    sealed interface Outcome : Screen
    sealed interface Subject : Outcome
    data class LocalCard(
        val plaque: LocalPlaque, val sample: String? = null, val busy: Boolean = false,
        val note: String? = null, val attempt: String? = null,
    ) : Subject
    data class Person(val card: PersonCard, val attempt: String? = null) : Subject
    data class Miss(val reason: String, val sample: String? = null, val attempt: String? = null) : Outcome
    data class Graph(val focus: Subject, val links: List<Connection>) : Screen
    data class Processing(val stage: String) : Screen
    data class Nearby(val items: List<PlaqueBrief>, val note: String?) : Screen
    data class Failure(val message: String, val note: String?) : Screen
}

internal fun LocalResults.destination(): Screen.Outcome {
    require(fromPhoto)
    return match?.let { Screen.LocalCard(it) } ?: Screen.Miss(message, sample)
}

internal fun Recognition.confirmed(): PlaqueBrief? =
    candidates.firstOrNull()?.takeIf { status == "matched" && it.person != null }

class AppViewModel(app: Application) : AndroidViewModel(app) {

    // Стек экранов, а не одиночное состояние: переход по связям — это цепочка,
    // и «назад» должно возвращать по ней, а не выбрасывать на камеру (FR-4.5).
    private val _stack = MutableStateFlow<List<Screen>>(listOf(Screen.Camera))
    val stack: StateFlow<List<Screen>> = _stack.asStateFlow()

    val current: Screen get() = _stack.value.last()

    init {
        app.getSharedPreferences("server", Context.MODE_PRIVATE).getString("url", null)?.let {
            Api.configure(it)
        }
    }

    private var loading: Job? = null
    private val prefs = app.getSharedPreferences("finds", Context.MODE_PRIVATE)
    private val _finds = MutableStateFlow(readFinds())
    val finds = _finds.asStateFlow()

    private fun readFinds() = prefs.all.mapNotNull { (key, value) ->
        val parts = key.split('/')
        val person = parts.firstOrNull()?.toIntOrNull() ?: return@mapNotNull null
        val plaque = parts.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
        Bookmark(person, plaque, value.toString())
    }.sortedBy { it.name }

    fun toggle(item: Bookmark) {
        val editor = prefs.edit()
        if (prefs.contains(item.key)) editor.remove(item.key)
        else editor.putString(item.key, item.name)
        editor.apply()
        _finds.value = readFinds()
    }

    private val catalog = OfflineCatalog(app)
    private val settings = app.getSharedPreferences("offline", Context.MODE_PRIVATE)
    val hasBundle = catalog.hasBundle
    var imported by mutableStateOf(catalog.hasImport)
        private set
    var packTitle by mutableStateOf(
        if (imported) settings.getString("pack", null) ?: "Каталог на телефоне" else catalog.defaultTitle
    )
        private set
    var offline by mutableStateOf(settings.getBoolean("offline", true))
        private set
    var locationPrompted = false
    var installing by mutableStateOf(false)
        private set
    var importMessage by mutableStateOf<String?>(null)
        private set

    fun setLocalMode(value: Boolean) {
        offline = value
        settings.edit().putBoolean("offline", offline).apply()
    }

    fun importPack(uri: android.net.Uri) {
        if (installing) return
        installing = true
        importMessage = null
        viewModelScope.launch {
            try {
                packTitle = withContext(Dispatchers.IO) { catalog.install(uri) }
                imported = true
                settings.edit().putString("pack", packTitle).apply()
                setLocalMode(true)
                importMessage = "Каталог загружен. Для поиска по адресу выберите «Весь каталог»."
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                importMessage = "Не удалось загрузить каталог. Проверьте формат и размер до 12 МБ."
            } finally { installing = false }
        }
    }

    fun removePack() {
        if (installing || !imported) return
        catalog.remove()
        imported = false
        packTitle = catalog.defaultTitle
        importMessage = null
        settings.edit().clear().apply()
        setLocalMode(true)
    }

    val journal = Journal(app)
    private var frame: ByteArray? = null
    private var lastId: String? = null
    fun preview(id: String?): ByteArray? = if (id != null && id == lastId) frame else null

    fun history() = push(Screen.History)
    fun entry(id: String) = push(Screen.Entry(id))

    fun reject(id: String) {
        journal.edit(id) { it.copy(reason = "Распознана другая доска") }
        replace(Screen.Miss("Результат отмечен как ошибочный.", attempt = id))
    }

    fun revisit(a: Attempt) {
        when {
            a.missed -> entry(a.id)
            a.key != null -> {
                push(Screen.Processing("Ищу в каталоге"))
                loading = viewModelScope.launch {
                    val result = runCatching { withContext(Dispatchers.IO) {
                        catalog.lookup(a.key)?.takeIf { it.name == a.name && it.address == a.address }
                    } }.getOrElse {
                        if (it is CancellationException) throw it
                        null
                    }
                    if (result == null) replace(Screen.Failure("Доска недоступна",
                        "Проверьте, выбран ли прежний каталог. Запись остаётся в истории."))
                    else graph(Screen.LocalCard(result), replaceTop = true)
                }
            }
            a.person != null -> openPerson(a.person, a.plaque)
            else -> localSearch(true, a.query)
        }
    }

    fun graph(focus: Screen.Subject, replaceTop: Boolean = false) {
        if (focus is Screen.LocalCard && focus.busy) return
        if (!replaceTop && current == focus && (_stack.value.dropLast(1).lastOrNull() as? Screen.Graph)?.focus == focus) {
            back()
            return
        }
        val stage = Screen.Processing("Собираю связи")
        if (replaceTop) replace(stage) else push(stage)
        loading = viewModelScope.launch {
            try {
                val links = withContext(Dispatchers.Default) {
                    when (focus) {
                        is Screen.LocalCard -> catalog.connections(focus.plaque)
                        is Screen.Person -> focus.card.connections()
                    }
                }
                replace(Screen.Graph(focus, links))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                replace(Screen.Failure("Не удалось открыть связи", "Проверьте каталог."))
            }
        }
    }

    fun detail(focus: Screen.Subject) {
        if (_stack.value.dropLast(1).lastOrNull() == focus) back() else push(focus)
    }

    fun localDetail(item: LocalPlaque) {
        val list = current as? Screen.LocalList ?: return
        graph(Screen.LocalCard(item, list.data.sample))
    }

    fun changeReference() {
        val card = current as? Screen.LocalCard ?: return
        if (card.busy || (!card.plaque.personal && card.sample == null)) return
        val sample = if (card.plaque.personal) null else card.sample
        replace(card.copy(busy = true, note = null))
        loading = viewModelScope.launch {
            try {
                val updated = withContext(Dispatchers.IO) { catalog.updateReference(card.plaque, sample) }
                val message = if (updated.personal) "Эталон сохранён на телефоне" else "Личный эталон удалён"
                fun revise(c: Screen.LocalCard) =
                    if (c.plaque.key == updated.key) c.copy(plaque = updated, sample = null)
                    else c.copy(sample = null)
                _stack.value = _stack.value.dropLast(1).map { s ->
                    when (s) {
                        is Screen.LocalList -> s.copy(data = s.data.copy(sample = null, hits = s.data.hits.map {
                            if (it.plaque.key == updated.key) it.copy(plaque = updated, score = 0) else it
                        }))
                        is Screen.Miss -> s.copy(sample = null)
                        is Screen.LocalCard -> revise(s)
                        is Screen.Graph -> s.copy(
                            focus = (s.focus as? Screen.LocalCard)?.let(::revise) ?: s.focus,
                            links = s.links.map { if (it.target?.key == updated.key) it.copy(target = updated) else it })
                        else -> s
                    }
                } + revise(card).copy(note = message)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                replace(card.copy(note = "Не удалось изменить эталон. Проверьте, нет ли повтора и свободно ли место."))
            }
        }
    }

    fun localSearch(ignoreLocation: Boolean, query: String = "") {
        val previous = current
        val pending = (previous as? Screen.Miss)?.sample ?: (previous as? Screen.LocalList)?.data?.sample
        val manual = previous is Screen.Miss || previous is Screen.Entry || previous is Screen.LocalCard
        if (previous is Screen.LocalList) replace(Screen.Processing("Ищу на телефоне"))
        else push(Screen.Processing("Ищу на телефоне"))
        loading = viewModelScope.launch {
            try {
                val loc = if (ignoreLocation) null else DeviceLocation.last(getApplication(), refresh = true)
                val results = withContext(Dispatchers.IO) { catalog.find(null, loc) }
                replace(Screen.LocalList(results.copy(sample = pending), manual, query))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                replace(Screen.Failure("Не удалось прочитать каталог", "Проверьте каталог в настройках."))
            }
        }
    }

    fun collection() = push(Screen.Collection)

    private fun push(screen: Screen) {
        _stack.value = _stack.value + screen
    }

    private fun replace(screen: Screen) {
        _stack.value = _stack.value.dropLast(1) + screen
    }

    fun back(): Boolean {
        if ((current as? Screen.LocalCard)?.busy == true) return true
        if (_stack.value.size <= 1) return false
        loading?.cancel()
        _stack.value = _stack.value.dropLast(1)
        if (current == Screen.Camera) frame = null
        return true
    }

    fun toCamera() {
        loading?.cancel()
        frame = null
        _stack.value = listOf(Screen.Camera)
    }

    fun readError(gallery: Boolean, message: String) {
        if (current != Screen.Camera) return
        push(Screen.Processing("Проверяю снимок"))
        finishScan(Screen.Miss(message), null, gallery)
    }

    private fun finishScan(outcome: Screen.Outcome, photo: ByteArray?, gallery: Boolean) {
        val row = Attempt(origin = if (gallery) Origin.GALLERY else Origin.CAMERA)
        frame = photo
        lastId = row.id
        when (outcome) {
            is Screen.LocalCard -> {
                val p = outcome.plaque
                journal.add(row.copy(key = p.key, name = p.name, address = p.address))
                replace(outcome.copy(attempt = row.id))
            }
            is Screen.Person -> {
                val p = outcome.card.plaques.firstOrNull()
                journal.add(row.copy(person = outcome.card.id, plaque = p?.plaqueId,
                    name = outcome.card.fullName, address = p?.address.orEmpty()))
                replace(outcome.copy(attempt = row.id))
            }
            is Screen.Miss -> {
                journal.add(row.copy(reason = outcome.reason))
                replace(outcome.copy(attempt = row.id))
            }
        }
    }

    fun recognize(photo: ByteArray, contribute: Boolean, gallery: Boolean) {
        if (current != Screen.Camera) return
        push(Screen.Processing("Ищу доску"))
        loading = viewModelScope.launch {
            val outcome = try {
                scan(photo, contribute, gallery)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Screen.Miss("Не удалось обработать снимок. Проверьте каталог и попробуйте ещё раз.")
            }
            finishScan(outcome, photo, gallery)
        }
    }

    private suspend fun scan(photo: ByteArray, contribute: Boolean, gallery: Boolean): Screen.Outcome {
        val location = if (gallery) null else DeviceLocation.forCapture(getApplication())
        val local = if (packTitle == null) null else withContext(Dispatchers.Default) {
            catalog.find(photo, location)
        }
        if (offline || local?.match != null || (gallery && local != null) || (!gallery && location == null)) {
            return local?.destination() ?: Screen.Miss("Нужен каталог на телефоне. Фото не отправлено.")
        }
        val add = contribute && !gallery && location != null && location.accuracy <= 30f
        replace(Screen.Processing(if (add) "Ищу источники" else "Читаю надпись"))
        return try {
            val response = withContext(Dispatchers.IO) { Api.recognize(photo, location, add) }
            val first = response.confirmed()
            val personId = first?.person?.id
            if (personId != null && first != null) {
                replace(Screen.Processing("Собираю материалы"))
                Screen.Person(withContext(Dispatchers.IO) {
                    Api.person(personId, location?.latitude, location?.longitude, first.plaqueId)
                })
            } else {
                Screen.Miss(if (response.status == "ambiguous") "Несколько похожих досок. Снимите надпись крупнее."
                    else local?.message ?: "Совпадения нет. Попробуйте другой ракурс.", local?.sample)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Screen.Miss("Сервер недоступен. " + (local?.message ?: "Повторите позже."), local?.sample)
        }
    }

    fun openPerson(personId: Int, plaqueId: Int? = null) {
        if (offline) {
            push(Screen.Failure("Сетевая карточка", "Для этой закладки нужен сервер. Выберите доску в каталоге на телефоне."))
            return
        }
        push(Screen.Processing("Открываю"))
        loading = viewModelScope.launch {
            val location = DeviceLocation.last(getApplication())
            runCatching {
                withContext(Dispatchers.IO) {
                    Api.person(personId, location?.latitude, location?.longitude, plaqueId)
                }
            }.onSuccess { graph(Screen.Person(it), replaceTop = true) }
                .onFailure {
                    if (it is CancellationException) throw it
                    replace(Screen.Failure(it.message ?: "Не удалось открыть", null))
                }
        }
    }

    fun openNearby() {
        if (offline) return localSearch(false)
        push(Screen.Processing("Смотрю, что рядом"))
        loading = viewModelScope.launch {
            val location = DeviceLocation.last(getApplication(), refresh = true)
            if (location == null) {
                replace(Screen.Failure("Нужен доступ к местоположению", null))
                return@launch
            }
            runCatching {
                withContext(Dispatchers.IO) {
                    Api.nearby(location.latitude, location.longitude)
                }
            }.onSuccess { replace(Screen.Nearby(it.items, it.coverageNote)) }
                .onFailure {
                    if (it is CancellationException) throw it
                    replace(Screen.Failure(it.message ?: "Сервер недоступен", null))
                }
        }
    }
}
