package ec.edu.aulaclara.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ec.edu.aulaclara.BuildConfig
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

internal data class PublishedVersion(val code: Int, val name: String)

internal data class AppUpdateState(
    val available: PublishedVersion? = null,
    val checking: Boolean = false,
    val message: String? = null,
)

internal class AppUpdatesViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(AppUpdateState())
    val state = mutableState.asStateFlow()
    private var lastCheck: Long? = null
    private var dismissedCode: Int? = null
    private var dismissedAt = 0L

    fun check(manual: Boolean = false) {
        if (state.value.checking) return
        val now = SystemClock.elapsedRealtime()
        if (!manual && lastCheck?.let { now - it < 60_000 } == true) return
        lastCheck = now
        mutableState.value = state.value.copy(checking = true, message = null)
        viewModelScope.launch {
            val release = readPublishedVersion()
            val installedCode = BuildConfig.VERSION_CODE
            val deferred = release?.code == dismissedCode && now - dismissedAt < 24 * 60 * 60 * 1_000L
            val show = release != null && release.code > installedCode && (manual || !deferred)
            val message = if (manual) when {
                release == null -> "No se pudo buscar actualizaciones. Inténtalo de nuevo."
                release.code <= installedCode -> "Ya tienes la versión más reciente."
                else -> null
            } else null
            val available = if (release == null) state.value.available else release.takeIf { show }
            mutableState.value = AppUpdateState(available = available, message = message)
        }
    }

    fun dismiss() {
        val release = state.value.available ?: return
        dismissedCode = release.code
        dismissedAt = SystemClock.elapsedRealtime()
        mutableState.value = state.value.copy(available = null)
    }
}

private val versionPattern = Regex("[0-9]{1,8}\\.[0-9]{1,8}\\.[0-9]{1,8}")

private suspend fun readPublishedVersion(): PublishedVersion? = withContext(Dispatchers.IO) {
    val connection = URI(BuildConfig.AULA_CLARA_UPDATE_MANIFEST).toURL().openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Cache-Control", "no-cache")
        if (connection.responseCode != HttpURLConnection.HTTP_OK) return@withContext null
        val data = connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        val code = data.optInt("versionCode")
        val name = data.optString("versionName")
        if (code > 0 && versionPattern.matches(name)) PublishedVersion(code, name) else null
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    } finally {
        connection.disconnect()
    }
}

@Composable
internal fun AppUpdateDialog(release: PublishedVersion, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var openFailed by remember(release.code) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Actualización disponible") },
        text = {
            Text(if (openFailed) "No se pudo abrir el navegador. Puedes volver a descargar Aula Clara desde el QR."
            else "Descarga Aula Clara ${release.name}. Cuando termine, abre el APK y confirma la actualización en Android. Tu agenda se conserva.")
        },
        confirmButton = {
            TextButton({
                val uri = Uri.parse("${BuildConfig.AULA_CLARA_DOWNLOAD_SITE}/Aula-Clara-Android.apk")
                    .buildUpon().appendQueryParameter("v", release.code.toString()).build()
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    onDismiss()
                } catch (_: ActivityNotFoundException) {
                    openFailed = true
                }
            }) { Text("Actualizar") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Más tarde") } },
    )
}
