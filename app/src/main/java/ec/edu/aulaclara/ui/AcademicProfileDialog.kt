package ec.edu.aulaclara.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ec.edu.aulaclara.data.remote.AcademicPreferences

@Composable
internal fun AcademicProfileDialog(
    profile: AcademicPreferences?,
    generating: Boolean,
    onDismiss: () -> Unit,
    onSave: (AcademicPreferences) -> Unit,
) {
    var studies by rememberSaveable { mutableStateOf(profile?.studies.orEmpty()) }
    var work by rememberSaveable { mutableStateOf(profile?.typicalWork.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Perfil académico") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("El asistente usará tu perfil para adaptar la ayuda. En cada tarea puedes pedir un trabajo diferente.")
                OutlinedTextField(studies, { studies = it.take(120) },
                    modifier = Modifier.fillMaxWidth().testTag("academic_studies"),
                    label = { Text("¿Qué estudias?") }, singleLine = true)
                OutlinedTextField(work, { work = it.take(300) },
                    modifier = Modifier.fillMaxWidth().testTag("academic_work"),
                    label = { Text("¿Qué trabajos haces más seguido?") },
                    placeholder = { Text("Ejercicios, informes, presentaciones, código…") }, maxLines = 4)
            }
        },
        confirmButton = {
            TextButton({ onSave(AcademicPreferences(studies.trim(), work.trim())) },
                enabled = studies.trim().length >= 2 && work.trim().length >= 2) {
                Text(if (generating) "Guardar y generar" else "Guardar perfil")
            }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancelar") } },
    )
}
