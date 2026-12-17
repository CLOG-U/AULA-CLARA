package ec.edu.aulaclara.ui

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import androidx.core.util.writeBytes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ec.edu.aulaclara.data.AgendaRepository
import ec.edu.aulaclara.data.remote.AcademicPreferences
import ec.edu.aulaclara.data.remote.ApiError
import ec.edu.aulaclara.data.remote.MoodleActivity
import ec.edu.aulaclara.data.remote.MoodleApi
import ec.edu.aulaclara.data.remote.MoodleArchiveEntry
import ec.edu.aulaclara.data.remote.MoodleAttachment
import ec.edu.aulaclara.data.remote.MoodleCatalog
import ec.edu.aulaclara.data.remote.MoodleDeclaration
import ec.edu.aulaclara.data.remote.MoodleLogin
import ec.edu.aulaclara.data.remote.MoodleQuiz
import ec.edu.aulaclara.data.remote.MoodleReference
import ec.edu.aulaclara.data.remote.MoodleSessionStore
import ec.edu.aulaclara.data.remote.MoodleTask
import ec.edu.aulaclara.data.remote.QuizAttempt
import ec.edu.aulaclara.data.remote.QuizImage
import ec.edu.aulaclara.data.remote.QuizIndexEntry
import ec.edu.aulaclara.data.remote.QuizOverview
import ec.edu.aulaclara.data.remote.QuizPage
import ec.edu.aulaclara.data.remote.TutorDocument
import ec.edu.aulaclara.data.remote.TutorHistory
import ec.edu.aulaclara.data.remote.TutorStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal data class ArchivePreview(val file: MoodleAttachment, val entries: List<MoodleArchiveEntry>)
internal data class DeliveryReview(val document: TutorDocument, val declaration: MoodleDeclaration?)

internal data class QuizUi(
    val quiz: MoodleQuiz,
    val overview: QuizOverview? = null,
    val attempt: QuizAttempt? = null,
    val answers: Map<Int, List<String>> = emptyMap(),
    val explanations: Map<Int, String> = emptyMap(),
    val review: QuizReview? = null,
    val index: List<QuizIndexEntry>? = null,
) {
    val changedAnswers = attempt?.page?.questions.orEmpty().mapNotNull { question ->
        answers[question.slot]?.takeIf { question.answerable && it != question.values }?.let { question.slot to it }
    }.toMap()
    val changed = changedAnswers.isNotEmpty()
    val hasUnsaved = changed || review?.answers?.isNotEmpty() == true

    fun withAttempt(value: QuizAttempt) = copy(attempt = value,
        answers = value.page.questions.filter { it.answerable }
            .associate { it.slot to it.values }, explanations = emptyMap(), review = null, index = null)

    fun withReview(value: QuizReview, page: QuizPage) = copy(attempt = attempt?.copy(page = page),
        answers = page.questions.filter { it.answerable }.associate { it.slot to value.values(it) },
        explanations = value.reasons, review = value, index = null)
}

private val pdfId = Regex("[0-9a-f]{32}")
private val pdfHeader = "%PDF-".encodeToByteArray()

internal data class TutorUi(
    val task: MoodleTask,
    val quota: TutorStatus? = null,
    val answer: String = "",
    val attachments: List<MoodleAttachment> = emptyList(),
    val moodleUrl: String? = null,
    val description: String = "",
    val preview: ArchivePreview? = null,
    val references: List<MoodleReference> = emptyList(),
    val document: TutorDocument? = null,
    val pdfPreview: File? = null,
    val deliveryReview: DeliveryReview? = null,
    val history: TutorHistory = TutorHistory(),
)

internal data class MoodleUiState(
    val signingIn: Boolean = false,
    val busy: Boolean = false,
    val needsLogin: Boolean = false,
    val tutor: TutorUi? = null,
    val quiz: QuizUi? = null,
    val error: String? = null,
    val notice: String? = null,
)

internal class MoodleViewModel(
    private val api: MoodleApi,
    private val store: MoodleSessionStore,
    private val repository: AgendaRepository,
    private val cacheDir: File,
) : ViewModel() {
    private val mutableState = MutableStateFlow(MoodleUiState())
    val state = mutableState.asStateFlow()
    val agenda get() = repository.agenda
    private var lastSyncOwner: String? = null
    private var lastSyncAt = 0L

    fun start(launchBrowser: (Uri) -> Unit) {
        if (state.value.signingIn) return
        mutableState.update { it.copy(signingIn = true, error = null) }
        viewModelScope.launch {
            try {
                val start = api.start()
                store.pendingLogin = start.challenge
                launchBrowser(start.url)
            } catch (error: Exception) {
                store.pendingLogin = null
                showError(error)
            } finally {
                mutableState.update { it.copy(signingIn = false) }
            }
        }
    }

    fun browserUnavailable() = showError(ActivityNotFoundException())

    fun finish(uri: String) {
        if (state.value.signingIn) return
        val challenge = store.pendingLogin ?: return
        val result = challenge.resultFor(uri) ?: return
        store.pendingLogin = null
        mutableState.update { it.copy(signingIn = true, error = null) }
        viewModelScope.launch {
            try {
                val session = api.finish(challenge.passport, result)
                withContext(Dispatchers.IO) { store.save(session) }
                repository.signInInstitutional(session.profile)
                mutableState.value = MoodleUiState(signingIn = true)
                syncIfStale()
            } catch (error: Exception) {
                showError(error)
            } finally {
                mutableState.update { it.copy(signingIn = false) }
            }
        }
    }

    fun signOut() {
        mutableState.value = MoodleUiState()
        val account = agenda.value.session?.institutionalId
        viewModelScope.launch {
            val current = withContext(Dispatchers.IO) { store.get(account) }
            store.clear()
            repository.signOut()
            if (current != null) {
                try {
                    api.logout(current)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) { /* The local session was already cleared. */ }
            }
        }
    }

    fun syncIfStale() {
        val owner = agenda.value.session?.institutionalId ?: return
        if (owner == lastSyncOwner && SystemClock.elapsedRealtime() - lastSyncAt < 90_000) return
        sync()
    }

    fun sync() = perform { login ->
        val snapshot = api.snapshot(login)
        val previous = MoodleCatalog.load(agenda.value.moodleCache)
        if (repository.saveMoodleCache(login.profile.id, MoodleCatalog.refresh(snapshot, previous))) {
            lastSyncOwner = login.profile.id
            lastSyncAt = SystemClock.elapsedRealtime()
        }
    }

    fun saveSelection(courses: Set<Long>) {
        if (state.value.busy) return
        val owner = agenda.value.session?.institutionalId ?: return
        val catalog = MoodleCatalog.load(agenda.value.moodleCache) ?: return
        mutableState.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                repository.saveMoodleCache(owner, catalog.updatedSelection(courses))
            } catch (error: Exception) {
                if (agenda.value.session?.institutionalId == owner) showError(error)
            } finally {
                if (agenda.value.session?.institutionalId == owner) mutableState.update { it.copy(busy = false) }
            }
        }
    }

    fun openTutor(task: MoodleTask) {
        if (state.value.busy) return
        mutableState.update { it.copy(tutor = TutorUi(task), error = null, notice = null) }
        perform { login ->
            val details = api.tutorDetails(login, task)
            if (agenda.value.session?.institutionalId != login.profile.id) return@perform
            mutableState.update { current ->
                if (current.tutor?.task?.id == task.id) {
                    current.copy(tutor = TutorUi(task, details.quota, details.quota.lastAnswer, details.attachments,
                        details.moodleUrl, description = details.description, references = details.references,
                        document = details.quota.document, history = details.history))
                } else current
            }
        }
    }

    fun closeTutor() = mutableState.update { it.copy(tutor = null, error = null, notice = null) }

    fun openQuiz(quiz: MoodleQuiz) {
        if (state.value.busy) return
        mutableState.update { it.copy(quiz = QuizUi(quiz), tutor = null, error = null, notice = null) }
        perform { login ->
            val overview = api.quizOverview(login, quiz)
            updateQuiz(login, quiz) { it.copy(overview = overview) }
            if (overview.state == "finished") recordSubmission(login, quiz)
        }
    }

    fun closeQuiz() = mutableState.update { it.copy(quiz = null, error = null, notice = null) }

    fun startQuiz() {
        val current = state.value.quiz ?: return
        perform { login ->
            val activeId = current.overview?.attemptId
            val attempt = if (activeId == null) api.startQuiz(login, current.quiz) else api.resumeQuiz(login, current.quiz, activeId)
            updateQuiz(login, current.quiz) { it.withAttempt(attempt) }
        }
    }

    fun refreshQuizAttempt() {
        val current = state.value.quiz ?: return
        val attempt = current.attempt ?: return
        perform { login ->
            val overview = api.quizOverview(login, current.quiz)
            val refreshed = QuizUi(current.quiz, overview)
            val review = current.review
            val latest = when {
                !overview.canResume || overview.attemptId != attempt.id -> refreshed
                review == null -> refreshed.withAttempt(api.resumeQuiz(login, current.quiz, attempt.id))
                else -> {
                    val draft = review.refreshed(api.quizDraft(login, current.quiz, attempt.id, generate = false))
                    val page = draft.snapshot.pages.firstOrNull { it.index == attempt.page.index } ?: draft.snapshot.pages.first()
                    if (viewingQuiz(login, current.quiz) && draft.answers.size < review.answers.size) {
                        mutableState.update { it.copy(notice = "Se actualizaron las respuestas que cambiaron en Moodle. Revisa el borrador antes de enviar.") }
                    }
                    current.copy(overview = overview).withReview(draft, page)
                }
            }
            updateQuiz(login, current.quiz) { latest }
            if (overview.state == "finished") recordSubmission(login, current.quiz)
        }
    }

    suspend fun loadQuizImage(quiz: MoodleQuiz, attempt: QuizAttempt, image: QuizImage): ByteArray? {
        val owner = agenda.value.session?.institutionalId ?: return null
        val login = withContext(Dispatchers.IO) { store.get(owner) } ?: return null
        return try {
            val bytes = api.quizImage(login, quiz, attempt, image)
            val active = state.value.quiz?.attempt
            bytes.takeIf { viewingQuiz(login, quiz) && active?.id == attempt.id && active.page.index == attempt.page.index }
        } catch (_: IOException) {
            null
        }
    }

    fun setQuizAnswer(slot: Int, values: List<String>) {
        if (state.value.busy) return
        mutableState.update { state -> state.copy(quiz = state.quiz?.let {
            it.copy(answers = it.answers + (slot to values), explanations = it.explanations - slot,
                review = it.review?.edit(slot, values))
        }) }
    }

    fun loadQuizIndex() {
        val current = state.value.quiz ?: return
        val attempt = current.attempt ?: return
        if (current.review != null) return
        perform { login ->
            val index = api.quizIndex(login, current.quiz, attempt.id)
            updateQuiz(login, current.quiz) { it.copy(index = index) }
        }
    }

    fun prepareQuizDraft() {
        val current = state.value.quiz ?: return
        val attempt = current.attempt ?: return
        if (current.review != null) return
        perform { login ->
            val snapshot = api.quizDraft(login, current.quiz, attempt.id, generate = true)
            val currentQuestions = attempt.page.questions.associateBy { it.slot }
            val edits = snapshot.pages.flatMap { it.questions }.filter { currentQuestions[it.slot] == it }
                .mapNotNull { question -> current.changedAnswers[question.slot]?.let { question.slot to it } }.toMap()
            val proposals = snapshot.suggestions.filter { it.slot !in edits }
            val review = QuizReview(snapshot, attempt.page, proposals.associate { it.slot to it.values } + edits,
                proposals.associate { it.slot to it.reason })
            updateQuiz(login, current.quiz) { it.withReview(review, snapshot.pages.first()) }
            if (viewingQuiz(login, current.quiz) && snapshot.interrupted) {
                mutableState.update { it.copy(notice = "La IA avanzó en parte del cuestionario. Puedes completar los espacios pendientes.") }
            }
        }
    }

    fun discardQuizDraft() {
        if (state.value.busy) return
        mutableState.update { state ->
            val quiz = state.quiz ?: return@update state
            val review = quiz.review ?: return@update state
            val attempt = quiz.attempt ?: return@update state
            state.copy(quiz = quiz.withAttempt(attempt.copy(page = review.origin)))
        }
        refreshQuizAttempt()
    }

    fun suggestQuizAnswers() {
        val current = state.value.quiz ?: return
        val attempt = current.attempt ?: return
        perform { login ->
            val suggestions = api.quizSuggestions(login, current.quiz, attempt)
            updateQuiz(login, current.quiz) { quiz ->
                quiz.copy(answers = quiz.answers + suggestions.associate { it.slot to it.values },
                    explanations = suggestions.associate { it.slot to it.reason })
            }
            if (viewingQuiz(login, current.quiz)) mutableState.update {
                it.copy(notice = if (suggestions.isEmpty()) "La IA no encontró una respuesta con los datos de esta página."
                    else "Revisa las sugerencias de la IA antes de guardar o enviar.")
            }
        }
    }

    fun saveQuiz(action: String, onSaved: () -> Unit = {}, targetPage: Int? = null) {
        if (state.value.busy) return
        val current = state.value.quiz ?: return
        val attempt = current.attempt ?: return
        val review = current.review
        if (review != null) {
            if (action == "finish") {
                perform { login ->
                    val overview = api.submitQuizDraft(login, current.quiz, attempt.id, review.snapshot.revision, review.answers)
                    if (overview.state == "finished") recordSubmission(login, current.quiz)
                    updateQuiz(login, current.quiz) { QuizUi(current.quiz, overview) }
                }
            } else {
                val destination = when (action) {
                    "next" -> attempt.page.next
                    "previous" -> attempt.page.previous
                    else -> targetPage
                }
                val page = review.snapshot.pages.firstOrNull { it.index == destination } ?: return
                mutableState.update { it.copy(quiz = current.withReview(review, page), error = null, notice = null) }
                onSaved()
            }
            return
        }
        perform { login ->
            val result = api.editQuiz(login, current.quiz, attempt, action, current.changedAnswers, targetPage)
            if (result.overview?.state == "finished") recordSubmission(login, current.quiz)
            updateQuiz(login, current.quiz) { quiz ->
                result.overview?.let { QuizUi(current.quiz, it) } ?: quiz.withAttempt(attempt.copy(page = checkNotNull(result.page)))
            }
            if (viewingQuiz(login, current.quiz)) {
                if (action == "save") mutableState.update { it.copy(notice = "Respuestas guardadas en Moodle.") }
                onSaved()
            }
        }
    }

    private fun viewingQuiz(login: MoodleLogin, quiz: MoodleQuiz): Boolean =
        agenda.value.session?.institutionalId == login.profile.id &&
            state.value.quiz?.quiz?.let { it.id == quiz.id && it.courseId == quiz.courseId } == true

    private fun updateQuiz(login: MoodleLogin, quiz: MoodleQuiz, update: (QuizUi) -> QuizUi) {
        if (viewingQuiz(login, quiz)) mutableState.update { state -> state.copy(quiz = state.quiz?.let(update)) }
    }

    fun closePreview() = mutableState.update { it.copy(tutor = it.tutor?.copy(preview = null)) }

    fun closePdf() = mutableState.update { it.copy(tutor = it.tutor?.copy(pdfPreview = null)) }

    fun loadOlderTurns() {
        val tutor = state.value.tutor ?: return
        val before = tutor.history.before ?: return
        perform { login ->
            val older = api.tutorHistory(login, tutor.task, before)
            updateTutor(login, tutor.task) { current ->
                current.copy(history = TutorHistory(older.turns + current.history.turns, older.before))
            }
        }
    }

    fun openChatFile(id: String) {
        val task = state.value.tutor?.task ?: return
        perform { login ->
            val file = api.tutorDocument(login, task, id)
            updateTutor(login, task) { it.copy(document = file, pdfPreview = null) }
            if (file.isPdf && viewing(login, task)) showPdf(login, task, file)
        }
    }

    fun academicProfile(account: String): AcademicPreferences? = store.academicProfile(account)

    fun saveAcademicProfile(account: String, profile: AcademicPreferences) {
        if (agenda.value.session?.institutionalId == account) store.saveAcademicProfile(account, profile)
    }

    fun addReferences(uris: List<Uri>, resolver: ContentResolver) {
        val task = state.value.tutor?.task ?: return
        if (uris.isEmpty()) return
        perform { login ->
            var added = 0
            var failed = 0
            var firstError: String? = null
            for (uri in uris.distinct()) {
                if (!viewing(login, task)) break
                val file = try {
                    api.uploadReference(login, task, uri, resolver)
                } catch (error: Exception) {
                    if (error is CancellationException || (error is ApiError && error.status in listOf(401, 403))) throw error
                    failed++
                    if (firstError == null) firstError = (error as? ApiError)?.message ?: "No se pudo leer o cargar el documento."
                    continue
                }
                added++
                updateTutor(login, task) { tutor ->
                    tutor.copy(references = tutor.references.filterNot { it.id == file.id } + file)
                }
            }
            if (viewing(login, task)) mutableState.update {
                it.copy(notice = when (added) { 0 -> null; 1 -> "Se guardó un documento de referencia."; else -> "Se guardaron $added documentos de referencia." },
                    error = if (failed > 1) "No se pudieron cargar $failed documentos. $firstError" else firstError)
            }
        }
    }

    fun removeReference(reference: MoodleReference) {
        val task = state.value.tutor?.task ?: return
        perform { login ->
            api.removeReference(login, task, reference)
            updateTutor(login, task) { tutor -> tutor.copy(references = tutor.references.filterNot { it.id == reference.id }) }
        }
    }

    fun openArchive(file: MoodleAttachment) {
        val task = state.value.tutor?.task ?: return
        perform { login ->
            val entries = api.archive(login, task, file)
            if (agenda.value.session?.institutionalId != login.profile.id) return@perform
            mutableState.update { current ->
                val tutor = current.tutor
                if (tutor?.task?.id == task.id) current.copy(tutor = tutor.copy(preview = ArchivePreview(file, entries)))
                else current
            }
        }
    }

    fun saveAttachment(file: MoodleAttachment, entry: MoodleArchiveEntry?, destination: Uri, resolver: ContentResolver) {
        val task = state.value.tutor?.task ?: return
        perform { login ->
            val data = api.download(login, task, file, entry?.id)
            if (!viewing(login, task)) return@perform
            writeFile(resolver, destination, data)
            mutableState.update { it.copy(notice = "Se guardó ${entry?.fileName ?: file.name}.") }
        }
    }

    fun openPdf(document: TutorDocument) {
        val task = state.value.tutor?.task ?: return
        perform { login -> showPdf(login, task, document) }
    }

    fun saveDocument(document: TutorDocument, destination: Uri, resolver: ContentResolver) {
        val task = state.value.tutor?.task ?: return
        perform { login ->
            val file = localDocument(login, task, document)
            if (!viewing(login, task)) return@perform
            withContext(Dispatchers.IO) {
                val output = resolver.openOutputStream(destination)
                    ?: throw ApiError(422, "No se pudo abrir el destino del archivo.")
                output.use { target -> file.inputStream().use { it.copyTo(target) } }
            }
            if (viewing(login, task)) mutableState.update { it.copy(notice = "Se guardó el archivo.") }
        }
    }

    fun reviewDelivery(document: TutorDocument) {
        val task = state.value.tutor?.task ?: return
        perform { login ->
            val declaration = api.deliveryDeclaration(login, task, document)
            updateTutor(login, task) { tutor -> tutor.copy(deliveryReview = DeliveryReview(document, declaration)) }
        }
    }

    fun closeDeliveryReview() = mutableState.update { it.copy(tutor = it.tutor?.copy(deliveryReview = null)) }

    fun confirmDelivery() {
        val tutor = state.value.tutor ?: return
        val review = tutor.deliveryReview ?: return
        closeDeliveryReview()
        perform { login ->
            updateTutor(login, tutor.task) { it.copy(document = review.document.copy(status = "sending", notice = "")) }
            val result = try {
                api.submitDocument(login, tutor.task, review.document, review.declaration)
            } catch (error: Exception) {
                updateTutor(login, tutor.task) {
                    it.copy(document = review.document.copy(status = "pending", notice = "El archivo sigue guardado en Aula Clara."))
                }
                throw error
            }
            updateTutor(login, tutor.task) { current -> current.copy(document = result) }
            if (result.status == "submitted") recordSubmission(login, tutor.task)
        }
    }

    private suspend fun recordSubmission(login: MoodleLogin, activity: MoodleActivity) {
        val current = agenda.value
        if (current.session?.institutionalId != login.profile.id) return
        val catalog = MoodleCatalog.load(current.moodleCache) ?: return
        val updated = catalog.withSubmitted(activity)
        if (updated != current.moodleCache) repository.saveMoodleCache(login.profile.id, updated)
    }

    fun tutorAnswer(mode: String, prompt: String) {
        val task = state.value.tutor?.task ?: return
        perform { login ->
            val status = api.tutorAnswer(login, task, mode, prompt, academicProfile(login.profile.id))
            if (agenda.value.session?.institutionalId != login.profile.id) return@perform
            val catalog = MoodleCatalog.load(agenda.value.moodleCache)
            if (catalog != null) repository.saveMoodleCache(login.profile.id, catalog.withRemaining(status.remaining))
            updateTutor(login, task) { tutor ->
                tutor.copy(quota = status, answer = status.answer, document = status.document ?: tutor.document,
                    history = tutor.history.copy(turns = tutor.history.turns + status.turns))
            }
            if (mode == "generar" && viewing(login, task)) {
                status.document?.takeIf { it.isPdf }?.let { showPdf(login, task, it) }
            }
        }
    }

    private suspend fun showPdf(login: MoodleLogin, task: MoodleTask, document: TutorDocument) {
        val file = localDocument(login, task, document)
        updateTutor(login, task) { tutor ->
            if (tutor.document?.id == document.id) tutor.copy(pdfPreview = file) else tutor
        }
    }

    private suspend fun localDocument(login: MoodleLogin, task: MoodleTask, document: TutorDocument): File =
        withContext(Dispatchers.IO) {
            val owner = login.profile.id
            check(owner.matches(pdfId) && document.id.matches(pdfId))
            val path = if (document.isPdf) "tutor-pdf/$owner/${document.id}.pdf" else "tutor-files/$owner/${document.id}"
            val file = File(cacheDir, path)
            if (file.isFile && file.length() > 0) return@withContext file
            try {
                val data = api.documentFile(login, task, document)
                if (document.isPdf && (data.size < pdfHeader.size || !pdfHeader.indices.all { data[it] == pdfHeader[it] })) {
                    throw ApiError(502, "El archivo recibido no se pudo leer como PDF.")
                }
                AtomicFile(file).writeBytes(data)
            } catch (error: IOException) {
                if (error is ApiError) throw error
                throw ApiError(503, "La entrega está guardada en Aula Clara. Vuelve a intentar descargar el archivo.")
            }
            file
        }

    private fun viewing(login: MoodleLogin, task: MoodleTask): Boolean =
        agenda.value.session?.institutionalId == login.profile.id &&
            state.value.tutor?.task?.let { it.id == task.id && it.courseId == task.courseId } == true

    private fun updateTutor(login: MoodleLogin, task: MoodleTask, update: (TutorUi) -> TutorUi) {
        if (!viewing(login, task)) return
        mutableState.update { state -> state.copy(tutor = state.tutor?.let(update)) }
    }

    private suspend fun writeFile(resolver: ContentResolver, destination: Uri, data: ByteArray) = withContext(Dispatchers.IO) {
        val output = resolver.openOutputStream(destination) ?: throw ApiError(422, "No se pudo abrir el destino del archivo.")
        output.use { it.write(data) }
    }

    private fun perform(action: suspend (MoodleLogin) -> Unit) {
        if (state.value.busy) return
        val owner = agenda.value.session?.institutionalId
        mutableState.update { it.copy(busy = true, error = null, notice = null) }
        viewModelScope.launch {
            try {
                val login = withContext(Dispatchers.IO) { store.get(owner) }
                if (login == null) {
                    mutableState.update { it.copy(needsLogin = true) }
                } else {
                    mutableState.update { it.copy(needsLogin = false) }
                    action(login)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (agenda.value.session?.institutionalId == owner) showError(error)
            } finally {
                if (agenda.value.session?.institutionalId == owner) mutableState.update { it.copy(busy = false) }
            }
        }
    }

    private fun showError(error: Exception) {
        if (error is CancellationException) throw error
        val message = when (error) {
            is ActivityNotFoundException -> "Para iniciar sesión, instala Chrome u otro navegador compatible con pestañas personalizadas. En Android Studio, puedes usar un emulador con Google Play."
            is ApiError -> error.message
            else -> "No se pudo conectar con Aula Clara."
        }
        mutableState.update { state ->
            state.copy(error = message,
                needsLogin = state.needsLogin || (error is ApiError && error.status in listOf(401, 403)))
        }
    }
}
