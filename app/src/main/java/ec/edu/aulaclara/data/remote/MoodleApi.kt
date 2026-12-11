package ec.edu.aulaclara.data.remote

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.time.OffsetDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class MoodleTask(
    val id: Long,
    val title: String,
    val course: String,
    val due: OffsetDateTime?,
)

internal data class MoodlePreview(
    val tasks: List<MoodleTask>,
    val incomplete: Boolean,
    val hasMore: Boolean,
)

internal class ApiError(val status: Int, override val message: String) : IOException(message)

internal class MoodleApi(private val baseUrl: String) {
    suspend fun authenticate(email: String, password: String, register: Boolean): String {
        val path = if (register) "register" else "login"
        val body = JSONObject().put("email", email).put("password", password)
        return post("/v1/auth/$path", body).getString("token")
    }

    suspend fun logout(token: String) {
        post("/v1/auth/logout", null, token)
    }

    suspend fun preview(token: String, username: String, password: String): MoodlePreview {
        val data = post(
            "/v1/moodle/tasks",
            JSONObject().put("username", username).put("password", password),
            token,
        )
        val items = data.getJSONArray("tasks")
        val tasks = (0 until minOf(items.length(), 3)).map { index ->
            val item = items.getJSONObject(index)
            MoodleTask(
                item.getLong("assignment_id"),
                item.getString("title"),
                item.getString("course"),
                if (item.isNull("due_at")) null else OffsetDateTime.parse(item.getString("due_at")),
            )
        }
        return MoodlePreview(tasks, data.getBoolean("incomplete"), data.getBoolean("has_more"))
    }

    private suspend fun post(path: String, body: JSONObject?, token: String? = null): JSONObject =
        withContext(Dispatchers.IO) {
            val connection = URI.create(baseUrl.trimEnd('/') + path).toURL().openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 20_000
                connection.readTimeout = 180_000
                connection.setRequestProperty("Accept", "application/json")
                token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
                if (body != null) {
                    val bytes = body.toString().toByteArray(Charsets.UTF_8)
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.setFixedLengthStreamingMode(bytes.size)
                    connection.outputStream.use { it.write(bytes) }
                }
                val status = connection.responseCode
                if (status == 204) return@withContext JSONObject()
                if (status !in 200..299) {
                    val message = connection.errorStream?.bufferedReader()?.use { it.readText() }?.let {
                        runCatching { JSONObject(it).optString("detail") }.getOrNull()
                    }
                    throw ApiError(status, message?.takeIf(String::isNotBlank) ?: "El servidor no pudo responder.")
                }
                connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            } finally {
                connection.disconnect()
            }
        }
}
