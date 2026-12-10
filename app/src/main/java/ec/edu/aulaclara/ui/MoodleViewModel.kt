package ec.edu.aulaclara.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ec.edu.aulaclara.data.remote.ApiError
import ec.edu.aulaclara.data.remote.MoodleApi
import ec.edu.aulaclara.data.remote.MoodlePreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class MoodleUiState(
    val signedIn: Boolean = false,
    val busy: Boolean = false,
    val preview: MoodlePreview? = null,
    val error: String? = null,
)

internal class MoodleViewModel(private val api: MoodleApi, private val email: String) : ViewModel() {
    private var token: String? = null
    private val mutableState = MutableStateFlow(MoodleUiState())
    val state = mutableState.asStateFlow()

    fun authenticate(password: String, register: Boolean) = perform {
        token = api.authenticate(email, password, register)
        mutableState.update { it.copy(signedIn = true) }
    }

    fun consult(username: String, password: String) {
        val active = token ?: return
        perform {
            val preview = api.preview(active, username, password)
            mutableState.update { it.copy(preview = preview) }
        }
    }

    fun signOut() {
        val active = token ?: return
        perform {
            try {
                api.logout(active)
            } finally {
                clearSession()
            }
        }
    }

    private fun clearSession() {
        token = null
        mutableState.update { it.copy(signedIn = false, preview = null) }
    }

    private fun perform(operation: suspend () -> Unit) {
        if (mutableState.value.busy) return
        mutableState.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                operation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiError) {
                if (error.status == 401 && token != null) clearSession()
                mutableState.update { it.copy(error = error.message) }
            } catch (_: Exception) {
                mutableState.update { it.copy(error = "No se pudo conectar con Aula Clara. Inténtalo de nuevo.") }
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }
}
