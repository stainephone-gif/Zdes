package app.zdes.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import app.zdes.data.LocalPlaque
import app.zdes.data.LocalResults
import app.zdes.data.OfflineCatalog
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.zdes.data.Api
import app.zdes.data.DeviceLocation
import app.zdes.data.PersonCard
import app.zdes.data.PlaqueBrief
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
    data class LocalList(val data: LocalResults) : Screen
    data class LocalCard(
        val plaque: LocalPlaque, val sample: String?, val busy: Boolean = false, val note: String? = null,
        val direct: Boolean = false,
    ) : Screen
    data class Processing(val stage: String) : Screen
    data class Candidates(val items: List<PlaqueBrief>, val gallery: Boolean) : Screen
    data class Person(val card: PersonCard) : Screen
    data class Nearby(val items: List<PlaqueBrief>, val note: String?) : Screen
    data class Failure(val message: String, val note: String?) : Screen
}

// A recognized plaque replaces the busy screen. No catalog sits underneath it.
internal fun LocalResults.destination(): Screen =
    match?.let { Screen.LocalCard(it, null, direct = true) } ?: Screen.LocalList(this)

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

    fun localDetail(item: LocalPlaque) {
        val list = current as? Screen.LocalList ?: return
        push(Screen.LocalCard(item, list.data.sample))
    }

    fun changeReference() {
        val card = current as? Screen.LocalCard ?: return
        val list = _stack.value.dropLast(1).lastOrNull() as? Screen.LocalList
        if (!card.direct && list == null) return
        if (card.busy || (!card.plaque.personal && card.sample == null)) return
        val sample = if (card.plaque.personal) null else card.sample
        replace(card.copy(busy = true, note = null))
        loading = viewModelScope.launch {
            try {
                val updated = withContext(Dispatchers.IO) { catalog.updateReference(card.plaque, sample) }
                val message = if (updated.personal) "Эталон сохранён на телефоне" else "Личный эталон удалён"
                val detail = card.copy(plaque = updated, sample = null, busy = false, note = message)
                if (card.direct || list == null) {
                    replace(detail)
                } else {
                    val hits = list.data.hits.map {
                        if (it.plaque.key == updated.key) it.copy(plaque = updated, score = 0) else it
                    }
                    // Consume the sample, so it cannot be assigned to two plaques.
                    val data = list.data.copy(hits = hits, sample = null,
                        message = if (list.data.fromPhoto) list.data.message else "Досок в списке · ${hits.size}")
                    _stack.value = _stack.value.dropLast(2) + listOf(Screen.LocalList(data), detail)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                replace(card.copy(note = "Не удалось изменить эталон. Проверьте, нет ли повтора и свободно ли место. Лимит каталога 12 МБ."))
            }
        }
    }

    fun localSearch(ignoreLocation: Boolean) {
        val pending = (current as? Screen.LocalList)?.data?.sample
        if (current !is Screen.LocalList && current !is Screen.LocalCard) push(Screen.Processing("Ищу на телефоне"))
        else replace(Screen.Processing("Ищу на телефоне"))
        loading = viewModelScope.launch {
            try {
                val loc = if (ignoreLocation) null else DeviceLocation.last(getApplication(), refresh = true)
                val results = withContext(Dispatchers.IO) { catalog.find(null, loc) }
                replace(Screen.LocalList(if (pending != null && ignoreLocation)
                    results.copy(sample = pending, message = "Выберите доску с последнего снимка") else results))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                replace(Screen.Failure("Не удалось прочитать каталог", "Проверьте каталог в настройках. Фото не отправлено."))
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
        return true
    }

    fun toCamera() {
        loading?.cancel()
        _stack.value = listOf(Screen.Camera)
    }

    fun recognize(photo: ByteArray, contribute: Boolean, gallery: Boolean) {
        push(Screen.Processing("Ищу доску"))
        loading = viewModelScope.launch {
            val location = if (gallery) null else DeviceLocation.forCapture(getApplication())
            val local = try {
                if (packTitle == null) null else withContext(Dispatchers.Default) {
                    catalog.find(photo, location)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                replace(Screen.Failure("Не удалось прочитать каталог", "Проверьте каталог в настройках. Фото не отправлено."))
                return@launch
            }
            // The server is optional. A missing fix, a local match, or a gallery photo with
            // a catalog never leads to an upload. The device location is never saved as a result.
            if (offline || local?.match != null || (gallery && local != null) ||
                (!gallery && location == null)) {
                if (local == null) {
                    replace(Screen.Failure("Нужен каталог на телефоне",
                        "Откройте «Каталог» и выберите файл JSON. Фото не отправлено."))
                } else {
                    replace(local.destination())
                }
                return@launch
            }
            val add = contribute && !gallery && location != null && location.accuracy <= 30f
            replace(Screen.Processing(if (add) "Читаю доску и ищу источники" else "Читаю доску на сервере"))
            runCatching {
                withContext(Dispatchers.IO) {
                    Api.recognize(photo, location, add)
                }
            }.onSuccess { response ->
                val first = response.candidates.firstOrNull()
                val personId = first?.person?.id
                when {
                    response.status == "matched" && first != null && personId != null -> {
                        replace(Screen.Processing("Собираю материалы"))
                        openPerson(personId, first.plaqueId, replaceCurrent = true, gallery = gallery)
                    }
                    response.status == "ambiguous" -> replace(Screen.Candidates(response.candidates.take(3), gallery))
                    local != null -> replace(Screen.LocalList(local))
                    else -> replace(
                        Screen.Failure(
                            "Нет уверенного совпадения",
                            listOfNotNull(
                                response.ocrText?.takeIf { it.isNotBlank() }?.take(350),
                                if (gallery) "Фото из галереи можно искать в каталоге. " +
                                    "Чтобы добавить место, сфотографируйте доску на месте." else response.coverageNote,
                            ).joinToString("\n\n"),
                        )
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                if (local != null) replace(Screen.LocalList(local.copy(message =
                    "Сервер недоступен. " + local.message)))
                else replace(Screen.Failure(error.message ?: "Сервер недоступен", null))
            }
        }
    }

    fun openPerson(personId: Int, plaqueId: Int? = null, replaceCurrent: Boolean = false, gallery: Boolean = false) {
        if (offline) {
            push(Screen.Failure("Сетевая карточка", "Для этой закладки нужен сервер. Выберите доску в каталоге на телефоне."))
            return
        }
        if (!replaceCurrent) push(Screen.Processing("Открываю"))
        loading = viewModelScope.launch {
            val location = if (gallery) null else DeviceLocation.last(getApplication())
            runCatching {
                withContext(Dispatchers.IO) {
                    Api.person(personId, location?.latitude, location?.longitude, plaqueId)
                }
            }.onSuccess { replace(Screen.Person(it)) }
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
