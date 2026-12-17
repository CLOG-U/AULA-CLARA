package ec.edu.aulaclara.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import ec.edu.aulaclara.data.remote.MoodleQuiz
import ec.edu.aulaclara.data.remote.QuizAttempt
import ec.edu.aulaclara.data.remote.QuizImage
import ec.edu.aulaclara.data.remote.QuizIndexEntry
import ec.edu.aulaclara.data.remote.QuizQuestion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val quizTime = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Spanish)

@Composable
internal fun QuizCards(quizzes: List<MoodleQuiz>, open: (MoodleQuiz) -> Unit) {
    if (quizzes.isEmpty()) return
    SectionLabel("Cuestionarios")
    quizzes.forEach { quiz ->
        OutlinedCard({ open(quiz) }, Modifier.fillMaxWidth().testTag("moodle_quiz_${quiz.id}")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(quiz.title, style = MaterialTheme.typography.titleMedium)
                quiz.closesAt?.let { Text("Cierre ${it.atZoneSameInstant(ZoneId.systemDefault()).format(quizTime)}") }
            }
        }
    }
}

@Composable
internal fun QuizRoute(quiz: MoodleQuiz?, vm: MoodleViewModel, onBack: () -> Unit, onLogin: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val current = state.quiz?.takeIf { quiz != null && it.quiz.id == quiz.id && it.quiz.courseId == quiz.courseId }
    var leaving by remember { mutableStateOf(false) }
    var confirmSubmission by rememberSaveable { mutableStateOf(false) }
    var confirmExit by rememberSaveable { mutableStateOf(false) }
    var confirmBrowser by rememberSaveable { mutableStateOf(false) }
    var confirmRefresh by rememberSaveable { mutableStateOf(false) }
    var confirmAdvance by rememberSaveable { mutableStateOf(false) }
    var confirmDiscardDraft by rememberSaveable { mutableStateOf(false) }
    var showIndex by rememberSaveable { mutableStateOf(false) }
    var focusedSlot by rememberSaveable { mutableStateOf<Int?>(null) }
    var openedInMoodle by rememberSaveable { mutableStateOf(false) }
    var refreshOnReturn by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val overview = current?.overview
    val attempt = current?.attempt
    val review = current?.review
    val scrollState = rememberScrollState()
    val busy = state.busy
    val pageLink = attempt?.page?.attemptUrl?.takeIf(String::isNotBlank)
    val openMoodle: () -> Unit = {
        val uri = Uri.parse(pageLink ?: overview?.moodleUrl.orEmpty())
        if (uri.scheme == "https") {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                openedInMoodle = attempt != null
            } catch (_: ActivityNotFoundException) { vm.browserUnavailable() }
        }
    }
    val close: () -> Unit = {
        leaving = true
        vm.closeQuiz()
        onBack()
    }
    val leave: () -> Unit = {
        if (!busy) {
            if (current?.hasUnsaved == true) confirmExit = true else close()
        }
    }

    LaunchedEffect(quiz, current == null, busy, leaving) {
        if (quiz != null && current == null && !busy && !leaving) vm.openQuiz(quiz)
    }
    LaunchedEffect(attempt?.page?.index) { if (focusedSlot == null) scrollState.scrollTo(0) }
    LifecycleResumeEffect(quiz) {
        if (openedInMoodle) {
            openedInMoodle = false
            refreshOnReturn = true
        }
        onPauseOrDispose { }
    }
    LaunchedEffect(refreshOnReturn, busy) {
        if (refreshOnReturn && !busy && attempt != null) {
            refreshOnReturn = false
            vm.refreshQuizAttempt()
        }
    }
    BackHandler(onBack = leave)

    ScreenFrame("Cuestionario de Moodle", leave) { padding ->
        PageColumn(Modifier.padding(padding), scrollState) {
            if (quiz == null) {
                InfoBox("Este cuestionario ya no está en tu agenda.")
                return@PageColumn
            }
            PageTitle(quiz.title)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { InfoBox(it, error = true) }
            state.notice?.let { InfoBox(it) }
            if (state.needsLogin) PrimaryButton("Continuar con Microsoft", onLogin, enabled = !state.signingIn)
            if (overview != null) {
                TextButton({ if (review == null && current?.changed == true) confirmBrowser = true else openMoodle() }, enabled = !busy) {
                    Text(if (pageLink == null) "Abrir cuestionario en Moodle" else "Continuar esta página en Moodle")
                }
            }
            if (attempt != null) {
                val page = attempt.page
                val hasExternal = page.questions.any { it.kind == "external" }
                val hasPending = page.questions.any { it.isPending(current.answers[it.slot].orEmpty()) }
                attempt.endTime?.let { Text("Cierre del intento ${Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).format(quizTime)}") }
                OutlinedButton({ showIndex = true; vm.loadQuizIndex() }, enabled = !busy) {
                    Text("Índice de preguntas")
                }
                if (review != null) {
                    val entries = review.index
                    InfoBox("Borrador de IA · ${entries.count { it.answered }} de ${entries.size} preguntas con respuesta. Revisa o edita cada respuesta antes de enviar.")
                } else if (!page.sequential) {
                    OutlinedButton(vm::prepareQuizDraft, enabled = !busy) { Text("Preparar cuestionario con IA") }
                }
                SectionLabel("Página ${page.index + 1}")
                page.questions.forEach { question -> key(question.slot) {
                    val requester = remember { BringIntoViewRequester() }
                    LaunchedEffect(focusedSlot) {
                        if (focusedSlot == question.slot) {
                            withFrameNanos { }
                            requester.bringIntoView()
                            focusedSlot = null
                        }
                    }
                    QuizQuestionCard(question, current.answers[question.slot].orEmpty(), current.explanations[question.slot],
                        question.answerable && !busy, { image -> QuizImageView(quiz, attempt, image, vm) },
                        Modifier.bringIntoViewRequester(requester)) { vm.setQuizAnswer(question.slot, it) }
                } }
                if (review == null && page.questions.any { it.canSuggest }) {
                    OutlinedButton(vm::suggestQuizAnswers, enabled = !busy) { Text("Sugerir respuestas con IA") }
                }
                if (review == null && current.changed) OutlinedButton({ vm.saveQuiz("save") }, enabled = !busy) { Text("Guardar respuestas") }
                if (page.previous != null) TextButton({ vm.saveQuiz("previous") }, enabled = !busy) { Text("Página anterior") }
                if (page.next != null) {
                    val label = if (review == null && current.changed) "Guardar y avanzar" else "Siguiente página"
                    PrimaryButton(label, {
                        if (page.sequential && hasPending) confirmAdvance = true else vm.saveQuiz("next")
                    }, enabled = !busy)
                }
                if (review != null || page.next == null) PrimaryButton("Revisar envío", { confirmSubmission = true }, enabled = !busy)
                if (review != null) TextButton({ confirmDiscardDraft = true }, enabled = !busy) { Text("Descartar borrador") }
                if (hasExternal || state.error != null || review != null) {
                    TextButton({ if (review == null && current.changed) confirmRefresh = true else vm.refreshQuizAttempt() }, enabled = !busy) {
                        Text(if (review == null) "Actualizar intento" else "Actualizar borrador desde Moodle")
                    }
                }
            } else {
                if (overview?.description?.isNotBlank() == true) Text(overview.description)
                overview?.notice?.takeIf(String::isNotBlank)?.let { InfoBox(it) }
                if (overview?.state == "finished") {
                    InfoBox("Intento enviado a Moodle.")
                    val grade = overview.grade
                    if (grade == null) Text("Moodle todavía no muestra la calificación.") else {
                        val number = remember { NumberFormat.getNumberInstance(Spanish) }
                        val scale = grade.maximum?.let { " de ${number.format(it)}" }.orEmpty()
                        Text("Nota en Moodle ${number.format(grade.value)}$scale", style = MaterialTheme.typography.titleLarge)
                    }
                }
                if (overview?.canResume == true) PrimaryButton("Reanudar intento", vm::startQuiz, enabled = !busy)
                if (overview?.canStart == true) PrimaryButton("Iniciar intento", vm::startQuiz, enabled = !busy)
                if (!state.needsLogin) OutlinedButton({ vm.openQuiz(quiz) }, enabled = !busy) { Text("Actualizar cuestionario") }
            }
        }
    }

    if (showIndex && attempt != null) {
        QuizIndexDialog(review?.index ?: current.index, attempt.page.sequential, state.error, busy,
            { showIndex = false }, vm::loadQuizIndex) { entry ->
            showIndex = false
            if (entry.page == attempt.page.index) focusedSlot = entry.slot
            else vm.saveQuiz("jump", onSaved = { focusedSlot = entry.slot }, targetPage = entry.page)
        }
    }
    if (confirmSubmission && attempt != null) {
        val pending = attempt.page.questions.any { it.isPending(current.answers[it.slot].orEmpty()) }
        val draftIndex = review?.index
        AlertDialog(onDismissRequest = { confirmSubmission = false }, title = { Text("¿Enviar el cuestionario?") },
            text = { Text(when {
                draftIndex != null -> "${draftIndex.count { it.answered }} de ${draftIndex.size} preguntas tienen respuesta. Al confirmar, Moodle registrará el intento con el borrador revisado."
                pending -> "Quedan respuestas pendientes en esta página. Moodle enviará el intento con las respuestas que ya hayas dado."
                else -> "Moodle registrará este intento con las respuestas guardadas y las de esta página."
            }) },
            confirmButton = { TextButton({ confirmSubmission = false; vm.saveQuiz("finish") }, enabled = !busy) { Text("Confirmar envío") } },
            dismissButton = { TextButton({ confirmSubmission = false }) { Text("Seguir revisando") } })
    }
    if (confirmAdvance && attempt != null) {
        AlertDialog(onDismissRequest = { confirmAdvance = false }, title = { Text("¿Avanzar con respuestas pendientes?") },
            text = { Text("Moodle aplica navegación secuencial en este intento. Al avanzar se guardarán tus respuestas y esta página quedará atrás.") },
            confirmButton = { TextButton({ confirmAdvance = false; vm.saveQuiz("next") }, enabled = !busy) { Text("Avanzar") } },
            dismissButton = { TextButton({ confirmAdvance = false }) { Text("Seguir aquí") } })
    }
    if (confirmDiscardDraft && review != null) {
        AlertDialog(onDismissRequest = { confirmDiscardDraft = false }, title = { Text("¿Descartar el borrador?") },
            text = { Text("Volverás a las respuestas que Moodle tiene guardadas.") },
            confirmButton = { TextButton({ confirmDiscardDraft = false; vm.discardQuizDraft() }) { Text("Descartar borrador") } },
            dismissButton = { TextButton({ confirmDiscardDraft = false }) { Text("Seguir revisando") } })
    }
    if (confirmExit && review != null) {
        AlertDialog(onDismissRequest = { confirmExit = false }, title = { Text("¿Salir del borrador?") },
            text = { Text("Se descartarán las respuestas de este borrador y podrás retomar el intento en Moodle.") },
            confirmButton = { TextButton({ confirmExit = false; close() }) { Text("Salir del borrador") } },
            dismissButton = { TextButton({ confirmExit = false }) { Text("Seguir revisando") } })
    } else if (confirmExit) {
        AlertDialog(onDismissRequest = { confirmExit = false }, title = { Text("¿Guardar antes de salir?") },
            text = { Text("Hay respuestas de esta página pendientes de guardar en Moodle.") },
            confirmButton = { TextButton({ confirmExit = false; vm.saveQuiz("save", close) }) { Text("Guardar y salir") } },
            dismissButton = { TextButton({ confirmExit = false; close() }) { Text("Descartar cambios") } })
    }
    if (confirmBrowser) {
        AlertDialog(onDismissRequest = { confirmBrowser = false }, title = { Text("Guardar antes de abrir Moodle") },
            text = { Text("Guarda las respuestas de esta página para seguir con ellas en el navegador.") },
            confirmButton = { TextButton({ confirmBrowser = false; vm.saveQuiz("save", openMoodle) }) { Text("Guardar y abrir Moodle") } },
            dismissButton = { TextButton({ confirmBrowser = false }) { Text("Seguir aquí") } })
    }
    if (confirmRefresh) {
        AlertDialog(onDismissRequest = { confirmRefresh = false }, title = { Text("Consultar respuestas guardadas") },
            text = { Text("Al actualizar se descartarán los cambios de esta página que todavía no estén guardados en Moodle.") },
            confirmButton = { TextButton({ confirmRefresh = false; vm.refreshQuizAttempt() }) { Text("Descartar y actualizar") } },
            dismissButton = { TextButton({ confirmRefresh = false }) { Text("Seguir aquí") } })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuizIndexDialog(entries: List<QuizIndexEntry>?, sequential: Boolean, error: String?, busy: Boolean,
                            close: () -> Unit, reload: () -> Unit, select: (QuizIndexEntry) -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("Índice de preguntas") }, text = {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (entries != null) {
                Text("${entries.size} preguntas · ${entries.count { it.answered }} con respuesta")
                if (sequential) Text("Moodle habilita las preguntas en orden.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    entries.forEach { entry ->
                        val response = if (entry.answered) "Con respuesta" else "Pendiente"
                        OutlinedButton({ select(entry) }, enabled = entry.available && !busy,
                            modifier = Modifier.testTag("quiz_index_slot_${entry.slot}").semantics {
                                contentDescription = "Pregunta ${entry.number}. $response"
                            }) { Text(if (entry.answered) "${entry.number} ✓" else entry.number) }
                    }
                }
            } else if (!busy) {
                Text(error ?: "El índice aún no está disponible.")
                TextButton(reload) { Text("Volver a cargar") }
            }
        }
    }, confirmButton = { TextButton(close) { Text("Cerrar índice") } })
}

@Composable
private fun QuizQuestionCard(question: QuizQuestion, values: List<String>, explanation: String?, enabled: Boolean,
                             imageContent: @Composable (QuizImage) -> Unit,
                             modifier: Modifier = Modifier,
                             onChange: (List<String>) -> Unit) {
    OutlinedCard(modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (question.kind != "description") SectionLabel("Pregunta ${question.number}")
            if (question.kind != "fill_blanks" && question.text.isNotBlank()) Text(question.text)
            question.images.forEach { imageContent(it) }
            if (question.notice.isNotBlank()) Text(question.notice, style = MaterialTheme.typography.bodySmall)
            when (question.kind) {
                "text", "essay" -> OutlinedTextField(values.firstOrNull().orEmpty(), { onChange(listOf(it.take(2_000))) },
                    modifier = Modifier.fillMaxWidth().testTag("quiz_text_${question.slot}"), label = { Text("Respuesta") },
                    maxLines = if (question.kind == "essay") 8 else 3, enabled = enabled)
                "matching", "numeric_unit" -> QuizSelections(question, values, enabled, onChange)
                "fill_blanks" -> QuizBlanks(question, values, enabled, onChange)
                "single", "multiple" -> {
                    val multiple = question.kind == "multiple"
                    question.options.forEach { option ->
                        val checked = option.id in values
                        val toggle = { onChange(if (multiple) { if (checked) values - option.id else values + option.id } else listOf(option.id)) }
                        Row(Modifier.fillMaxWidth().testTag("quiz_option_${question.slot}_${option.id}")
                            .clickable(enabled, role = if (multiple) Role.Checkbox else Role.RadioButton, onClick = toggle),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (multiple) Checkbox(checked, { toggle() }, enabled = enabled)
                            else RadioButton(checked, toggle, enabled = enabled)
                            Column {
                                Text(option.text)
                                option.images.forEach { imageContent(it) }
                            }
                        }
                    }
                    if (!multiple && values.isNotEmpty()) TextButton({ onChange(emptyList()) }, enabled = enabled) { Text("Borrar respuesta") }
                }
            }
            explanation?.let { InfoBox(it) }
        }
    }
}

@Composable
private fun QuizBlanks(question: QuizQuestion, values: List<String>, enabled: Boolean, onChange: (List<String>) -> Unit) {
    val answers = List(question.selectors.size) { index -> values.getOrElse(index) { "" } }
    fun change(index: Int, answer: String) = onChange(answers.toMutableList().apply { set(index, answer) })
    question.selectors.forEachIndexed { index, field ->
        question.fragments.getOrNull(index)?.takeIf(String::isNotBlank)?.let { Text(it) }
        val modifier = Modifier.fillMaxWidth().testTag("quiz_blank_${question.slot}_$index")
        if (field.options.isEmpty()) {
            OutlinedTextField(answers[index], { change(index, it.replace('\r', ' ').replace('\n', ' ').take(2_000)) },
                modifier = modifier, label = { Text(field.label) }, singleLine = true, enabled = enabled)
        } else {
            val selected = field.options.firstOrNull { it.id == answers[index] }?.text ?: "Elige una opción"
            if (enabled) ChoiceField(field.label, selected, listOf("Elige una opción") + field.options.map { it.text },
                { choice -> change(index, field.options.getOrNull(choice - 1)?.id.orEmpty()) }, modifier = modifier)
            else Text(selected)
        }
    }
    question.fragments.getOrNull(answers.size)?.takeIf(String::isNotBlank)?.let { Text(it) }
}

@Composable
private fun QuizSelections(question: QuizQuestion, values: List<String>, enabled: Boolean, onChange: (List<String>) -> Unit) {
    val offset = if (question.kind == "numeric_unit") 1 else 0
    val answers = List(question.selectors.size + offset) { values.getOrElse(it) { "" } }
    fun change(index: Int, answer: String) = onChange(answers.mapIndexed { i, previous -> if (i == index) answer else previous })
    if (offset == 1) {
        OutlinedTextField(answers[0], { change(0, it.take(2_000)) }, modifier = Modifier.fillMaxWidth(),
            label = { Text("Respuesta numérica") }, singleLine = true, enabled = enabled)
    }
    question.selectors.forEachIndexed { index, selector ->
        val position = index + offset
        val selected = selector.options.firstOrNull { it.id == answers[position] }?.text ?: "Elige una opción"
        Text(selector.label)
        if (enabled) {
            ChoiceField("Selección ${index + 1}", selected, listOf("Elige una opción") + selector.options.map { it.text },
                { choice -> change(position, selector.options.getOrNull(choice - 1)?.id.orEmpty()) },
                modifier = Modifier.testTag("quiz_selector_${question.slot}_$index"))
        } else Text(selected)
    }
}

@Composable
private fun QuizImageView(quiz: MoodleQuiz, attempt: QuizAttempt, image: QuizImage, vm: MoodleViewModel) {
    val result by produceState<Pair<Boolean, ImageBitmap?>>(false to null, attempt.id, attempt.page.index, image.id) {
        value = false to null
        val data = vm.loadQuizImage(quiz, attempt, image)
        val bitmap = data?.let { bytes ->
            withContext(Dispatchers.Default) {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                if (options.outWidth <= 0 || options.outHeight <= 0) return@withContext null
                options.inSampleSize = 1
                while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1_000) options.inSampleSize *= 2
                options.inJustDecodeBounds = false
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
            }
        }
        value = true to bitmap
    }
    val (loaded, bitmap) = result
    when {
        !loaded -> Text("Cargando imagen de Moodle…", style = MaterialTheme.typography.bodySmall)
        bitmap == null -> Text("Abre esta página en Moodle para ver la imagen.", style = MaterialTheme.typography.bodySmall)
        else -> Image(bitmap, image.caption.ifBlank { "Imagen de la pregunta" }, Modifier.fillMaxWidth().heightIn(max = 300.dp),
            contentScale = ContentScale.Fit)
    }
}
