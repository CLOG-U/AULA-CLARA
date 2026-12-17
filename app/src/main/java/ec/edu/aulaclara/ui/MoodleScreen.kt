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
import androidx.compose.material3.Surface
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
import ec.edu.aulaclara.data.remote.MoodleActivity
import ec.edu.aulaclara.data.remote.MoodleCatalog
import ec.edu.aulaclara.data.remote.MoodleQuiz
import ec.edu.aulaclara.data.remote.MoodleTask
import ec.edu.aulaclara.data.remote.TutorDocument
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val dueFormat = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Spanish)

@Composable
internal fun MoodleRoute(vm: MoodleViewModel, onLogin: () -> Unit, onBack: () -> Unit, onTask: (MoodleTask) -> Unit,
                         onQuiz: (MoodleQuiz) -> Unit) {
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
            if (selecting) "Elige las materias que quieres seguir. Sus tareas se actualizan desde Moodle." else "Materias y próximas entregas")
        if (account == null || state.needsLogin) {
            PrimaryButton("Continuar con Microsoft", onLogin, enabled = !state.signingIn)
        } else {
            OutlinedButton(vm::sync, enabled = !state.busy) { Text("Actualizar Moodle") }
        }
        if (state.busy || state.signingIn) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { InfoBox(it, error = true) }
        if (catalog == null) return@PageColumn
        if (catalog.incomplete) InfoBox("Moodle devolvió datos parciales. Se conservan las últimas tareas sincronizadas.")
        if (catalog.incompleteQuizzes) InfoBox("Moodle no devolvió todos los cuestionarios de tus materias.")
        if (selecting) {
            ImportEditor(catalog, state.busy) { courses ->
                vm.saveSelection(courses)
                selecting = false
            }
        } else {
            PrimaryButton("Elegir materias", { selecting = true }, enabled = !state.busy)
            val courses = catalog.selectedCourses
            if (courses.isEmpty()) {
                InfoBox("Elige las materias que quieres ver en tu Agenda.")
            } else {
                Text("Materias importadas", style = MaterialTheme.typography.titleMedium)
                courses.forEach { Text(it.course.name) }
                val activities = courses.flatMap { it.activities }
                if (activities.isEmpty()) InfoBox("Moodle todavía no muestra actividades en estas materias.")
                PendingActivities(activities, courses.associate { it.course.id to it.course.name }, onTask, onQuiz)
            }
        }
    }
}

@Composable
internal fun MoodleCourseScreen(selection: ImportedMoodleCourse?, state: MoodleUiState, onRefresh: () -> Unit,
                                onBack: () -> Unit, onTask: (MoodleTask) -> Unit, onQuiz: (MoodleQuiz) -> Unit) {
    ScreenFrame("Materia de Moodle", onBack) { padding ->
        PageColumn(Modifier.padding(padding)) {
            if (selection != null) PageTitle(selection.course.name)
            OutlinedButton(onRefresh, enabled = !state.busy) { Text("Actualizar Moodle") }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { InfoBox(it, error = true) }
            if (selection == null) {
                InfoBox("Esta materia ya no está en tu agenda.")
            } else {
                if (selection.activities.isEmpty()) InfoBox("Moodle todavía no muestra actividades en esta materia.")
                PendingActivities(selection.activities, emptyMap(), onTask, onQuiz)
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
private fun ImportEditor(catalog: MoodleCatalog, busy: Boolean, confirm: (Set<Long>) -> Unit) {
    var courses by rememberSaveable { mutableStateOf(catalog.importedCourses.toList()) }
    catalog.courses.forEach { course ->
        OutlinedCard(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(course.id in courses, { enabled ->
                    courses = if (enabled) courses + course.id else courses - course.id
                }, enabled = !busy, modifier = Modifier.testTag("moodle_course_${course.id}")
                    .semantics { contentDescription = "Importar ${course.name}" })
                Text(course.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
    PrimaryButton("Confirmar importación", { confirm(courses.toSet()) }, enabled = !busy)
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
private fun PendingActivities(activities: List<MoodleActivity>, courses: Map<Long, String>,
                              onTask: (MoodleTask) -> Unit, onQuiz: (MoodleQuiz) -> Unit) {
    val card: @Composable (MoodleActivity, String?) -> Unit = { activity, name -> MoodleActivityCard(activity, name, onTask, onQuiz) }
    val now = OffsetDateTime.now()
    val pending = activities.filter { it.pending }.sortedWith(compareBy(nullsLast(), MoodleActivity::due))
    val upcoming = pending.filter { it.due?.let { due -> !due.isBefore(now) && due.isBefore(now.plusDays(7)) } == true }
    val overdue = pending.filter { it.due?.isBefore(now) == true }
    ActivitySection("Próximas a vencer", upcoming, courses, card)
    if (courses.isEmpty()) ActivitySection("Vencidas", overdue, courses, card) else OverdueCourses(overdue, courses, card)
    ActivitySection("Otras pendientes", pending - upcoming.toSet() - overdue.toSet(), courses, card)
    ActivitySection("Estado por confirmar", activities.filter { it.status == "unknown" }, courses, card)
    ActivitySection("Entregadas", activities.filter { it.status == "submitted" }, courses, card)
}

@Composable
private fun ActivitySection(title: String, activities: List<MoodleActivity>, courses: Map<Long, String>,
                            card: @Composable (MoodleActivity, String?) -> Unit) {
    if (activities.isEmpty()) return
    Text(title, style = MaterialTheme.typography.titleMedium)
    activities.forEach { activity -> card(activity, courses[activity.courseId]) }
}

@Composable
private fun OverdueCourses(activities: List<MoodleActivity>, courses: Map<Long, String>,
                           card: @Composable (MoodleActivity, String?) -> Unit) {
    if (activities.isEmpty()) return
    var expandedCourse by rememberSaveable { mutableStateOf<Long?>(null) }
    Text("Vencidas", style = MaterialTheme.typography.titleMedium)
    activities.groupBy { it.courseId }.forEach { (courseId, overdue) ->
        val expanded = expandedCourse == courseId
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val summary = if (overdue.size == 1) "1 actividad vencida" else "${overdue.size} actividades vencidas"
                CourseDisclosure(courses[courseId] ?: "Materia de Moodle", summary, expanded,
                    Modifier.fillMaxWidth().testTag("moodle_overdue_$courseId")) {
                    expandedCourse = if (expanded) null else courseId
                }
                if (expanded) Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    overdue.forEach { card(it, null) }
                }
            }
        }
    }
}

@Composable
internal fun MoodleActivityCard(activity: MoodleActivity, courseName: String?, onTask: (MoodleTask) -> Unit,
                                onQuiz: (MoodleQuiz) -> Unit) {
    when (activity) {
        is MoodleTask -> MoodleTaskCard(activity, courseName, onTask)
        is MoodleQuiz -> MoodleQuizCard(activity, courseName, onQuiz)
    }
}

@Composable
private fun MoodleQuizCard(quiz: MoodleQuiz, courseName: String?, open: (MoodleQuiz) -> Unit) {
    OutlinedCard({ open(quiz) }, Modifier.fillMaxWidth().testTag("moodle_quiz_${quiz.id}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(quiz.title, style = MaterialTheme.typography.titleMedium)
            Text(listOfNotNull(courseName, "Cuestionario de Moodle").joinToString(" · "))
            val deadline = quiz.due?.atZoneSameInstant(ZoneId.systemDefault())?.format(dueFormat)
            Text(if (deadline == null) "Sin fecha de cierre" else "Cierre $deadline")
            val status = when (quiz.status) {
                "submitted" -> "Enviado"
                "unknown" -> "Estado por confirmar"
                "inprogress" -> "En curso"
                else -> if (quiz.due?.isBefore(OffsetDateTime.now()) == true) "Vencido" else "Pendiente"
            }
            Text(status, style = MaterialTheme.typography.labelMedium)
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
    var request by rememberSaveable(tutor.task.id) { mutableStateOf("") }
    var sentAfter by rememberSaveable(tutor.task.id) { mutableStateOf<Long?>(null) }
    var descriptionOpen by rememberSaveable(tutor.task.id) { mutableStateOf(false) }
    val newest = tutor.history.turns.lastOrNull()?.id
    fun send(mode: String) {
        sentAfter = newest ?: 0
        vm.tutorAnswer(mode, request)
    }
    LaunchedEffect(newest) {
        if (newest != null && sentAfter?.let { newest > it } == true) {
            request = ""
            sentAfter = null
        }
    }
    val status = tutor.quota
    val allowed = status != null && (status.used || status.remaining > 0) && !state.busy
    PageColumn {
        TextButton(onBack) { Text("Volver a las tareas") }
        PageTitle("Chat de la tarea", tutor.task.title)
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
            InfoBox(if (it.used) "Chat activo para esta tarea." else "La IA revisa tu solicitud. La primera respuesta válida activa un cupo para esta tarea.")
        }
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
            supportingText = { Text("Puedes escribir «Quiero un PowerPoint de seis diapositivas» o pedir un PDF, Excel, Word u otro archivo para la tarea.") },
            enabled = allowed, modifier = Modifier.fillMaxWidth().testTag("tutor_request"), maxLines = 6)
        OutlinedButton({ send("orientar") }, enabled = allowed) {
            Text("Explicar la tarea")
        }
        Button({
            if (owner != null && profile == null) {
                generateAfterProfile = true
                editingProfile = true
            } else send("generar")
        }, enabled = allowed, modifier = Modifier.fillMaxWidth()) {
            Text("Generar entrega")
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.notice?.let { InfoBox(it) }
        state.error?.let { InfoBox(it, error = true) }
        TutorConversation(tutor, state.busy, vm)
    }
    if (owner != null && editingProfile) {
        AcademicProfileDialog(profile, generateAfterProfile, onDismiss = { editingProfile = false }) { updated ->
            vm.saveAcademicProfile(owner, updated)
            profile = updated
            editingProfile = false
            if (generateAfterProfile) send("generar")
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
private fun TutorConversation(tutor: TutorUi, busy: Boolean, vm: MoodleViewModel) {
    val turns = tutor.history.turns
    val document = tutor.document
    if (turns.isNotEmpty()) {
        SectionLabel("Conversación")
        if (tutor.history.before != null) {
            OutlinedButton(vm::loadOlderTurns, enabled = !busy) { Text("Cargar mensajes anteriores") }
        }
        turns.forEach { turn ->
            key(turn.id) {
                if (turn.prompt.isNotBlank()) ChatMessage("Tú", turn.prompt, fromStudent = true)
                ChatMessage("Asistente", turn.answer)
                turn.file?.let { file ->
                    if (file.id == document?.id) DocumentPanel(document, busy, vm)
                    else OutlinedButton({ vm.openChatFile(file.id) }, enabled = !busy) { Text(file.name) }
                }
            }
        }
    } else if (tutor.answer.isNotBlank() && tutor.answer != document?.body) {
        ChatMessage("Asistente", tutor.answer)
    }
    if (document != null && turns.none { it.file?.id == document.id }) DocumentPanel(document, busy, vm)
}

@Composable
private fun ChatMessage(label: String, message: String, fromStudent: Boolean = false) {
    Surface(shape = MaterialTheme.shapes.medium, color = if (fromStudent) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            SelectionContainer { Text(message) }
        }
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
