package ec.edu.aulaclara

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import android.os.Build
import android.os.PatternMatcher
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ec.edu.aulaclara.data.remote.MOODLE_CALLBACK
import ec.edu.aulaclara.data.remote.MoodleApi
import ec.edu.aulaclara.data.remote.MoodleSessionStore
import ec.edu.aulaclara.di.AulaClaraApplication
import ec.edu.aulaclara.ui.MoodleViewModel
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MvpJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Before fun clearSession() = runBlocking {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
                "pm grant ec.edu.aulaclara android.permission.POST_NOTIFICATIONS").close()
        }
        (ui.activity.application as AulaClaraApplication).agendaRepository.signOut()
    }

    private fun signedIn() {
        runBlocking { (ui.activity.application as AulaClaraApplication).agendaRepository.openTestAgenda() }
        waitForText("Hola, Carlos")
        ui.onNodeWithText("Hola, Carlos").assertIsDisplayed()
    }
    private fun clickTag(tag: String) = ui.onNodeWithTag(tag).performScrollTo().performClick()
    private fun waitForText(text: String, useUnmergedTree: Boolean = false) =
        ui.waitUntil(10_000) { ui.onAllNodesWithText(text, useUnmergedTree = useUnmergedTree).fetchSemanticsNodes().isNotEmpty() }
    private fun waitForTag(tag: String) =
        ui.waitUntil(10_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun capture(name: String) {
        ui.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        assertTrue("Screenshot must exist", bitmap != null)
        val dir = File(instrumentation.targetContext.getExternalFilesDir(null), "evidencias").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun moodleAccountCanSeeAllPendingTasks() {
        assertTrue("Configure the local fixture URL before running this test.",
            BuildConfig.AULA_CLARA_API_URL == "http://10.0.2.2:8000")
        awaitMoodleText("Actualización disponible")
        ui.onNodeWithText("Aula Clara 10.0.0", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Actualizar").assertIsDisplayed()
        ui.onNodeWithText("Más tarde").performClick()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val auth = runBlocking { MoodleApi(BuildConfig.AULA_CLARA_API_URL).start() }
        MoodleSessionStore(context).pendingLogin = auth.challenge
        val challenge = auth.challenge.digest
        val callback = Base64.encodeToString(("$challenge:::" + "A".repeat(32)).toByteArray(), Base64.NO_WRAP)
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$MOODLE_CALLBACK://token=$callback"))
            .addCategory(Intent.CATEGORY_BROWSABLE).setPackage(context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        awaitMoodleText("Hola, Estudiante")
        ui.onNodeWithText("Actualización disponible").assertDoesNotExist()
        ui.onNodeWithTag("nav_settings").performClick()
        awaitMoodleText("Buscar actualizaciones")
        ui.onNodeWithText("Buscar actualizaciones").performScrollTo().performClick()
        awaitMoodleText("Actualización disponible")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val download = IntentFilter(Intent.ACTION_VIEW).apply {
            addDataScheme("https")
            addDataAuthority("aula-clara-descargas.onrender.com", null)
            addDataPath("/Aula-Clara-Android.apk", PatternMatcher.PATTERN_LITERAL)
        }
        val monitor = instrumentation.addMonitor(download, Instrumentation.ActivityResult(Activity.RESULT_OK, null), true)
        try {
            ui.onNodeWithText("Actualizar").performClick()
            ui.waitUntil(5_000) { monitor.hits == 1 }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        ui.onNodeWithTag("nav_home").performClick()
        awaitMoodleText("Hola, Estudiante")
        ui.onNodeWithTag("home_moodle").performScrollTo().performClick()
        awaitMoodleText("Elegir materias")
        ui.onNodeWithText("Elegir materias").performScrollTo().performClick()
        ui.onNodeWithTag("moodle_course_7").performScrollTo().performClick()
        ui.onNodeWithTag("moodle_import_task_1").assertDoesNotExist()
        ui.onNodeWithTag("moodle_course_8").performScrollTo().performClick()
        ui.onNodeWithTag("moodle_course_9").performScrollTo().performClick()
        ui.onNodeWithText("Confirmar importación").performScrollTo().performClick()
        awaitMoodleText("Actividad de prueba 1")
        ui.onNodeWithText("Actividad de prueba 2").assertExists()
        ui.onNodeWithTag("moodle_quiz_1").assertExists()
        ui.onNodeWithText("Cuestionarios").assertDoesNotExist()
        ui.onNodeWithText("Vencida de materia de prueba").assertDoesNotExist()
        ui.onNodeWithTag("moodle_overdue_7").performScrollTo().performClick()
        ui.onNodeWithText("Vencida de materia de prueba").assertExists()
        ui.onNodeWithText("Vencida de otra materia").assertDoesNotExist()
        ui.onNodeWithTag("moodle_overdue_9").performScrollTo().performClick()
        ui.onNodeWithText("Vencida de otra materia").assertExists()
        ui.onNodeWithText("Volver a la agenda").performScrollTo().performClick()
        waitForTag("agenda_moodle_course_7")
        ui.onNodeWithTag("agenda_moodle_course_8").assertExists()
        ui.onNodeWithTag("moodle_task_1").assertExists()
        ui.onNodeWithTag("moodle_quiz_1").assertExists()
        ui.onNodeWithText("Ver todas").performScrollTo().performClick()
        waitForTag("delivery_search")
        ui.onNodeWithTag("delivery_search").performScrollTo().performTextInput("otra materia")
        ui.onNodeWithText("Vencida de otra materia").assertExists()
        ui.onNodeWithText("Actividad de prueba 1").assertDoesNotExist()
        ui.onNodeWithContentDescription("Volver").performClick()
        waitForTag("agenda_moodle_course_7")
        ui.onNodeWithTag("nav_catalog").performClick()
        awaitMoodleText("Organización")
        ui.onNodeWithTag("agenda_moodle_course_7").assertExists()
        ui.onNodeWithTag("nav_home").performClick()
        awaitMoodleText("Hola, Estudiante")
        clickTag("agenda_moodle_course_7")
        awaitMoodleText("Materia de Moodle")
        ui.onNodeWithText("Actividad de prueba 1").assertExists()
        ui.onNodeWithText("Vencida de materia de prueba").assertExists()
        ui.onNodeWithText("Vencida de otra materia").assertDoesNotExist()
        ui.onNodeWithText("Actividad de prueba 2").assertExists()
        ui.onNodeWithText("Nueva tarea de Moodle").assertDoesNotExist()
        publishFixtureTask()
        ui.onNodeWithText("Actualizar Moodle").performScrollTo().performClick()
        awaitMoodleText("Nueva tarea de Moodle")
        clickTag("open_moodle_task_6")
        awaitMoodleText("Consigna de Moodle")
        ui.onNodeWithText("Consigna de Moodle").performScrollTo().performClick()
        ui.onNodeWithText("Explica el ciclo del agua.").assertExists()
        ui.onNodeWithText("Volver a las tareas").performScrollTo().performClick()
        awaitMoodleText("Materia de Moodle")
        clickTag("open_moodle_task_1")
        awaitMoodleText("Cupos restantes de tareas: 3 de 3")
        awaitMoodleText("Formatos F5, F6.zip")
        ui.onNodeWithText("Ver contenido del ZIP").performScrollTo().performClick()
        awaitMoodleText("Explica el ciclo del agua y completa el formato de observaciones.")
        ui.onNodeWithText("Guardar archivo extraído").assertExists()
        ui.onNodeWithText("Cerrar contenido").performScrollTo().performClick()
        ui.onNodeWithText("Añadir documentos").assertExists()
        ui.onNodeWithText("Formato de entrega").assertDoesNotExist()
        ui.onNodeWithTag("tutor_request").performScrollTo().performTextInput("pedido ajeno")
        ui.onNodeWithText("Explicar la tarea").performScrollTo().performClick()
        awaitMoodleText("Puedo ayudarte a preparar la entrega de esta tarea de Moodle.")
        ui.onNodeWithText("Cupos restantes de tareas: 3 de 3").assertExists()
        ui.onNodeWithTag("tutor_request").performScrollTo().performTextReplacement("Quiero un PDF para la portada del ciclo del agua")
        ui.onNodeWithText("Generar entrega").performScrollTo().performClick()
        awaitMoodleText("Perfil académico")
        ui.onNodeWithTag("academic_studies").performTextInput("Licenciatura en educación")
        ui.onNodeWithTag("academic_work").performTextInput("Informes y actividades de aula")
        ui.onNodeWithText("Guardar y generar").performClick()
        awaitMoodleText("Página 1 de 1")
        ui.onNodeWithText("Cerrar PDF").performClick()
        awaitMoodleText("Entrega generada")
        awaitMoodleText("Perfil académico · Licenciatura en educación")
        ui.onNodeWithText("Abrir PDF").performScrollTo().performClick()
        awaitMoodleText("Página 1 de 1")
        ui.onNodeWithText("Cerrar PDF").performClick()
        ui.onNodeWithText("Guardar una copia").assertExists()
        ui.onNodeWithText("Cupos restantes de tareas: 2 de 3").assertExists()
        ui.onNodeWithText("Preparar envío a Moodle").performScrollTo().performClick()
        awaitMoodleText("Confirmo que revisé esta entrega.")
        ui.onNodeWithText("Volver a revisar").performClick()
        ui.onNodeWithText("Entregada en Moodle").assertDoesNotExist()
        ui.onNodeWithText("Preparar envío a Moodle").performScrollTo().performClick()
        awaitMoodleText("Aceptar y enviar")
        ui.onNodeWithText("Aceptar y enviar").performClick()
        awaitMoodleText("Entregada en Moodle")
        ui.onNodeWithTag("tutor_request").performScrollTo().performTextReplacement("Quiero un PowerPoint de dos diapositivas")
        ui.onNodeWithText("Generar entrega").performScrollTo().performClick()
        awaitMoodleText(".pptx", substring = true)
        ui.onNodeWithTag("tutor_request").performScrollTo().performTextReplacement("Quiero un Excel con las observaciones")
        ui.onNodeWithText("Generar entrega").performScrollTo().performClick()
        awaitMoodleText(".xlsx", substring = true)
        ui.onNodeWithText("Cupos restantes de tareas: 2 de 3").assertExists()
        ui.onNodeWithText("Volver a las tareas").performScrollTo().performClick()
        awaitMoodleText("Entregadas")
        ui.onNodeWithText("Actividad de prueba 1").assertExists()
        clickTag("open_moodle_task_1")
        awaitMoodleText("Quiero un PowerPoint de dos diapositivas")
        awaitMoodleText("Quiero un Excel con las observaciones")
        ui.onNodeWithText(".pptx", substring = true).performScrollTo().performClick()
        awaitMoodleText("Diapositiva 2", substring = true)
        ui.onNodeWithText("Volver a las tareas").performScrollTo().performClick()
        awaitMoodleText("Materia de Moodle")
        ui.onNodeWithContentDescription("Volver").performClick()
        ui.onNodeWithText("Ver todas").performScrollTo().performClick()
        waitForTag("delivery_search")
        awaitMoodleText("Cuestionario del agua")
        ui.onNodeWithText("Actividad de prueba 2").assertExists()
        clickTag("moodle_quiz_1")
        awaitMoodleText("Iniciar intento")
        ui.onNodeWithText("Iniciar intento").performScrollTo().performClick()
        awaitMoodleText("¿Cómo pasa el agua líquida a vapor?")
        ui.onNodeWithText("Continuar esta página en Moodle").assertExists()
        ui.onNodeWithText("Sugerir respuestas con IA").performScrollTo().performClick()
        awaitMoodleText("Propuesta basada en la pregunta visible.")
        ui.onNodeWithText("Guardar y avanzar").performScrollTo().performClick()
        awaitMoodleText("Página 2")
        awaitMoodleText("Relaciona cada elemento con su etapa.")
        ui.onNodeWithText("Acumulación").assertExists()
        clickTag("quiz_selector_2_0")
        ui.onNodeWithText("Primera etapa").performClick()
        ui.onNodeWithText("Guardar y avanzar").performScrollTo().performClick()
        awaitMoodleText("Página 3")
        ui.onNodeWithText("Página anterior").performScrollTo().performClick()
        awaitMoodleText("Página 2")
        ui.onNodeWithText("Primera etapa").assertExists()
        ui.onNodeWithText("Siguiente página").performScrollTo().performClick()
        awaitMoodleText("Página 3")
        ui.onNodeWithText("Índice de preguntas").performScrollTo().performClick()
        waitForTag("quiz_index_slot_1")
        ui.onNodeWithTag("quiz_index_slot_1").performClick()
        awaitMoodleText("Página 1")
        ui.onNodeWithText("Preparar cuestionario con IA").performScrollTo().performClick()
        awaitMoodleText("Borrador de IA", substring = true)
        ui.onNodeWithText("Índice de preguntas").performScrollTo().performClick()
        ui.onNodeWithTag("quiz_index_slot_3").performClick()
        awaitMoodleText("Página 3")
        awaitMoodleText("El vapor vuelve al estado")
        ui.onNodeWithTag("quiz_blank_3_0").assertTextContains("Condensación")
        ui.onNodeWithTag("quiz_blank_3_0").performScrollTo().performTextReplacement("líquido")
        ui.onNodeWithTag("quiz_blank_3_1").performScrollTo().performTextReplacement("agua")
        ui.onNodeWithText("Página anterior").performScrollTo().performClick()
        awaitMoodleText("Página 2")
        ui.onNodeWithText("Siguiente página").performScrollTo().performClick()
        awaitMoodleText("Página 3")
        ui.onNodeWithTag("quiz_blank_3_0").assertTextContains("líquido")
        ui.onNodeWithTag("quiz_blank_3_1").assertTextContains("agua")
        ui.onNodeWithText("Revisar envío").performScrollTo().performClick()
        awaitMoodleText("¿Enviar el cuestionario?")
        ui.onNodeWithText("Confirmar envío").performClick()
        awaitMoodleText("Nota en Moodle 10 de 10")
        ui.onNodeWithContentDescription("Volver").performClick()
        waitForTag("delivery_search")
        ui.onNodeWithTag("moodle_quiz_1").assertDoesNotExist()
    }

    private fun publishFixtureTask() {
        val url = URI.create(BuildConfig.AULA_CLARA_API_URL).resolve("/fixture/publish-task").toURL()
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            assertEquals(204, connection.responseCode)
        } finally {
            connection.disconnect()
        }
    }

    private fun awaitMoodleText(expected: String, substring: Boolean = false) {
        try {
            ui.waitUntil(25_000) { ui.onAllNodesWithText(expected, substring = substring).fetchSemanticsNodes().isNotEmpty() }
        } catch (error: ComposeTimeoutException) {
            val quiz = ui.runOnIdle { ViewModelProvider(ui.activity)[MoodleViewModel::class.java].state.value }
            val state = "busy=${quiz.busy}, page=${quiz.quiz?.attempt?.page?.index}, error=${quiz.error}"
            throw AssertionError("Expected '$expected' in the emulator ($state).\n${ui.onRoot().printToString()}", error)
        }
    }

    @Test fun createEditCompleteAndDeleteDelivery() {
        signedIn()
        capture("01-inicio")
        clickTag("new_delivery")
        ui.onNodeWithTag("delivery_title").performTextInput("Prototipo de navegación")
        ui.onNodeWithTag("delivery_notes").performScrollTo().performTextInput("Revisar pantallas y comprobar todos los recorridos.")
        ui.activityRule.scenario.onActivity { activity ->
            val imm = activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
        }
        ui.onNodeWithTag("delivery_title").performScrollTo()
        capture("02-formulario")
        clickTag("save_delivery")
        waitForTag("edit_delivery")
        ui.onNodeWithText("Prototipo de navegación").assertIsDisplayed()
        clickTag("edit_delivery")
        ui.onNodeWithTag("delivery_title").performTextReplacement("Prototipo de Aula Clara")
        clickTag("save_delivery")
        waitForTag("toggle_completed")
        ui.onNodeWithText("Detalle de entrega").assertIsDisplayed()
        ui.onNodeWithText("Prototipo de Aula Clara").performScrollTo().assertIsDisplayed()
        clickTag("toggle_completed")
        waitForText("Completada", useUnmergedTree = true)
        ui.onNodeWithText("Prototipo de Aula Clara").performScrollTo()
        ui.onNodeWithText("Completada", useUnmergedTree = true).assertIsDisplayed()
        capture("03-detalle-completado")
        clickTag("delete_delivery")
        ui.onNodeWithText("Cancelar").performClick()
        ui.onNodeWithText("Prototipo de Aula Clara").assertExists()
        clickTag("delete_delivery")
        ui.onAllNodesWithText("Eliminar entrega").onLast().performClick()
        waitForText("Hola, Carlos")
        ui.onNodeWithText("Hola, Carlos").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Prototipo de Aula Clara").assertDoesNotExist()
    }

    @Test fun emptyAccountCanCreateFirstSubjectAndDelivery() {
        runBlocking {
            (ui.activity.application as AulaClaraApplication).agendaRepository.openTestAgenda("Ana Pérez", withDeliveries = false)
        }
        waitForText("Crear primera entrega")
        ui.onNodeWithText("Crear primera entrega").performScrollTo().performClick()
        ui.onNodeWithTag("delivery_title").performTextInput("Primera actividad")
        ui.onNodeWithText("Crear primera materia").performScrollTo().performClick()
        ui.onNodeWithTag("catalog_name").performTextInput("Programación")
        clickTag("save_catalog")
        waitForTag("delivery_title")
        ui.onNodeWithTag("delivery_title").assertTextContains("Primera actividad")
        clickTag("save_delivery")
        waitForTag("edit_delivery")
        ui.onNodeWithText("Primera actividad").assertIsDisplayed()
    }

    @Test fun linkedSubjectIsProtectedAndUnusedSubjectCanBeDeleted() {
        signedIn()
        ui.onNodeWithTag("nav_catalog").performClick()
        ui.onNodeWithText("Diseño de apps").performClick()
        ui.onNodeWithTag("delete_catalog").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithContentDescription("Volver").performClick()
        clickTag("new_subject")
        ui.onNodeWithTag("catalog_name").performTextInput("Materia temporal")
        clickTag("save_catalog")
        waitForTag("subjects_tab")
        ui.onNodeWithText("Materia temporal").performScrollTo().performClick()
        clickTag("delete_catalog")
        ui.onAllNodesWithText("Eliminar materia").onLast().performClick()
        waitForTag("subjects_tab")
        ui.onNodeWithText("Materia temporal").assertDoesNotExist()
    }

    @Test fun filtersSearchAndDiscardAreReachable() {
        signedIn()
        ui.onNodeWithText("Ver todas").performScrollTo().performClick()
        ui.onNodeWithTag("delivery_search").performTextInput("unidad")
        ui.onNodeWithText("Lectura unidad 3").assertExists()
        ui.onNodeWithText("Maquetado móvil").assertDoesNotExist()
        clickTag("open_filters")
        ui.onNodeWithText("Completadas").performClick()
        ui.onNodeWithText("Aplicar filtros").performScrollTo().performClick()
        ui.onNodeWithText("No hay actividades que coincidan con tu búsqueda y filtros.").assertExists()
        ui.onNodeWithText("Mostrar todas").performClick()
        clickTag("new_delivery")
        ui.onNodeWithTag("delivery_title").performTextInput("Borrador sin guardar")
        ui.onNodeWithContentDescription("Volver").performClick()
        ui.onNodeWithText("¿Descartar cambios?").assertIsDisplayed()
        ui.onNodeWithText("Seguir editando").performClick()
        ui.onNodeWithTag("delivery_title").assertTextContains("Borrador sin guardar")
    }

    @Test fun settingsThemeReminderAndLogoutWork() {
        signedIn()
        ui.onNodeWithTag("nav_settings").performClick()
        ui.onNodeWithText("Oscuro").performClick()
        ui.onNodeWithText("Claro").performClick()
        clickTag("reminders_switch")
        ui.onNodeWithText("Avisos de entregas").assertIsDisplayed()
        clickTag("sign_out")
        ui.onAllNodesWithText("Cerrar sesión").onLast().performClick()
        waitForTag("microsoft_login")
        ui.onNodeWithTag("microsoft_login").assertExists()
    }

    @Test fun activityRecreationKeepsSessionAndAgenda() {
        signedIn()
        ui.activityRule.scenario.recreate()
        ui.waitUntil(30_000) { ui.onAllNodesWithText("Hola, Carlos").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Maquetado móvil").assertExists()
    }
}

