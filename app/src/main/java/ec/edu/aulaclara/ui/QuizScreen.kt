package ec.edu.aulaclara.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ec.edu.aulaclara.data.remote.MoodleQuiz
import ec.edu.aulaclara.data.remote.QuizQuestion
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
    val context = LocalContext.current
    val overview = current?.overview
    val attempt = current?.attempt
    val busy = state.busy
    val close: () -> Unit = {
        leaving = true
        vm.closeQuiz()
        onBack()
    }
    val leave: () -> Unit = {
        if (!busy) {
            if (current?.changed == true) confirmExit = true else close()
        }
    }

    LaunchedEffect(quiz, current == null, busy, leaving) {
        if (quiz != null && current == null && !busy && !leaving) vm.openQuiz(quiz)
    }
    BackHandler(onBack = leave)

    ScreenFrame("Cuestionario de Moodle", leave) { padding ->
        PageColumn(Modifier.padding(padding)) {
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
                TextButton({
                    val uri = Uri.parse(overview.moodleUrl)
                    if (uri.scheme == "https") {
                        try { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                        catch (_: ActivityNotFoundException) { vm.browserUnavailable() }
                    }
                }) { Text("Abrir cuestionario en Moodle") }
            }
            if (attempt != null) {
                val page = attempt.page
                attempt.endTime?.let { Text("Cierre del intento ${Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).format(quizTime)}") }
                SectionLabel("Página ${page.index + 1}")
                page.questions.forEach { question -> key(question.slot) {
                    QuizQuestionCard(question, current.answers[question.slot].orEmpty(), current.explanations[question.slot],
                        page.editable && !busy) { vm.setQuizAnswer(question.slot, it) }
                } }
                if (page.editable) {
                    OutlinedButton(vm::suggestQuizAnswers, enabled = !busy) { Text("Sugerir respuestas con IA") }
                    OutlinedButton({ vm.saveQuiz("save") }, enabled = !busy) { Text("Guardar respuestas") }
                    if (page.previous != null) TextButton({ vm.saveQuiz("previous") }, enabled = !busy) { Text("Página anterior") }
                    if (page.next != null) PrimaryButton("Guardar y avanzar", { vm.saveQuiz("next") }, enabled = !busy)
                    else PrimaryButton("Revisar envío", { confirmSubmission = true }, enabled = !busy)
                } else InfoBox("Esta página incluye preguntas que se responden en el navegador de Moodle.")
                if (state.error != null) TextButton({ vm.openQuiz(quiz) }, enabled = !busy) { Text("Consultar estado del intento") }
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

    if (confirmSubmission && attempt != null) {
        AlertDialog(onDismissRequest = { confirmSubmission = false }, title = { Text("¿Enviar el cuestionario?") },
            text = { Text("Moodle registrará este intento con las respuestas guardadas y las de esta página.") },
            confirmButton = { TextButton({ confirmSubmission = false; vm.saveQuiz("finish") }, enabled = !busy) { Text("Confirmar envío") } },
            dismissButton = { TextButton({ confirmSubmission = false }) { Text("Seguir revisando") } })
    }
    if (confirmExit) {
        AlertDialog(onDismissRequest = { confirmExit = false }, title = { Text("¿Guardar antes de salir?") },
            text = { Text("Hay respuestas de esta página pendientes de guardar en Moodle.") },
            confirmButton = { TextButton({ confirmExit = false; vm.saveQuiz("save", close) }) { Text("Guardar y salir") } },
            dismissButton = { TextButton({ confirmExit = false; close() }) { Text("Descartar cambios") } })
    }
}

@Composable
private fun QuizQuestionCard(question: QuizQuestion, values: List<String>, explanation: String?, enabled: Boolean,
                             onChange: (List<String>) -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (question.kind != "description") SectionLabel("Pregunta ${question.number}")
            Text(question.text)
            when (question.kind) {
                "text" -> OutlinedTextField(values.firstOrNull().orEmpty(), { onChange(listOf(it.take(2_000))) },
                    modifier = Modifier.fillMaxWidth().testTag("quiz_text_${question.slot}"), label = { Text("Respuesta") }, enabled = enabled)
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
                            Text(option.text)
                        }
                    }
                    if (!multiple && values.isNotEmpty()) TextButton({ onChange(emptyList()) }, enabled = enabled) { Text("Borrar respuesta") }
                }
            }
            explanation?.let { InfoBox(it) }
        }
    }
}
