package ec.edu.aulaclara.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ec.edu.aulaclara.data.remote.MoodleCatalog
import ec.edu.aulaclara.data.remote.MoodleTask
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val dueFormat = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Spanish)
private val actionableStatuses = setOf("pending", "draft", "untracked")

@Composable
internal fun MoodleRoute(vm: MoodleViewModel, onLogin: () -> Unit, onBack: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val agenda by vm.agenda.collectAsStateWithLifecycle()
    val account = agenda.session?.institutionalId
    val catalog = remember(agenda.moodleCache) { MoodleCatalog.load(agenda.moodleCache) }
    var selecting by remember(account) { mutableStateOf(false) }

    LaunchedEffect(account) {
        if (account != null) vm.syncIfStale()
    }

    val tutor = state.tutor
    BackHandler(tutor != null || selecting) {
        if (tutor != null) vm.closeTutor() else selecting = false
    }
    if (tutor != null) {
        TutorScreen(tutor, state, vm::tutorAnswer, vm::closeTutor)
        return
    }

    PageColumn {
        TextButton({ if (selecting) selecting = false else onBack() }) {
            Text(if (selecting) "Volver a Moodle" else "Volver a la agenda")
        }
        PageTitle(if (selecting) "Importar desde Moodle" else "Moodle",
            if (selecting) "Elige las materias y tareas que quieres incorporar." else "Materias y próximas entregas")
        if (account == null || state.needsLogin) {
            PrimaryButton("Continuar con Microsoft", onLogin, enabled = !state.signingIn)
        } else {
            OutlinedButton(vm::sync, enabled = !state.busy) { Text("Actualizar Moodle") }
        }
        if (state.busy || state.signingIn) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { InfoBox(it, error = true) }
        if (catalog == null) return@PageColumn
        if (catalog.incomplete) InfoBox("Moodle devolvió datos parciales. Se conservan las tareas ya importadas.")
        if (selecting) {
            ImportEditor(catalog, state.busy) { courses, tasks ->
                vm.saveSelection(courses, tasks)
                selecting = false
            }
        } else {
            PrimaryButton("Elegir materias y tareas", { selecting = true }, enabled = !state.busy)
            if (catalog.importedCourses.isEmpty()) {
                InfoBox("Elige qué materias y tareas aparecerán en tu agenda de Moodle.")
            } else {
                Text("Materias importadas", style = MaterialTheme.typography.titleMedium)
                val courses = catalog.courses.filter { it.id in catalog.importedCourses }
                courses.forEach { Text(it.name) }
                if (catalog.importedTasks.isEmpty()) InfoBox("Todavía no hay tareas seleccionadas.")
                val tasks = catalog.tasks.filter { it.id in catalog.importedTasks && it.courseId in catalog.importedCourses }
                PendingTasks(tasks, courses.associate { it.id to it.name }, state.busy, vm::openTutor)
            }
        }
    }
}

@Composable
private fun ImportEditor(catalog: MoodleCatalog, busy: Boolean, confirm: (Set<Long>, Set<Long>) -> Unit) {
    var courses by remember { mutableStateOf(catalog.importedCourses) }
    var tasks by remember { mutableStateOf(catalog.importedTasks) }
    catalog.courses.forEach { course ->
        val courseTasks = catalog.tasks.filter { it.courseId == course.id }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(course.id in courses, { enabled ->
                val ids = courseTasks.map { it.id }.toSet()
                courses = if (enabled) courses + course.id else courses - course.id
                tasks = if (enabled) tasks + ids else tasks - ids
            }, modifier = Modifier.testTag("moodle_course_${course.id}"))
            Text(course.name, style = MaterialTheme.typography.titleMedium)
        }
        if (course.id in courses) {
            courseTasks.forEach { task ->
                Row(Modifier.padding(start = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(task.id in tasks, { enabled -> tasks = if (enabled) tasks + task.id else tasks - task.id })
                    Column {
                        Text(task.title)
                        Text(task.due?.atZoneSameInstant(ZoneId.systemDefault())?.format(dueFormat) ?: "Sin fecha de entrega",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    PrimaryButton("Confirmar importación", { confirm(courses, tasks) }, enabled = !busy)
}

@Composable
private fun PendingTasks(tasks: List<MoodleTask>, courses: Map<Long, String>, busy: Boolean, open: (MoodleTask) -> Unit) {
    val now = OffsetDateTime.now()
    val pending = tasks.filter { it.status in actionableStatuses }.sortedWith(compareBy(nullsLast(), MoodleTask::due))
    val upcoming = pending.filter { it.due?.let { due -> !due.isBefore(now) && due.isBefore(now.plusDays(7)) } == true }
    val overdue = pending.filter { it.due?.isBefore(now) == true }
    TaskSection("Próximas a vencer", upcoming, courses, busy, open)
    TaskSection("Vencidas", overdue, courses, busy, open)
    TaskSection("Otras pendientes", pending - upcoming.toSet() - overdue.toSet(), courses, busy, open)
    TaskSection("Estado por confirmar", tasks.filter { it.status == "unknown" }, courses, busy, open)
    TaskSection("Entregadas", tasks.filter { it.status == "submitted" }, courses, busy, open)
}

@Composable
private fun TaskSection(title: String, tasks: List<MoodleTask>, courses: Map<Long, String>,
                        busy: Boolean, open: (MoodleTask) -> Unit) {
    if (tasks.isEmpty()) return
    Text(title, style = MaterialTheme.typography.titleMedium)
    tasks.forEach { task ->
        OutlinedCard(Modifier.fillMaxWidth().testTag("moodle_task_${task.id}")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(task.title, style = MaterialTheme.typography.titleMedium)
                courses[task.courseId]?.let { Text(it) }
                Text(task.due?.atZoneSameInstant(ZoneId.systemDefault())?.format(dueFormat) ?: "Sin fecha de entrega")
                if (task.status == "draft") Text("Borrador en Moodle", style = MaterialTheme.typography.labelMedium)
                if (task.status == "untracked") Text("Entrega fuera de Moodle", style = MaterialTheme.typography.labelMedium)
                TextButton({ open(task) }, enabled = !busy) { Text("Abrir tutor IA") }
            }
        }
    }
}

@Composable
private fun TutorScreen(tutor: TutorUi, state: MoodleUiState, submit: (String, String) -> Unit, back: () -> Unit) {
    var request by remember(tutor.task.id) { mutableStateOf("") }
    val status = tutor.quota
    val allowed = status != null && status.messagesLeft > 0 && (status.used || status.remaining > 0) && !state.busy
    PageColumn {
        TextButton(back) { Text("Volver a las tareas") }
        PageTitle("Tutor de IA", tutor.task.title)
        status?.let {
            Text("Cupos restantes en tu cuenta: ${it.remaining} de 3")
            Text("Mensajes disponibles en esta tarea: ${it.messagesLeft}")
        }
        InfoBox("El tutor trabaja con la consigna de Moodle. El primer mensaje de una tarea usa un cupo.")
        SelectionContainer {
            if (tutor.answer.isNotEmpty()) Text(tutor.answer)
        }
        OutlinedTextField(request, { request = it.take(600) }, label = { Text("Pregunta sobre esta consigna") },
            enabled = allowed, modifier = Modifier.fillMaxWidth(), maxLines = 4)
        OutlinedButton({ submit("orientar", request); request = "" }, enabled = allowed) {
            Text("Pedir orientación")
        }
        Button({ submit("borrador", request); request = "" }, enabled = allowed, modifier = Modifier.fillMaxWidth()) {
            Text("Generar borrador")
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { InfoBox(it, error = true) }
    }
}
