package ec.edu.aulaclara.ui

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private data class PdfPage(val bitmap: Bitmap, val count: Int)

@Composable
internal fun TutorPdfPreview(fileName: String, file: File, onClose: () -> Unit) {
    var index by rememberSaveable(file.path) { mutableIntStateOf(0) }
    val result by produceState<Result<PdfPage>?>(null, file, index) {
        value = null
        value = withContext(Dispatchers.IO) {
            try {
                Result.success(renderPage(file, index))
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Result.failure(error)
            }
        }
    }
    val page = result?.getOrNull()

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 660.dp).fillMaxWidth(0.94f).fillMaxHeight(0.92f),
            shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(fileName, style = MaterialTheme.typography.titleMedium)
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    when {
                        page != null -> Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                            Image(page.bitmap.asImageBitmap(), "Página ${index + 1} del PDF",
                                Modifier.fillMaxWidth().aspectRatio(page.bitmap.width.toFloat() / page.bitmap.height))
                        }
                        result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        else -> Text("No se pudo mostrar el PDF. Puedes guardar una copia desde la tarea.")
                    }
                }
                if (page != null) {
                    Text("Página ${index + 1} de ${page.count}", modifier = Modifier.align(Alignment.CenterHorizontally))
                }
                if ((page?.count ?: 0) > 1) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton({ index-- }, enabled = index > 0) { Text("Anterior") }
                        TextButton({ index++ }, enabled = page != null && index + 1 < page.count) { Text("Siguiente") }
                    }
                }
                TextButton(onClose, modifier = Modifier.align(Alignment.End)) { Text("Cerrar PDF") }
            }
        }
    }
}

private fun renderPage(file: File, index: Int): PdfPage =
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
        PdfRenderer(descriptor).use { renderer ->
            renderer.openPage(index).use { page ->
                val scale = 1600f / maxOf(page.width, page.height)
                val bitmap = Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1),
                    (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(android.graphics.Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                PdfPage(bitmap, renderer.pageCount)
            }
        }
    }
