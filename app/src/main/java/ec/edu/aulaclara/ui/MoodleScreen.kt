package ec.edu.aulaclara.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ec.edu.aulaclara.BuildConfig
import ec.edu.aulaclara.data.remote.MoodleApi
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val dueFormat = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.forLanguageTag("es-EC"))

@Composable
internal fun MoodleRoute(email: String, owner: ViewModelStoreOwner, onBack: () -> Unit) {
    PageColumn {
        TextButton(onBack) { Text("Volver a ajustes") }
        PageTitle("Moodle", "Consulta hasta tres tareas pendientes.")
        if (BuildConfig.AULA_CLARA_API_URL.isBlank()) {
            InfoBox("Configura la dirección del backend para usar Moodle.")
            return@PageColumn
        }

        val vm = viewModel<MoodleViewModel>(viewModelStoreOwner = owner, key = "moodle:$email") {
            MoodleViewModel(MoodleApi(BuildConfig.AULA_CLARA_API_URL), email)
        }
        val state by vm.state.collectAsStateWithLifecycle()
        if (state.signedIn) {
            ConsultationForm(email, state, vm::consult, vm::signOut)
        } else {
            IntegrationLogin(email, state.busy, vm::authenticate)
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { InfoBox(it, error = true) }
    }
}

@Composable
private fun IntegrationLogin(email: String, busy: Boolean, onAuthenticate: (String, Boolean) -> Unit) {
    var register by rememberSaveable { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    Text(if (register) "Crea tu cuenta de integración" else "Inicia sesión en la integración",
        style = MaterialTheme.typography.titleMedium)
    Text(email)
    MoodlePassword(password, { password = it }, "Contraseña de integración", 128, !busy)
    if (register) Text("Usa una contraseña propia de Aula Clara de al menos 12 caracteres.")
    Button(
        onClick = { onAuthenticate(password, register); password = "" },
        enabled = !busy && password.length >= (if (register) 12 else 1),
        modifier = Modifier.fillMaxWidth(),
    ) { Text(if (register) "Registrar cuenta" else "Iniciar sesión") }
    TextButton({ register = !register; password = "" }, enabled = !busy) {
        Text(if (register) "Ya tengo una cuenta" else "Crear cuenta de integración")
    }
}

@Composable
private fun ConsultationForm(
    email: String,
    state: MoodleUiState,
    onConsult: (String, String) -> Unit,
    onSignOut: () -> Unit,
) {
    var username by remember(email) { mutableStateOf(email) }
    var password by remember { mutableStateOf("") }
    OutlinedTextField(
        username, { username = it.take(254) },
        label = { Text("Usuario de Moodle") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        modifier = Modifier.fillMaxWidth(), enabled = !state.busy, singleLine = true,
    )
    MoodlePassword(password, { password = it }, "Contraseña de Moodle", 256, !state.busy)
    Text("La contraseña de Moodle se usa durante la consulta y luego se descarta.",
        style = MaterialTheme.typography.bodyMedium)
    Button(
        onClick = { onConsult(username, password); password = "" },
        enabled = !state.busy && username.isNotBlank() && password.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) { Text("Consultar tareas") }

    state.preview?.let { result ->
        when {
            result.incomplete -> InfoBox("La consulta quedó incompleta. Moodle puede tener otras tareas pendientes.")
            result.hasMore -> InfoBox("Se muestran las tres primeras tareas pendientes.")
            result.tasks.isEmpty() -> InfoBox("Moodle no muestra tareas próximas pendientes.")
        }
        result.tasks.forEach { task ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(task.title, style = MaterialTheme.typography.titleMedium)
                    Text(task.course)
                    task.due?.let { due ->
                        Text(due.atZoneSameInstant(ZoneId.systemDefault()).format(dueFormat))
                    }
                }
            }
        }
    }
    TextButton(onSignOut, enabled = !state.busy) { Text("Cerrar sesión de integración") }
}

@Composable
private fun MoodlePassword(value: String, onChange: (String) -> Unit, label: String, limit: Int, enabled: Boolean) {
    OutlinedTextField(
        value, { onChange(it.take(limit)) },
        label = { Text(label) }, enabled = enabled, modifier = Modifier.fillMaxWidth(), singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
}
