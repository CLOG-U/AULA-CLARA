package ec.edu.aulaclara.data.remote

import ec.edu.aulaclara.data.InstitutionalProfile
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.time.OffsetDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class MoodleCourse(val id: Long, val name: String)

internal data class MoodleTask(
    val id: Long,
    val courseId: Long,
    val title: String,
    val due: OffsetDateTime?,
    val status: String,
)

internal class MoodleLogin(val profile: InstitutionalProfile, val token: String, val moodleToken: String)

internal data class MoodleAttachment(val id: String, val name: String) {
    val isZip get() = name.endsWith(".zip", ignoreCase = true)
}

internal data class MoodleArchiveEntry(val name: String, val excerpt: String, val id: String?) {
    val fileName get() = name.substringAfterLast('/')
}

internal data class TutorDetails(val quota: TutorStatus, val attachments: List<MoodleAttachment>, val moodleUrl: String?)

internal data class TutorStatus(
    val remaining: Int,
    val taskLimit: Int,
    val used: Boolean,
    val lastAnswer: String,
    val answer: String = "",
) {
    companion object {
        fun from(data: JSONObject) = TutorStatus(
            data.getInt("remaining"), data.optInt("task_limit", 3), data.getBoolean("used"),
            data.getString("last_answer"), data.optString("answer"),
        )
    }
}

internal class ApiError(val status: Int, override val message: String) : IOException(message)

internal class MoodleApi(private val baseUrl: String) {
    suspend fun start(): BrowserLogin {
        val data = request("POST", "/v2/auth/moodle/start")
        return BrowserLogin(data.getString("url"), data.getString("passport"))
    }

    suspend fun finish(passport: String, result: String): MoodleLogin {
        val data = request("POST", "/v2/auth/moodle/finish",
            JSONObject().put("passport", passport).put("result", result))
        val profile = InstitutionalProfile(
            data.getString("account_id"), data.getString("name"), data.getString("login"),
            if (data.isNull("email")) null else data.getString("email"),
        )
        return MoodleLogin(profile, data.getString("token"), data.getString("moodle_token"))
    }

    suspend fun snapshot(login: MoodleLogin): JSONObject = request("GET", "/v2/moodle/snapshot", login = login)

    suspend fun tutorDetails(login: MoodleLogin, task: MoodleTask): TutorDetails {
        val details = request("GET", "/v2/tutor/${task.id}?course_id=${task.courseId}", login = login)
        val attachments = details.optJSONArray("attachments")?.objects().orEmpty().map {
            MoodleAttachment(it.getString("id"), it.getString("name"))
        }
        return TutorDetails(TutorStatus.from(details), attachments,
            details.optString("moodle_url").takeUnless { details.isNull("moodle_url") || it.isBlank() })
    }

    suspend fun tutorAnswer(login: MoodleLogin, task: MoodleTask, mode: String, prompt: String): TutorStatus =
        TutorStatus.from(request("POST", "/v2/tutor/${task.id}",
            JSONObject().put("course_id", task.courseId).put("mode", mode).put("prompt", prompt), login))

    suspend fun logout(login: MoodleLogin) {
        request("POST", "/v1/auth/logout", login = login)
    }

    suspend fun archive(login: MoodleLogin, task: MoodleTask, file: MoodleAttachment): List<MoodleArchiveEntry> =
        request("GET", attachmentPath(task, file) + "/contents", login = login).getJSONArray("entries").objects().map {
            MoodleArchiveEntry(it.getString("name"), it.optString("excerpt"), it.optString("id").ifBlank { null })
        }

    suspend fun download(login: MoodleLogin, task: MoodleTask, file: MoodleAttachment, entryId: String?): ByteArray {
        val path = attachmentPath(task, file)
        val downloadPath = if (entryId == null) path else {
            check(entryId.matches(attachmentIdPattern))
            "$path/contents/$entryId"
        }
        return exchange("GET", downloadPath, null, login, "application/octet-stream") { connection ->
            connection.inputStream.use { it.readBytes() }
        }
    }

    private fun attachmentPath(task: MoodleTask, file: MoodleAttachment): String {
        check(file.id.matches(attachmentIdPattern))
        return "/v2/moodle/courses/${task.courseId}/assignments/${task.id}/attachments/${file.id}"
    }

    private suspend fun request(method: String, path: String, body: JSONObject? = null, login: MoodleLogin? = null): JSONObject =
        exchange(method, path, body, login, "application/json") { connection ->
            if (connection.responseCode == 204) JSONObject()
            else connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        }

    private suspend fun <T> exchange(method: String, path: String, body: JSONObject?, login: MoodleLogin?,
                                     accept: String, read: (HttpURLConnection) -> T): T =
        withContext(Dispatchers.IO) {
            val connection = URI.create(baseUrl.trimEnd('/') + path).toURL().openConnection() as HttpURLConnection
            try {
                connection.requestMethod = method
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 20_000
                connection.readTimeout = 100_000
                connection.setRequestProperty("Accept", accept)
                login?.let {
                    connection.setRequestProperty("Authorization", "Bearer ${it.token}")
                    connection.setRequestProperty("X-Moodle-Token", it.moodleToken)
                }
                if (body != null) {
                    val bytes = body.toString().toByteArray(Charsets.UTF_8)
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.setFixedLengthStreamingMode(bytes.size)
                    connection.outputStream.use { it.write(bytes) }
                }
                val status = connection.responseCode
                if (status !in 200..299) {
                    val message = connection.errorStream?.bufferedReader()?.use { it.readText() }?.let {
                        runCatching { JSONObject(it).optString("detail") }.getOrNull()
                    }
                    throw ApiError(status, message?.takeIf(String::isNotBlank) ?: "El servidor no pudo responder.")
                }
                read(connection)
            } finally {
                connection.disconnect()
            }
        }
}

internal class MoodleCatalog private constructor(private val data: JSONObject) {
    val courses = data.getJSONArray("courses").objects().map { MoodleCourse(it.getLong("id"), it.getString("name")) }
    val tasks = data.getJSONArray("tasks").objects().map {
        MoodleTask(it.getLong("id"), it.getLong("course_id"), it.getString("title"),
            if (it.isNull("due_at")) null else OffsetDateTime.parse(it.getString("due_at")), it.getString("status"))
    }
    val incomplete = data.optBoolean("incomplete")
    val remaining = data.optInt("remaining", 3)
    val importedCourses = data.optJSONArray("imported_courses").ids()
    val importedTasks = data.optJSONArray("imported_tasks").ids()

    fun updatedSelection(courses: Set<Long>, tasks: Set<Long>): String =
        JSONObject(data.toString()).put("imported_courses", JSONArray(courses.toList()))
            .put("imported_tasks", JSONArray(tasks.toList())).toString()

    fun withRemaining(value: Int): String = JSONObject(data.toString()).put("remaining", value).toString()

    companion object {
        fun load(value: String?): MoodleCatalog? = value?.let { MoodleCatalog(JSONObject(it)) }

        fun refresh(data: JSONObject, previous: MoodleCatalog?): String {
            val courses = data.getJSONArray("courses").objects()
            val tasks = data.getJSONArray("tasks").objects()
            val previousTasks = previous?.data?.optJSONArray("tasks")?.objects().orEmpty().associateBy { it.getLong("id") }
            val refreshed = tasks.map { task ->
                val earlier = previousTasks[task.getLong("id")]
                if (earlier != null && task.getString("status") == "unknown") {
                    JSONObject(task.toString()).put("status", earlier.getString("status"))
                } else task
            }
            if (data.optBoolean("incomplete")) {
                val oldCourses = previous?.data?.optJSONArray("courses")?.objects().orEmpty()
                val courseIds = courses.map { it.getLong("id") }.toSet()
                val taskIds = tasks.map { it.getLong("id") }.toSet()
                data.put("courses", JSONArray(courses + oldCourses.filter { it.getLong("id") !in courseIds }))
                data.put("tasks", JSONArray(refreshed + previousTasks.values.filter { it.getLong("id") !in taskIds }))
            } else data.put("tasks", JSONArray(refreshed))
            return data.put("imported_courses", JSONArray(previous?.importedCourses.orEmpty().toList()))
                .put("imported_tasks", JSONArray(previous?.importedTasks.orEmpty().toList())).toString()
        }
    }
}

private fun JSONArray.objects() = List(length()) { getJSONObject(it) }
private fun JSONArray?.ids(): Set<Long> = if (this == null) emptySet() else List(length()) { getLong(it) }.toSet()
private val attachmentIdPattern = Regex("[a-f0-9]{32}")
