package ec.edu.aulaclara.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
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
internal fun AuthScreen(state: MoodleUiState, onSignIn: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            BrandMark()
            PageTitle("Aula Clara", "Organiza tu agenda con tu cuenta institucional.")
            PrimaryButton("Continuar con Microsoft", onSignIn, Modifier.testTag("microsoft_login"),
                enabled = !state.signingIn)
            Text("En Moodle, elige Microsoft 365 Uleam. Crearemos tu cuenta de Aula Clara en el primer acceso.",
                style = MaterialTheme.typography.bodyMedium)
            if (state.signingIn) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { InfoBox(it, error = true) }
        }
    }
}
