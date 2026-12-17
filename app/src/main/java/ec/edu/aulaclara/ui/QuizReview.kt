package ec.edu.aulaclara.ui

import ec.edu.aulaclara.data.remote.QuizDraftSnapshot
import ec.edu.aulaclara.data.remote.QuizIndexEntry
import ec.edu.aulaclara.data.remote.QuizPage
import ec.edu.aulaclara.data.remote.QuizQuestion

internal data class QuizReview(
    val snapshot: QuizDraftSnapshot,
    val origin: QuizPage,
    val answers: Map<Int, List<String>>,
    val reasons: Map<Int, String>,
) {
    private val questions = snapshot.pages.flatMap { it.questions }.associateBy { it.slot }

    fun values(question: QuizQuestion) = answers[question.slot] ?: question.values

    val index get() = snapshot.pages.flatMap { page ->
        page.questions.filter { it.kind != "description" }.map { question ->
            QuizIndexEntry(question.slot, page.index, question.number, true, !question.isPending(values(question)))
        }
    }

    fun edit(slot: Int, values: List<String>): QuizReview {
        val original = questions[slot]?.values ?: return this
        return copy(answers = if (original == values) answers - slot else answers + (slot to values), reasons = reasons - slot)
    }

    fun refreshed(snapshot: QuizDraftSnapshot): QuizReview {
        val kept = snapshot.pages.flatMap { it.questions }.filter { questions[it.slot] == it }.map { it.slot }.toSet()
        return copy(snapshot = snapshot, answers = answers.filterKeys { it in kept }, reasons = reasons.filterKeys { it in kept })
    }
}
