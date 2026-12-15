package ec.edu.aulaclara.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ec.edu.aulaclara.data.remote.AcademicPreferences
import ec.edu.aulaclara.data.remote.ImportedMoodleCourse
import ec.edu.aulaclara.data.remote.MoodleCatalog
import ec.edu.aulaclara.data.remote.MoodleTask
import ec.edu.aulaclara.data.remote.TutorDocument
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val dueFormat = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Spanish)

private enum class OutputChoice(val label: String, val value: String) {
    REQUEST("Lo que pida en mi solicitud", "solicitado"),
    PDF("Documento PDF", "pdf"),
    WORD("Documento Word editable", "docx"),
}

@Composable
internal fun MoodleRoute(vm: MoodleViewModel, onLogin: () -> Unit, onBack: () -> Unit, onTask: (MoodleTask) -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val agenda by vm.agenda.collectAsStateWithLifecycle()
    val account = agenda.session?.institutionalId
    val catalog = remember(agenda.moodleCache) { MoodleCatalog.load(agenda.moodleCache) }
    var selecting by rememberSaveable(account) { mutableStateOf(false) }

    LaunchedEffect(account) {
        if (account != null) vm.syncIfStale()
    }

    BackHandler(selecting) { selecting = false }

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
            val courses = catalog.selectedCourses
            if (courses.isEmpty()) {
                InfoBox("Elige qué materias y tareas aparecerán en tu agenda de Moodle.")
            } else {
                Text("Materias importadas", style = MaterialTheme.typography.titleMedium)
                courses.forEach { Text(it.course.name) }
                val tasks = courses.flatMap { it.tasks }
                if (tasks.isEmpty()) InfoBox("Todavía no hay tareas seleccionadas.")
                PendingTasks(tasks, courses.associate { it.course.id to it.course.name }, onTask)
            }
        }
    }
}

@Composable
internal fun MoodleCourseScreen(selection: ImportedMoodleCourse?, onBack: () -> Unit, onTask: (MoodleTask) -> Unit) {
    ScreenFrame("Materia de Moodle", onBack) { padding ->
        PageColumn(Modifier.padding(padding)) {
            if (selection == null) {
                InfoBox("Esta materia ya no está en tu agenda.")
            } else {
                PageTitle(selection.course.name)
                if (selection.tasks.isEmpty()) InfoBox("Esta materia todavía no tiene tareas importadas.")
                PendingTasks(selection.tasks, emptyMap(), onTask)
            }
        }
    }
}

@Composable
internal fun MoodleTaskRoute(task: MoodleTask?, vm: MoodleViewModel, onLogin: () -> Unit, onBack: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val tutor = state.tutor?.takeIf { task != null && it.task.id == task.id && it.task.courseId == task.courseId }
    var leaving by remember { mutableStateOf(false) }
    LaunchedEffect(task?.id, task?.courseId, state.busy, tutor == null, leaving) {
        if (task != null && tutor == null && !state.busy && !leaving) vm.openTutor(task)
    }
    val close: () -> Unit = {
        leaving = true
        vm.closeTutor()
        onBack()
    }
    BackHandler { if (tutor?.preview != null) vm.closePreview() else close() }
    if (tutor != null) {
        TutorScreen(tutor, state, vm, close, onLogin)
    } else {
        PageColumn {
            TextButton(close) { Text("Volver a las tareas") }
            if (task != null) {
                PageTitle(task.title)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else InfoBox("Esta tarea ya no está en tu agenda.")
        }
    }
}

@Composable
private fun ImportEditor(catalog: MoodleCatalog, busy: Boolean, confirm: (Set<Long>, Set<Long>) -> Unit) {
    var courses by rememberSaveable { mutableStateOf(catalog.importedCourses.toList()) }
    var tasks by rememberSaveable { mutableStateOf(catalog.importedTasks.toList()) }
    var expandedCourse by rememberSaveable { mutableStateOf<Long?>(null) }
    val tasksByCourse = remember(catalog) { catalog.tasks.groupBy { it.courseId } }
    catalog.courses.forEach { course ->
        val courseTasks = tasksByCourse[course.id].orEmpty()
        val ids = courseTasks.mapTo(mutableSetOf()) { it.id }
        val selected = ids.count { it in tasks }
        val expanded = expandedCourse == course.id
        OutlinedCard(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(course.id in courses, { enabled ->
                    courses = if (enabled) courses + course.id else courses - course.id
                    if (!enabled) tasks = tasks - ids
                }, modifier = Modifier.testTag("moodle_course_${course.id}")
                    .semantics { contentDescription = "Importar ${course.name}" })
                CourseDisclosure(course.name, "$selected de ${courseTasks.size} tareas seleccionadas", expanded,
                    Modifier.weight(1f).testTag("moodle_expand_${course.id}")) {
                    expandedCourse = if (expanded) null else course.id
                }
            }
            if (expanded) {
                Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp)) {
                    if (courseTasks.isEmpty()) {
                        Text("Esta materia no tiene tareas disponibles.", modifier = Modifier.padding(8.dp))
                    } else {
                        val allSelected = selected == ids.size
                        TextButton({
                            if (allSelected) {
                                tasks = tasks - ids
                            } else {
                                if (course.id !in courses) courses = courses + course.id
                                tasks = (tasks.toSet() + ids).toList()
                            }
                        }) { Text(if (allSelected) "Quitar todas las tareas" else "Seleccionar todas las tareas") }
                        courseTasks.forEach { task ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(task.id in tasks, { enabled ->
                                    if (enabled && course.id !in courses) courses = courses + course.id
                                    tasks = if (enabled) tasks + task.id else tasks - task.id
                                }, modifier = Modifier.testTag("moodle_import_task_${task.id}")
                                    .semantics { contentDescription = "Importar ${task.title}" })
                                Column {
                                    Text(task.title)
                                    Text(formatDue(task), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    PrimaryButton("Confirmar importación", { confirm(courses.toSet(), tasks.toSet()) }, enabled = !busy)
}

@Composable
private fun CourseDisclosure(title: String, summary: String, expanded: Boolean, modifier: Modifier = Modifier,
                             onToggle: () -> Unit) {
    Row(modifier.clickable(role = Role.Button, onClick = onToggle)
        .semantics { stateDescription = if (expanded) "Desplegada" else "Plegada" }
        .padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(AulaIcons.ChevronRight, null, Modifier.rotate(if (expanded) 90f else 0f))
    }
}

@Composable
private fun PendingTasks(tasks: List<MoodleTask>, courses: Map<Long, String>, open: (MoodleTask) -> Unit) {
    val now = OffsetDateTime.now()
    val pending = tasks.filter { it.pending }.sortedWith(compareBy(nullsLast(), MoodleTask::due))
    val upcoming = pending.filter { it.due?.let { due -> !due.isBefore(now) && due.isBefore(now.plusDays(7)) } == true }
    val overdue = pending.filter { it.due?.isBefore(now) == true }
    TaskSection("Próximas a vencer", upcoming, courses, open)
    if (courses.isEmpty()) TaskSection("Vencidas", overdue, courses, open) else OverdueCourses(overdue, courses, open)
    TaskSection("Otras pendientes", pending - upcoming.toSet() - overdue.toSet(), courses, open)
    TaskSection("Estado por confirmar", tasks.filter { it.status == "unknown" }, courses, open)
    TaskSection("Entregadas", tasks.filter { it.status == "submitted" }, courses, open)
}

@Composable
private fun TaskSection(title: String, tasks: List<MoodleTask>, courses: Map<Long, String>,
                        open: (MoodleTask) -> Unit) {
    if (tasks.isEmpty()) return
    Text(title, style = MaterialTheme.typography.titleMedium)
    tasks.forEach { task -> MoodleTaskCard(task, courses[task.courseId], open) }
}

@Composable
private fun OverdueCourses(tasks: List<MoodleTask>, courses: Map<Long, String>, open: (MoodleTask) -> Unit) {
    if (tasks.isEmpty()) return
    var expandedCourse by rememberSaveable { mutableStateOf<Long?>(null) }
    Text("Vencidas", style = MaterialTheme.typography.titleMedium)
    tasks.groupBy { it.courseId }.forEach { (courseId, courseTasks) ->
        val expanded = expandedCourse == courseId
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val summary = if (courseTasks.size == 1) "1 tarea vencida" else "${courseTasks.size} tareas vencidas"
                CourseDisclosure(courses[courseId] ?: "Materia de Moodle", summary, expanded,
                    Modifier.fillMaxWidth().testTag("moodle_overdue_$courseId")) {
                    expandedCourse = if (expanded) null else courseId
                }
                if (expanded) Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    courseTasks.forEach { MoodleTaskCard(it, null, open) }
                }
            }
        }
    }
}

@Composable
internal fun MoodleTaskCard(task: MoodleTask, courseName: String?, open: (MoodleTask) -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth().testTag("moodle_task_${task.id}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(task.title, style = MaterialTheme.typography.titleMedium)
            courseName?.let { Text("$it · Moodle") }
            Text(formatDue(task))
            val status = when (task.status) {
                "draft" -> "Borrador en Moodle"
                "untracked" -> "Entrega fuera de Moodle"
                "submitted" -> "Entregada"
                "unknown" -> "Estado por confirmar"
                else -> if (task.due?.isBefore(OffsetDateTime.now()) == true) "Vencida" else "Pendiente"
            }
            Text(status, style = MaterialTheme.typography.labelMedium)
            TextButton({ open(task) }, modifier = Modifier.testTag("open_moodle_task_${task.id}")) { Text("Abrir tutor IA") }
        }
    }
}

private fun formatDue(task: MoodleTask) =
    task.due?.atZoneSameInstant(ZoneId.systemDefault())?.format(dueFormat) ?: "Sin fecha de entrega"

@Composable
private fun TutorScreen(tutor: TutorUi, state: MoodleUiState, vm: MoodleViewModel, onBack: () -> Unit, onLogin: () -> Unit) {
    val agenda by vm.agenda.collectAsStateWithLifecycle()
    val owner = agenda.session?.institutionalId
    var profile by remember(owner) { mutableStateOf(owner?.let(vm::academicProfile)) }
    var editingProfile by rememberSaveable(owner) { mutableStateOf(false) }
    var generateAfterProfile by rememberSaveable(owner) { mutableStateOf(false) }
    var formatIndex by rememberSaveable(tutor.task.id) { mutableStateOf(0) }
    val format = OutputChoice.entries[formatIndex]
    var request by rememberSaveable(tutor.task.id) { mutableStateOf("") }
    var descriptionOpen by rememberSaveable(tutor.task.id) { mutableStateOf(false) }
    val status = tutor.quota
    val allowed = status != null && (status.used || status.remaining > 0) && !state.busy
    PageColumn {
        TextButton(onBack) { Text("Volver a las tareas") }
        PageTitle("Asistente de IA", tutor.task.title)
        Text(formatDue(tutor.task))
        if (tutor.description.isNotBlank()) OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 14.dp)) {
                CourseDisclosure("Consigna de Moodle", "Instrucciones de la tarea", descriptionOpen,
                    Modifier.fillMaxWidth()) { descriptionOpen = !descriptionOpen }
                if (descriptionOpen) SelectionContainer { Text(tutor.description, Modifier.padding(bottom = 14.dp)) }
            }
        }
        if (state.needsLogin) PrimaryButton("Continuar con Microsoft", onLogin, enabled = !state.signingIn)
        else if (status == null && !state.busy) OutlinedButton({ vm.openTutor(tutor.task) }) { Text("Volver a cargar la tarea") }
        status?.let {
            Text("Cupos restantes de tareas: ${it.remaining} de ${it.taskLimit}")
        }
        InfoBox("El primer mensaje de una tarea usa un cupo. Puedes seguir trabajando la misma tarea con el tutor.")
        if (tutor.attachments.isNotEmpty() || tutor.moodleUrl != null) AttachmentPanel(tutor, state.busy, vm)
        ReferencePanel(tutor, state.busy || status == null, vm)
        profile?.let { Text("Perfil académico · ${it.studies}", style = MaterialTheme.typography.bodyMedium) }
        if (owner != null) TextButton({
            generateAfterProfile = false
            editingProfile = true
        }, enabled = !state.busy) {
            Text(if (profile == null) "Configurar perfil académico" else "Editar perfil académico")
        }
        OutlinedTextField(request, { request = it.take(4_000) }, label = { Text("¿Qué necesitas para esta tarea?") },
            supportingText = { Text("Indica el trabajo, los requisitos y el formato que quieras usar.") },
            enabled = allowed, modifier = Modifier.fillMaxWidth(), maxLines = 6)
        ChoiceField("Formato de entrega", format.label, OutputChoice.entries.map { it.label }, { formatIndex = it })
        OutlinedButton({ vm.tutorAnswer("orientar", request) }, enabled = allowed) {
            Text("Explicar la tarea")
        }
        Button({
            if (owner != null && profile == null) {
                generateAfterProfile = true
                editingProfile = true
            } else vm.tutorAnswer("generar", request, format.value)
        }, enabled = allowed, modifier = Modifier.fillMaxWidth()) {
            Text("Generar entrega")
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.notice?.let { InfoBox(it) }
        state.error?.let { InfoBox(it, error = true) }
        tutor.document?.let { DocumentPanel(it, state.busy, vm) }
        SelectionContainer {
            if (tutor.answer.isNotEmpty() && tutor.answer != tutor.document?.body) Text(tutor.answer)
        }
    }
    if (owner != null && editingProfile) {
        AcademicProfileDialog(profile, generateAfterProfile, onDismiss = { editingProfile = false }) { updated ->
            vm.saveAcademicProfile(owner, updated)
            profile = updated
            editingProfile = false
            if (generateAfterProfile) vm.tutorAnswer("generar", request, format.value)
            generateAfterProfile = false
        }
    }
    val document = tutor.document
    val preview = tutor.pdfPreview
    if (document?.isPdf == true && preview != null) {
        TutorPdfPreview(document.fileName, preview, vm::closePdf)
    }
    tutor.deliveryReview?.let { review ->
        AlertDialog(onDismissRequest = vm::closeDeliveryReview,
            title = { Text("Confirmar entrega en Moodle") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Se enviará ${review.document.fileName} a Moodle para calificación.")
                    review.declaration?.let { Text(it.text) }
                }
            },
            confirmButton = { TextButton(vm::confirmDelivery) { Text(if (review.declaration == null) "Confirmar envío" else "Aceptar y enviar") } },
            dismissButton = { TextButton(vm::closeDeliveryReview) { Text("Volver a revisar") } })
    }
}

@Composable
private fun ReferencePanel(tutor: TutorUi, busy: Boolean, vm: MoodleViewModel) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        vm.addReferences(files, context.contentResolver)
    }
    var expanded by rememberSaveable(tutor.task.id) { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Documentos de referencia", style = MaterialTheme.typography.titleMedium)
        Text("Añade ejemplos para esta tarea. Aula Clara guarda el texto legible para que la IA pueda consultarlo.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton({ picker.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Añadir documentos") }
        tutor.references.forEach { reference ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    CourseDisclosure(reference.name, "Ejemplo para esta tarea", expanded == reference.id,
                        Modifier.fillMaxWidth()) { expanded = if (expanded == reference.id) null else reference.id }
                    if (expanded == reference.id) SelectionContainer { Text(reference.excerpt) }
                    TextButton({ vm.removeReference(reference) }, enabled = !busy) { Text("Quitar referencia") }
                }
            }
        }
    }
}

@Composable
private fun DocumentPanel(document: TutorDocument, busy: Boolean, vm: MoodleViewModel) {
    val context = LocalContext.current
    val contract = remember(document.mimeType) { ActivityResultContracts.CreateDocument(document.mimeType) }
    val save = rememberLauncherForActivityResult(contract) { uri ->
        if (uri != null) vm.saveDocument(document, uri, context.contentResolver)
    }
    var expanded by rememberSaveable(document.id) { mutableStateOf(!document.isPdf) }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val status = when (document.status) {
                "submitted" -> "Entregada en Moodle"
                "pending", "sending" -> "Envío pendiente de confirmación"
                else -> "Archivo guardado en Aula Clara"
            }
            Text("Entrega generada", style = MaterialTheme.typography.titleMedium)
            Text(document.fileName)
            Text(status, style = MaterialTheme.typography.bodySmall)
            if (document.notice.isNotBlank()) InfoBox(document.notice)
            if (document.isPdf) PrimaryButton("Abrir PDF", { vm.openPdf(document) }, enabled = !busy)
            OutlinedButton({ save.launch(document.fileName) }, enabled = !busy) { Text("Guardar una copia") }
            TextButton({ expanded = !expanded }) { Text(if (expanded) "Ocultar texto" else "Leer texto de la entrega") }
            if (expanded) SelectionContainer { Text(document.body) }
            if (document.status != "submitted") {
                SecondaryButton(if (document.status == "pending" || document.status == "sending") "Revisar envío" else "Preparar envío a Moodle",
                    { vm.reviewDelivery(document) }, enabled = !busy)
            }
        }
    }
}

@Composable
private fun AttachmentPanel(tutor: TutorUi, busy: Boolean, vm: MoodleViewModel) {
    val context = LocalContext.current
    var pendingDownload by rememberSaveable(tutor.task.id) { mutableStateOf<String?>(null) }
    var pendingEntry by rememberSaveable(tutor.task.id) { mutableStateOf<String?>(null) }
    val document = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val file = tutor.attachments.find { it.id == pendingDownload }
        val entry = tutor.preview?.entries?.find { pendingEntry != null && it.id == pendingEntry }
        if (uri != null && file != null && (pendingEntry == null || entry != null)) {
            vm.saveAttachment(file, entry, uri, context.contentResolver)
        }
        pendingDownload = null
        pendingEntry = null
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (tutor.attachments.isNotEmpty()) Text("Archivos de Moodle", style = MaterialTheme.typography.titleMedium)
        tutor.attachments.forEach { file ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(file.name, style = MaterialTheme.typography.titleSmall)
                    TextButton({ pendingDownload = file.id; pendingEntry = null; document.launch(file.name) }, enabled = !busy) {
                        Text(if (file.isZip) "Descargar ZIP" else "Descargar archivo")
                    }
                    if (file.isZip) TextButton({ vm.openArchive(file) }, enabled = !busy) { Text("Ver contenido del ZIP") }
                }
            }
        }
        tutor.moodleUrl?.let { url ->
            TextButton({
                val uri = Uri.parse(url)
                if (uri.scheme == "https") {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    } catch (_: ActivityNotFoundException) {
                        vm.browserUnavailable()
                    }
                }
            }) { Text("Abrir tarea en Moodle") }
        }
        tutor.preview?.let { preview ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(preview.file.name, style = MaterialTheme.typography.titleSmall)
                    TextButton(vm::closePreview) { Text("Cerrar contenido") }
                    if (preview.entries.isEmpty()) Text("El ZIP no contiene archivos que se puedan mostrar aquí.")
                    preview.entries.forEach { entry ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(entry.name, style = MaterialTheme.typography.titleSmall)
                            if (entry.excerpt.isNotBlank()) SelectionContainer { Text(entry.excerpt) }
                            if (entry.id != null) TextButton({
                                pendingDownload = preview.file.id
                                pendingEntry = entry.id
                                document.launch(entry.fileName)
                            }, enabled = !busy) { Text("Guardar archivo extraído") }
                        }
                    }
                }
            }
        }
    }
}
