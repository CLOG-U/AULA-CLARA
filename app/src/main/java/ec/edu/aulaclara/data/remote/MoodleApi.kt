package ec.edu.aulaclara.data.remote

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import ec.edu.aulaclara.data.InstitutionalProfile
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.time.OffsetDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class MoodleCourse(val id: Long, val name: String)

internal sealed interface MoodleActivity {
    val id: Long
    val courseId: Long
    val title: String
    val due: OffsetDateTime?
    val status: String
    val pending: Boolean
}

internal data class MoodleTask(
    override val id: Long,
    override val courseId: Long,
    override val title: String,
    override val due: OffsetDateTime?,
    override val status: String,
) : MoodleActivity {
    override val pending get() = status == "pending" || status == "draft" || status == "untracked"
}

internal data class ImportedMoodleCourse(val course: MoodleCourse, val tasks: List<MoodleTask>, val quizzes: List<MoodleQuiz> = emptyList()) {
    val activities: List<MoodleActivity> get() = tasks + quizzes
}

internal class MoodleLogin(val profile: InstitutionalProfile, val token: String, val moodleToken: String)

internal data class MoodleAttachment(val id: String, val name: String) {
    val isZip get() = name.endsWith(".zip", ignoreCase = true)
}

internal data class MoodleArchiveEntry(val name: String, val excerpt: String, val id: String?) {
    val fileName get() = name.substringAfterLast('/')
}

internal data class MoodleReference(val id: String, val name: String, val excerpt: String) {
    companion object {
        fun from(data: JSONObject) = MoodleReference(data.getString("id"), data.getString("name"), data.getString("excerpt"))
    }
}

internal data class TutorDocument(
    val id: String,
    val fileName: String,
    val body: String,
    val status: String,
    val notice: String,
    val mimeType: String,
) {
    val isPdf get() = mimeType == "application/pdf"

    companion object {
        fun from(data: JSONObject) = TutorDocument(data.getString("id"), data.getString("filename"),
            data.getString("body"), data.getString("status"), data.optString("notice"),
            data.optString("mime_type", "application/pdf"))
    }
}

internal data class MoodleDeclaration(val text: String, val digest: String)

internal data class TutorChatFile(val id: String, val name: String)

internal data class TutorTurn(val id: Long, val prompt: String, val answer: String, val file: TutorChatFile?) {
    companion object {
        fun from(data: JSONObject) = TutorTurn(data.getLong("id"), data.getString("prompt"), data.getString("answer"),
            data.optJSONObject("file")?.let { TutorChatFile(it.getString("id"), it.getString("filename")) })
    }
}

internal data class TutorHistory(val turns: List<TutorTurn> = emptyList(), val before: Long? = null) {
    companion object {
        fun from(data: JSONObject) = TutorHistory(data.optJSONArray("turns")?.objects().orEmpty().map(TutorTurn::from),
            if (data.isNull("before")) null else data.getLong("before"))
    }
}

internal data class TutorDetails(
    val quota: TutorStatus,
    val attachments: List<MoodleAttachment>,
    val moodleUrl: String?,
    val references: List<MoodleReference>,
    val description: String,
    val history: TutorHistory,
)

internal data class TutorStatus(
    val remaining: Int,
    val taskLimit: Int,
    val used: Boolean,
    val lastAnswer: String,
    val answer: String = "",
    val document: TutorDocument? = null,
    val turns: List<TutorTurn> = emptyList(),
) {
    companion object {
        fun from(data: JSONObject) = TutorStatus(
            data.getInt("remaining"), data.optInt("task_limit", 3), data.getBoolean("used"),
            data.getString("last_answer"), data.optString("answer"), data.optJSONObject("document")?.let(TutorDocument::from),
            data.optJSONArray("turns")?.objects().orEmpty().map(TutorTurn::from),
        )
    }
}

internal class ApiError(val status: Int, override val message: String) : IOException(message)

private data class RequestBody(val bytes: ByteArray, val type: String, val referenceName: String? = null)
private const val quizRendering = "expanded=true&inline_blanks=true"

internal class MoodleApi(private val baseUrl: String) {
    suspend fun start(): BrowserLogin {
        val data = request("POST", "/v2/auth/moodle/start")
        return BrowserLogin(data.getString("url"), data.getString("passport"), data.getString("callback_digest"))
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

    private fun quizPath(quiz: MoodleQuiz) = "/v2/moodle/courses/${quiz.courseId}/quizzes/${quiz.id}"

    suspend fun quizOverview(login: MoodleLogin, quiz: MoodleQuiz): QuizOverview =
        QuizOverview.from(request("GET", quizPath(quiz), login = login))

    suspend fun startQuiz(login: MoodleLogin, quiz: MoodleQuiz): QuizAttempt =
        QuizAttempt.from(request("POST", quizPath(quiz) + "/start?$quizRendering", JSONObject(), login))

    suspend fun resumeQuiz(login: MoodleLogin, quiz: MoodleQuiz, attemptId: Long): QuizAttempt =
        QuizAttempt.from(request("GET", quizPath(quiz) + "/attempts/$attemptId/resume?$quizRendering", login = login))

    suspend fun quizImage(login: MoodleLogin, quiz: MoodleQuiz, attempt: QuizAttempt, image: QuizImage): ByteArray {
        check(image.id.matches(attachmentIdPattern))
        val path = quizPath(quiz) + "/attempts/${attempt.id}/pages/${attempt.page.index}/images/${image.id}?inline_blanks=true"
        return exchange("GET", path, null, login, "image/*") { connection ->
            connection.inputStream.use { it.readBytes() }
        }
    }

    suspend fun editQuiz(login: MoodleLogin, quiz: MoodleQuiz, attempt: QuizAttempt, action: String,
                         answers: Map<Int, List<String>>, targetPage: Int? = null): QuizEditResult {
        val body = attempt.page.toRequest().put("action", action).put("answers", quizAnswers(answers))
        if (targetPage != null) body.put("target_page", targetPage)
        val data = request("POST", quizPath(quiz) + "/attempts/${attempt.id}/responses?$quizRendering", body, login)
        return QuizEditResult(data.optJSONObject("page")?.let(QuizPage::from), data.optJSONObject("overview")?.let(QuizOverview::from))
    }

    suspend fun quizSuggestions(login: MoodleLogin, quiz: MoodleQuiz, attempt: QuizAttempt): List<QuizSuggestion> {
        val data = request("POST", quizPath(quiz) + "/attempts/${attempt.id}/suggestions?$quizRendering", attempt.page.toRequest(), login)
        return data.getJSONArray("suggestions").quizObjects().map(QuizSuggestion::from)
    }

    suspend fun quizIndex(login: MoodleLogin, quiz: MoodleQuiz, attemptId: Long): List<QuizIndexEntry> =
        request("GET", quizPath(quiz) + "/attempts/$attemptId/index", login = login)
            .getJSONArray("questions").quizObjects().map(QuizIndexEntry::from)

    suspend fun quizDraft(login: MoodleLogin, quiz: MoodleQuiz, attemptId: Long, generate: Boolean): QuizDraftSnapshot =
        QuizDraftSnapshot.from(request(if (generate) "POST" else "GET", quizPath(quiz) + "/attempts/$attemptId/draft", login = login))

    suspend fun submitQuizDraft(login: MoodleLogin, quiz: MoodleQuiz, attemptId: Long, revision: String,
                                answers: Map<Int, List<String>>): QuizOverview {
        val body = JSONObject().put("revision", revision).put("answers", quizAnswers(answers))
        return QuizOverview.from(request("POST", quizPath(quiz) + "/attempts/$attemptId/submit-draft", body, login).getJSONObject("overview"))
    }

    private fun quizAnswers(answers: Map<Int, List<String>>) = JSONObject().apply {
        answers.forEach { (slot, value) -> put(slot.toString(), JSONArray(value)) }
    }

    suspend fun tutorDetails(login: MoodleLogin, task: MoodleTask): TutorDetails {
        val details = request("GET", "/v2/tutor/${task.id}?course_id=${task.courseId}&flexible=true", login = login)
        val attachments = details.optJSONArray("attachments")?.objects().orEmpty().map {
            MoodleAttachment(it.getString("id"), it.getString("name"))
        }
        return TutorDetails(TutorStatus.from(details), attachments,
            details.optString("moodle_url").takeUnless { details.isNull("moodle_url") || it.isBlank() },
            details.optJSONArray("references")?.objects().orEmpty().map(MoodleReference::from), details.optString("description"),
            details.optJSONObject("history")?.let(TutorHistory::from) ?: TutorHistory())
    }

    suspend fun tutorHistory(login: MoodleLogin, task: MoodleTask, before: Long): TutorHistory =
        TutorHistory.from(request("GET", "/v2/tutor/${task.id}/history?course_id=${task.courseId}&before=$before", login = login))

    suspend fun tutorDocument(login: MoodleLogin, task: MoodleTask, id: String): TutorDocument {
        check(id.matches(attachmentIdPattern))
        return TutorDocument.from(request("GET", assignmentPath(task) + "/documents/$id", login = login))
    }

    suspend fun tutorAnswer(
        login: MoodleLogin, task: MoodleTask, mode: String, prompt: String,
        profile: AcademicPreferences?,
    ): TutorStatus = TutorStatus.from(request("POST", "/v2/tutor/${task.id}",
        JSONObject().put("course_id", task.courseId).put("mode", mode).put("prompt", prompt)
            .put("output_format", "solicitado").put("academic_profile", profile?.toJson()), login))

    suspend fun logout(login: MoodleLogin) {
        request("POST", "/v1/auth/logout", login = login)
    }

    suspend fun uploadReference(login: MoodleLogin, task: MoodleTask, uri: Uri, resolver: ContentResolver): MoodleReference {
        val body = withContext(Dispatchers.IO) { readReference(uri, resolver) }
        return exchange("POST", assignmentPath(task) + "/references", body, login, "application/json") { connection ->
            MoodleReference.from(connection.inputStream.bufferedReader().use { JSONObject(it.readText()) })
        }
    }

    suspend fun removeReference(login: MoodleLogin, task: MoodleTask, reference: MoodleReference) {
        check(reference.id.matches(attachmentIdPattern))
        request("DELETE", assignmentPath(task) + "/references/${reference.id}", login = login)
    }

    suspend fun documentFile(login: MoodleLogin, task: MoodleTask, document: TutorDocument): ByteArray =
        exchange("GET", documentPath(task, document) + if (document.isPdf) "/pdf" else "/file",
            null, login, document.mimeType) { connection ->
            connection.inputStream.use { it.readBytes() }
        }

    suspend fun deliveryDeclaration(login: MoodleLogin, task: MoodleTask, document: TutorDocument): MoodleDeclaration? =
        request("GET", documentPath(task, document) + "/requirements", login = login).optJSONObject("declaration")?.let {
            MoodleDeclaration(it.getString("text"), it.getString("digest"))
        }

    suspend fun submitDocument(login: MoodleLogin, task: MoodleTask, document: TutorDocument, declaration: MoodleDeclaration?): TutorDocument =
        TutorDocument.from(request("POST", documentPath(task, document) + "/submit",
            JSONObject().put("statement_digest", declaration?.digest ?: JSONObject.NULL), login))

    private fun readReference(uri: Uri, resolver: ContentResolver): RequestBody {
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: throw ApiError(422, "No se pudo leer el nombre del documento seleccionado.")
        val limitMiB = if (name.endsWith(".zip", ignoreCase = true)) 12 else 3
        val limit = limitMiB * 1024 * 1024
        val input = resolver.openInputStream(uri) ?: throw ApiError(422, "No se pudo abrir el documento seleccionado.")
        val bytes = input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var count = stream.read(buffer)
            while (count != -1) {
                if (output.size() + count > limit) throw ApiError(413, "$name supera $limitMiB MB.")
                output.write(buffer, 0, count)
                count = stream.read(buffer)
            }
            output.toByteArray()
        }
        return RequestBody(bytes, "application/octet-stream", Uri.encode(name))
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
        return assignmentPath(task) + "/attachments/${file.id}"
    }

    private fun assignmentPath(task: MoodleTask) = "/v2/moodle/courses/${task.courseId}/assignments/${task.id}"

    private fun documentPath(task: MoodleTask, document: TutorDocument): String {
        check(document.id.matches(attachmentIdPattern))
        return assignmentPath(task) + "/documents/${document.id}"
    }

    private suspend fun request(method: String, path: String, body: JSONObject? = null, login: MoodleLogin? = null): JSONObject =
        exchange(method, path, body?.let { RequestBody(it.toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8") },
            login, "application/json") { connection ->
            if (connection.responseCode == 204) JSONObject()
            else connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        }

    private suspend fun <T> exchange(method: String, path: String, body: RequestBody?, login: MoodleLogin?,
                                     accept: String, read: (HttpURLConnection) -> T): T =
        withContext(Dispatchers.IO) {
            val connection = URI.create(baseUrl.trimEnd('/') + path).toURL().openConnection() as HttpURLConnection
            try {
                connection.requestMethod = method
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 20_000
                val usesAi = method == "POST" && (path.startsWith("/v2/tutor/") || path.substringBefore('?').let {
                    it.endsWith("/suggestions") || it.endsWith("/draft")
                })
                connection.readTimeout = if (usesAi) 185_000 else 100_000
                connection.setRequestProperty("Accept", accept)
                login?.let {
                    connection.setRequestProperty("Authorization", "Bearer ${it.token}")
                    connection.setRequestProperty("X-Moodle-Token", it.moodleToken)
                }
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", body.type)
                    body.referenceName?.let { connection.setRequestProperty("X-Reference-Name", it) }
                    connection.setFixedLengthStreamingMode(body.bytes.size)
                    connection.outputStream.use { it.write(body.bytes) }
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
    val incompleteQuizzes = data.optBoolean("incomplete_quizzes")
    val remaining = data.optInt("remaining", 3)
    val importedCourses = data.optJSONArray("imported_courses").ids()
    val selectedCourses by lazy {
        val tasksByCourse = tasks.groupBy { it.courseId }
        val quizzesByCourse = data.optJSONArray("quizzes")?.quizObjects().orEmpty().map(MoodleQuiz::from).groupBy { it.courseId }
        courses.filter { it.id in importedCourses }.map {
            ImportedMoodleCourse(it, tasksByCourse[it.id].orEmpty(), quizzesByCourse[it.id].orEmpty())
        }
    }

    fun updatedSelection(courses: Set<Long>): String =
        JSONObject(data.toString()).put("imported_courses", JSONArray(courses.toList()))
            .put("imported_tasks", JSONArray(tasks.filter { it.courseId in courses }.map { it.id })).toString()

    fun withRemaining(value: Int): String = JSONObject(data.toString()).put("remaining", value).toString()

    fun withSubmitted(activity: MoodleActivity): String {
        val updated = JSONObject(data.toString())
        val collection = if (activity is MoodleQuiz) "quizzes" else "tasks"
        updated.optJSONArray(collection)?.objects()?.find {
            it.getLong("id") == activity.id && it.getLong("course_id") == activity.courseId
        }?.put("status", "submitted")
        return updated.toString()
    }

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
            val cachedQuizzes = previous?.data?.optJSONArray("quizzes")?.quizObjects().orEmpty().associateBy { it.getLong("id") }
            val quizzes = data.optJSONArray("quizzes")?.quizObjects().orEmpty()
            val updatedQuizzes = quizzes.map { quiz ->
                val status = cachedQuizzes[quiz.getLong("id")]?.optString("status")
                if (!status.isNullOrBlank() && quiz.optString("status", "unknown") == "unknown") {
                    JSONObject(quiz.toString()).put("status", status)
                } else quiz
            }
            val retainedQuizzes = if (data.optBoolean("incomplete_quizzes")) {
                val ids = quizzes.map { it.getLong("id") }.toSet()
                cachedQuizzes.values.filter { it.getLong("id") !in ids }
            } else emptyList()
            data.put("quizzes", JSONArray(updatedQuizzes + retainedQuizzes))
            return MoodleCatalog(data).updatedSelection(previous?.importedCourses.orEmpty())
        }
    }
}

private fun JSONArray.objects() = List(length()) { getJSONObject(it) }
private fun JSONArray?.ids(): Set<Long> = if (this == null) emptySet() else List(length()) { getLong(it) }.toSet()
private val attachmentIdPattern = Regex("[a-f0-9]{32}")
