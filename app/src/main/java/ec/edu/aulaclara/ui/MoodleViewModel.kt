package ec.edu.aulaclara.ui

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ec.edu.aulaclara.data.AgendaRepository
import ec.edu.aulaclara.data.remote.ApiError
import ec.edu.aulaclara.data.remote.MoodleApi
import ec.edu.aulaclara.data.remote.MoodleArchiveEntry
import ec.edu.aulaclara.data.remote.MoodleAttachment
import ec.edu.aulaclara.data.remote.MoodleCatalog
import ec.edu.aulaclara.data.remote.MoodleLogin
import ec.edu.aulaclara.data.remote.MoodleSessionStore
import ec.edu.aulaclara.data.remote.MoodleTask
import ec.edu.aulaclara.data.remote.TutorStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ArchivePreview(val file: MoodleAttachment, val entries: List<MoodleArchiveEntry>)

internal data class TutorUi(
    val task: MoodleTask,
    val quota: TutorStatus? = null,
    val answer: String = "",
    val attachments: List<MoodleAttachment> = emptyList(),
    val moodleUrl: String? = null,
    val preview: ArchivePreview? = null,
)

internal data class MoodleUiState(
    val signingIn: Boolean = false,
    val busy: Boolean = false,
    val needsLogin: Boolean = false,
    val tutor: TutorUi? = null,
    val error: String? = null,
    val notice: String? = null,
)

internal class MoodleViewModel(
    private val api: MoodleApi,
    private val store: MoodleSessionStore,
    private val repository: AgendaRepository,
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
        val previous = MoodleCatalog.load(agenda.value.moodleCache)
        val snapshot = api.snapshot(login)
        if (repository.saveMoodleCache(login.profile.id, MoodleCatalog.refresh(snapshot, previous))) {
            lastSyncOwner = login.profile.id
            lastSyncAt = SystemClock.elapsedRealtime()
        }
    }

    fun saveSelection(courses: Set<Long>, tasks: Set<Long>) {
        val owner = agenda.value.session?.institutionalId ?: return
        val catalog = MoodleCatalog.load(agenda.value.moodleCache) ?: return
        viewModelScope.launch {
            repository.saveMoodleCache(owner, catalog.updatedSelection(courses, tasks))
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
                    current.copy(tutor = TutorUi(task, details.quota, details.quota.lastAnswer, details.attachments, details.moodleUrl))
                } else current
            }
        }
    }

    fun closeTutor() = mutableState.update { it.copy(tutor = null, error = null, notice = null) }

    fun closePreview() = mutableState.update { it.copy(tutor = it.tutor?.copy(preview = null)) }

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
            if (agenda.value.session?.institutionalId != login.profile.id || state.value.tutor?.task?.id != task.id) return@perform
            withContext(Dispatchers.IO) {
                val output = resolver.openOutputStream(destination) ?: throw ApiError(422, "No se pudo abrir el destino del archivo.")
                output.use { it.write(data) }
            }
            mutableState.update { it.copy(notice = "Se guardó ${entry?.fileName ?: file.name}.") }
        }
    }

    fun tutorAnswer(mode: String, prompt: String) {
        val task = state.value.tutor?.task ?: return
        perform { login ->
            val status = api.tutorAnswer(login, task, mode, prompt)
            if (agenda.value.session?.institutionalId != login.profile.id) return@perform
            val catalog = MoodleCatalog.load(agenda.value.moodleCache)
            if (catalog != null) repository.saveMoodleCache(login.profile.id, catalog.withRemaining(status.remaining))
            mutableState.update { current ->
                val tutor = current.tutor
                if (tutor?.task?.id == task.id) current.copy(tutor = tutor.copy(quota = status, answer = status.answer))
                else current
            }
        }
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
