package ec.edu.aulaclara.data.remote

import java.time.OffsetDateTime
import org.json.JSONArray
import org.json.JSONObject

internal data class MoodleQuiz(
    override val id: Long,
    override val courseId: Long,
    override val title: String,
    override val due: OffsetDateTime?,
    override val status: String,
) : MoodleActivity {
    override val pending get() = status == "pending" || status == "inprogress"

    companion object {
        fun from(data: JSONObject) = MoodleQuiz(data.getLong("id"), data.getLong("course_id"), data.getString("title"),
            if (data.isNull("closes_at")) null else OffsetDateTime.parse(data.getString("closes_at")), data.optString("status", "pending"))
    }
}

internal data class QuizGrade(val value: Double, val maximum: Double?)

internal data class QuizOverview(
    val description: String,
    val moodleUrl: String,
    val state: String,
    val canStart: Boolean,
    val canResume: Boolean,
    val endTime: Long?,
    val notice: String,
    val grade: QuizGrade?,
    val attemptId: Long?,
) {
    companion object {
        fun from(data: JSONObject) = QuizOverview(data.optString("description"), data.getString("moodle_url"),
            data.getString("state"), data.optBoolean("can_start"), data.optBoolean("can_resume"),
            data.optLong("end_time").takeIf { it > 0 }, data.optString("notice"),
            data.optJSONObject("grade")?.let { QuizGrade(it.getDouble("value"), if (it.isNull("maximum")) null else it.getDouble("maximum")) },
            data.optLong("attempt_id").takeIf { it > 0 })
    }
}

internal data class QuizImage(val id: String, val caption: String) {
    companion object {
        fun from(data: JSONObject) = QuizImage(data.getString("id"), data.optString("caption"))
    }
}

internal data class QuizOption(val id: String, val text: String, val images: List<QuizImage>) {
    companion object {
        fun from(data: JSONObject) = QuizOption(data.getString("id"), data.getString("text"), data.quizImages())
    }
}

internal data class QuizSelector(val label: String, val options: List<QuizOption>) {
    companion object {
        fun from(data: JSONObject) = QuizSelector(data.getString("label"), data.quizOptions())
    }
}

internal data class QuizQuestion(
    val slot: Int, val number: String, val text: String, val kind: String,
    val options: List<QuizOption>, val values: List<String>,
    val selectors: List<QuizSelector>, val images: List<QuizImage>, val notice: String,
    val fragments: List<String>,
) {
    val answerable get() = kind in setOf("single", "multiple", "text", "essay", "matching", "numeric_unit", "fill_blanks")
    val canSuggest get() = answerable && images.isEmpty() && options.none { it.images.isNotEmpty() }

    fun isPending(answers: List<String>): Boolean = kind == "external" || kind == "blocked" ||
        (answerable && (answers.isEmpty() || answers.any(String::isBlank)))

    companion object {
        fun from(data: JSONObject) = QuizQuestion(data.getInt("slot"), data.getString("number"), data.getString("text"),
            data.getString("kind"), data.quizOptions(), data.getJSONArray("values").quizStrings(),
            data.optJSONArray("selectors")?.quizObjects().orEmpty().map(QuizSelector::from), data.quizImages(), data.optString("notice"),
            data.optJSONArray("fragments")?.quizStrings().orEmpty())
    }
}

internal data class QuizPage(
    val index: Int, val next: Int?, val previous: Int?, val revision: String, val questions: List<QuizQuestion>,
    val attemptUrl: String, val sequential: Boolean,
) {
    fun toRequest() = JSONObject().put("page", index).put("revision", revision)

    companion object {
        fun from(data: JSONObject) = QuizPage(data.getInt("page"),
            if (data.isNull("next_page")) null else data.getInt("next_page"),
            if (data.isNull("previous_page")) null else data.getInt("previous_page"),
            data.getString("revision"), data.getJSONArray("questions").quizObjects().map(QuizQuestion::from),
            data.optString("attempt_url"), data.optBoolean("sequential"))
    }
}

internal data class QuizAttempt(val id: Long, val page: QuizPage, val endTime: Long?) {
    companion object {
        fun from(data: JSONObject) = QuizAttempt(data.getLong("attempt_id"), QuizPage.from(data.getJSONObject("page")),
            data.optLong("end_time").takeIf { it > 0 })
    }
}
internal data class QuizEditResult(val page: QuizPage?, val overview: QuizOverview?)
internal data class QuizSuggestion(val slot: Int, val values: List<String>, val reason: String) {
    companion object {
        fun from(data: JSONObject) = QuizSuggestion(data.getInt("slot"), data.getJSONArray("values").quizStrings(), data.getString("reason"))
    }
}

internal data class QuizIndexEntry(val slot: Int, val page: Int, val number: String, val available: Boolean, val answered: Boolean) {
    companion object {
        fun from(data: JSONObject) = QuizIndexEntry(data.getInt("slot"), data.getInt("page"), data.getString("number"),
            data.getBoolean("available"), data.getBoolean("answered"))
    }
}

internal data class QuizDraftSnapshot(
    val revision: String,
    val pages: List<QuizPage>,
    val suggestions: List<QuizSuggestion>,
    val interrupted: Boolean,
) {
    companion object {
        fun from(data: JSONObject) = QuizDraftSnapshot(data.getString("revision"),
            data.getJSONArray("pages").quizObjects().map(QuizPage::from),
            data.optJSONArray("suggestions")?.quizObjects().orEmpty().map(QuizSuggestion::from), data.optBoolean("interrupted"))
    }
}

internal fun JSONArray.quizObjects() = List(length()) { getJSONObject(it) }
internal fun JSONArray.quizStrings() = List(length()) { getString(it) }
private fun JSONObject.quizImages() = optJSONArray("images")?.quizObjects().orEmpty().map(QuizImage::from)
private fun JSONObject.quizOptions() = getJSONArray("options").quizObjects().map(QuizOption::from)
