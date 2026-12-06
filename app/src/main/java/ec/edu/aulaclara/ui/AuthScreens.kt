package ec.edu.aulaclara.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun SplashScreen() {
    Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        BrandMark(96)
        Spacer(Modifier.height(24.dp))
        Text("Aula Clara", style = MaterialTheme.typography.headlineLarge)
        Text("Tu próximo paso, a tiempo.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(48.dp))
        LinearProgressIndicator(Modifier.width(160.dp))
        Spacer(Modifier.height(12.dp))
        Text("Preparando tu agenda", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun AuthScreen(
    register: Boolean,
    state: AuthUiState,
    onSwitch: () -> Unit,
    onName: (String) -> Unit,
    onEmail: (String) -> Unit,
    onPassword: (String) -> Unit,
    onConfirmation: (String) -> Unit,
    onSubmit: () -> Unit,
    onDemo: () -> Unit,
) {
    var showPassword by remember { mutableStateOf(false) }
    val emailError = state.attempted && !state.validEmail
    val passwordError = state.attempted && !state.validPassword
    val nameError = state.attempted && register && state.name.isBlank()
    val confirmationError = state.attempted && register && state.password != state.confirmation
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (register) IconButton(onSwitch) { Icon(AulaIcons.ArrowBack, "Volver al acceso") }
                BrandMark()
            }
            PageTitle(if (register) "Crea tu cuenta" else "Qué bueno verte", if (register) "Empieza con lo esencial." else "Entra y organiza tus próximas entregas.")
            if (register) OutlinedTextField(state.name, onName, Modifier.fillMaxWidth().testTag("register_name"),
                label = { Text("Nombre") }, singleLine = true, isError = nameError,
                supportingText = if (nameError) ({ Text("Escribe tu nombre para continuar.") }) else null)
            OutlinedTextField(state.email, onEmail, Modifier.fillMaxWidth().testTag("auth_email"), label = { Text("Correo electrónico") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), singleLine = true, isError = emailError,
                supportingText = if (emailError) ({ Text("Escribe un correo válido, por ejemplo nombre@correo.com.") }) else null)
            OutlinedTextField(state.password, onPassword, Modifier.fillMaxWidth().testTag("auth_password"), label = { Text("Contraseña") },
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), singleLine = true, isError = passwordError,
                trailingIcon = { IconButton({ showPassword = !showPassword }) { Icon(if (showPassword) AulaIcons.VisibilityOff else AulaIcons.Visibility, if (showPassword) "Ocultar contraseña" else "Mostrar contraseña") } },
                supportingText = { Text(if (passwordError) "La contraseña debe tener al menos 8 caracteres." else "Usa al menos 8 caracteres.") })
            if (register) OutlinedTextField(state.confirmation, onConfirmation, Modifier.fillMaxWidth().testTag("auth_confirmation"), label = { Text("Confirmar contraseña") },
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true, isError = confirmationError,
                supportingText = if (confirmationError) ({ Text("Las contraseñas deben coincidir.") }) else null)
            PrimaryButton(if (register) "Crear cuenta" else "Iniciar sesión", onSubmit,
                Modifier.testTag("auth_submit"), enabled = !state.submitting)
            if (state.submitting) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            TextButton(onSwitch, Modifier.align(Alignment.CenterHorizontally)) { Text(if (register) "Ya tengo cuenta" else "Crear cuenta") }
            InfoBox("Cuenta local en este dispositivo. Tu agenda se conserva al cerrar sesión. No hay sincronización en la nube ni recuperación de contraseña.")
            if (!register) SecondaryButton("Explorar demostración", onDemo, Modifier.testTag("login_demo"), enabled = !state.submitting)
        }
    }
}

