@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package ec.edu.aulaclara.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ec.edu.aulaclara.data.DeliveryOrder
import android.Manifest
import android.os.Build
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

@Composable
internal fun SettingsScreen(
    state: SettingsUiState,
    onTheme: (String) -> Unit,
    onReminders: (Boolean) -> Unit,
    onOrder: (DeliveryOrder) -> Unit,
    onSignOut: () -> Unit,
) {
    var logout by rememberSaveable { mutableStateOf(false) }
    var permissionDenied by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionDenied = !granted
        if (granted) onReminders(true)
    }
    PageColumn {
        PageTitle("Ajustes", "Personaliza tu agenda y tu sesi�n.")
        SectionLabel("APARIENCIA")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf("Claro", "Oscuro", "Sistema").forEach { theme -> FilterChip(state.preferences.theme == theme, { onTheme(theme) }, label = { Text(theme) }) }
        }
        SectionLabel("RECORDATORIOS")
        OutlinedCard(colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(AulaIcons.NotificationsNone, null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text("Avisos de entregas", style = MaterialTheme.typography.titleMedium)
                    Text("24 horas antes", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(state.preferences.reminders, { enabled ->
                    permissionDenied = false
                    if (enabled && Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                            Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else onReminders(enabled)
                }, Modifier.testTag("reminders_switch"))
            }
        }
        Text("Se programan avisos para las entregas pendientes con m�s de 24 horas de anticipaci�n. Android puede retrasarlos por ahorro de bater�a.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (permissionDenied) Text("Permite las notificaciones en los ajustes de Android para activar los avisos.", color = MaterialTheme.colorScheme.error)
        SectionLabel("ENTREGAS")
        ChoiceField("Orden de entregas", state.preferences.order.label, DeliveryOrder.entries.map { it.label }, { onOrder(DeliveryOrder.entries[it]) })
        SectionLabel("CUENTA LOCAL")
        OutlinedCard(colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(state.session?.name.orEmpty(), style = MaterialTheme.typography.titleMedium)
                Text(state.session?.email.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton({ logout = true }, Modifier.testTag("sign_out"), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Icon(AulaIcons.Logout, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Cerrar sesi�n")
                }
            }
        }
        InfoBox("Tu agenda y tus preferencias se guardan en este dispositivo. Cerrar sesi�n conserva los datos para tu pr�ximo acceso.")
        Text("Aula Clara � Etapa 4", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (logout) AlertDialog(onDismissRequest = { logout = false }, title = { Text("�Cerrar sesi�n?") },
        text = { Text("Volver�s al acceso. Tus materias, entregas y preferencias seguir�n guardadas en este dispositivo.") },
        confirmButton = { TextButton(onSignOut) { Text("Cerrar sesi�n") } }, dismissButton = { TextButton({ logout = false }) { Text("Cancelar") } })
}

