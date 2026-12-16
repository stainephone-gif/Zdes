package app.zdes.data

import app.zdes.BuildConfig
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

@Serializable
data class PersonBrief(
    val id: Int,
    @SerialName("full_name") val fullName: String,
    val years: String? = null,
    val occupation: String? = null,
)

@Serializable
data class PlaqueBrief(
    @SerialName("plaque_id") val plaqueId: Int,
    val person: PersonBrief? = null,
    val inscription: String? = null,
    val address: String? = null,
    val provisional: Boolean = false,
    @SerialName("distance_m") val distanceM: Int? = null,
    @SerialName("relation_type") val relationType: String? = null,
    @SerialName("relation_years") val relationYears: String? = null,
)

@Serializable
data class RelationItem(
    val caption: String,
    @SerialName("to_type") val toType: String,
    @SerialName("to_id") val toId: Int,
    @SerialName("plaque_id") val plaqueId: Int? = null,
)

@Serializable
data class Link(val url: String, val title: String? = null, val provider: String? = null,
                val license: String? = null)

@Serializable
data class Work(val title: String,
                @SerialName("distance_m") val distanceM: Int? = null,
                @SerialName("built_year") val builtYear: Int? = null)

@Serializable
data class PersonCard(
    val id: Int,
    @SerialName("full_name") val fullName: String,
    val years: String? = null,
    val occupation: String? = null,
    val fact: String? = null,
    @SerialName("can_ask") val canAsk: Boolean = false,
    @SerialName("card_status") val cardStatus: String = "unverified",
    @SerialName("short_description") val shortDescription: String? = null,
    val plaques: List<PlaqueBrief> = emptyList(),
    val works: List<Work> = emptyList(),
    @SerialName("content_links") val contentLinks: List<Link> = emptyList(),
    val relations: List<RelationItem> = emptyList(),
    val sources: List<Link> = emptyList(),
)

@Serializable
data class Recognition(
    val status: String,
    val candidates: List<PlaqueBrief> = emptyList(),
    @SerialName("ocr_text") val ocrText: String? = null,
    @SerialName("coverage_note") val coverageNote: String? = null,
)

@Serializable
data class Nearby(
    val items: List<PlaqueBrief>,
    @SerialName("coverage_note") val coverageNote: String? = null,
)

@Serializable
data class AskRequest(
    val question: String,
    @SerialName("plaque_id") val plaqueId: Int,
    @SerialName("previous_questions") val previous: List<String>,
)

@Serializable
data class Citation(val title: String?, val url: String? = null, val license: String? = null)

@Serializable
data class Answer(val answer: String, val quote: String? = null, val source: Citation? = null)

object Api {
    @Volatile private var baseUrl = BuildConfig.API_BASE

    fun currentServer(): String = baseUrl

    // В отладочной сборке можно сменить эмулятор на сервер в домашней сети.
    fun configure(value: String): Boolean {
        if (!BuildConfig.DEBUG) return false
        val url = runCatching { value.trim().toHttpUrl() }.getOrNull() ?: return false
        val host = url.host
        val local = host == "localhost" || host == "127.0.0.1" ||
            (host.split('.').size == 4 && host.split('.').all { (it.toIntOrNull() ?: -1) in 0..255 } &&
                (host.startsWith("192.168.") || host.startsWith("10.") ||
                    (host.startsWith("172.") && host.split('.')[1].toInt() in 16..31)))
        if ((!url.isHttps && !local) || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null || url.encodedPath != "/") return false
        baseUrl = url.toString().trimEnd('/')
        return true
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(130, TimeUnit.SECONDS)
        .build()

    private inline fun <reified T> send(request: Request): T =
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException(
                when (response.code) {
                    404 -> "Эта карточка недоступна"
                    413 -> "Снимок слишком большой"
                    503 -> "Сервис временно недоступен. Проверьте настройки сервера."
                    else -> "Ошибка сервера (${response.code})"
                },
            )
            json.decodeFromString<T>(response.body?.string() ?: throw IOException("Пустой ответ"))
        }

    fun recognize(photo: ByteArray, location: android.location.Location?, contribute: Boolean): Recognition {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("image", "plaque.jpg", photo.toRequestBody("image/jpeg".toMediaType()))
            .addFormDataPart("contribute", contribute.toString())
        if (location != null) {
            form.addFormDataPart("lat", location.latitude.toString())
            form.addFormDataPart("lon", location.longitude.toString())
            if (location.hasAccuracy() && location.accuracy > 0f) {
                form.addFormDataPart("accuracy", location.accuracy.toString())
            }
        }
        return send(Request.Builder().url("$baseUrl/v1/recognize").post(form.build()).build())
    }

    fun person(id: Int, lat: Double?, lon: Double?, plaqueId: Int?): PersonCard {
        val url = "$baseUrl/v1/person/$id".toHttpUrl().newBuilder()
        if (plaqueId != null) url.addQueryParameter("plaque_id", plaqueId.toString())
        if (lat != null && lon != null) {
            url.addQueryParameter("lat", lat.toString())
            url.addQueryParameter("lon", lon.toString())
        }
        return send(Request.Builder().url(url.build()).build())
    }

    fun ask(id: Int, request: AskRequest): Answer {
        val body = json.encodeToString(request).toRequestBody("application/json".toMediaType())
        return send(Request.Builder().url("$baseUrl/v1/person/$id/ask").post(body).build())
    }

    fun nearby(lat: Double, lon: Double): Nearby = send(
        Request.Builder().url("$baseUrl/v1/nearby?lat=$lat&lon=$lon").build(),
    )
}
