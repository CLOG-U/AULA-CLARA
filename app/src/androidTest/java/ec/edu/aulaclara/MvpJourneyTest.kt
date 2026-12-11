package ec.edu.aulaclara

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ec.edu.aulaclara.di.AulaClaraApplication
import kotlinx.coroutines.runBlocking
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

    private fun demo() {
        ui.waitUntil(30_000) { ui.onAllNodesWithTag("login_demo").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("login_demo").performScrollTo().performClick()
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
        val repository = (ui.activity.application as AulaClaraApplication).agendaRepository
        val email = "moodle${System.nanoTime()}@example.com"
        assertTrue(runBlocking { repository.authenticate("Estudiante Moodle", email, "AgendaPrueba2026", true) })
        awaitMoodleText("Hola, Estudiante")
        ui.onNodeWithTag("nav_settings").performClick()
        ui.onNodeWithText("Moodle").performScrollTo().performClick()
        awaitMoodleText("Consulta tus tareas pendientes.")
        ui.onNodeWithText("Crear cuenta de integración").performScrollTo().performClick()
        ui.onNodeWithText("Registrar cuenta").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("Contraseña de integración").performTextInput("IntegracionPrueba2026")
        ui.onNodeWithText("Registrar cuenta").performScrollTo().performClick()
        awaitMoodleText("Usuario de Moodle")
        ui.onNodeWithText("Usuario de Moodle").performTextReplacement("estudiante")
        ui.onNodeWithText("Contraseña de Moodle").performTextInput("moodle-prueba")
        ui.onNodeWithText("Consultar tareas").performScrollTo().performClick()
        awaitMoodleText("Actividad de prueba 4")
        (1..4).forEach { ui.onNodeWithText("Actividad de prueba $it").assertExists() }
        ui.onNodeWithText("Cerrar sesión de integración").performScrollTo().performClick()
        awaitMoodleText("Inicia sesión en la integración")
    }

    private fun awaitMoodleText(expected: String) {
        try {
            ui.waitUntil(25_000) { ui.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError("Expected '$expected' in the emulator.\n${ui.onRoot().printToString()}", error)
        }
    }

    @Test fun createEditCompleteAndDeleteDelivery() {
        demo()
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
        ui.waitUntil(30_000) { ui.onAllNodesWithText("Crear cuenta").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Crear cuenta").performScrollTo().performClick()
        ui.onNodeWithTag("register_name").performTextInput("Ana Pérez")
        ui.onNodeWithTag("auth_email").performTextInput("ana${System.nanoTime()}@ejemplo.com")
        ui.onNodeWithTag("auth_password").performTextInput("Ejemplo2026")
        ui.onNodeWithText("Confirmar contraseña").performScrollTo().performTextInput("Ejemplo2026")
        clickTag("auth_submit")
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
        demo()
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
        demo()
        ui.onNodeWithText("Ver todas").performScrollTo().performClick()
        ui.onNodeWithTag("delivery_search").performTextInput("unidad")
        ui.onNodeWithText("Lectura unidad 3").assertExists()
        ui.onNodeWithText("Maquetado móvil").assertDoesNotExist()
        clickTag("open_filters")
        ui.onNodeWithText("Completadas").performClick()
        ui.onNodeWithText("Aplicar filtros").performScrollTo().performClick()
        ui.onNodeWithText("No hay entregas que coincidan con tu búsqueda y filtros.").assertExists()
        ui.onNodeWithText("Mostrar todas").performClick()
        clickTag("new_delivery")
        ui.onNodeWithTag("delivery_title").performTextInput("Borrador sin guardar")
        ui.onNodeWithContentDescription("Volver").performClick()
        ui.onNodeWithText("¿Descartar cambios?").assertIsDisplayed()
        ui.onNodeWithText("Seguir editando").performClick()
        ui.onNodeWithTag("delivery_title").assertTextContains("Borrador sin guardar")
    }

    @Test fun settingsThemeReminderAndLogoutWork() {
        demo()
        ui.onNodeWithTag("nav_settings").performClick()
        ui.onNodeWithText("Oscuro").performClick()
        ui.onNodeWithText("Claro").performClick()
        clickTag("reminders_switch")
        ui.onNodeWithText("Avisos de entregas").assertIsDisplayed()
        clickTag("sign_out")
        ui.onAllNodesWithText("Cerrar sesión").onLast().performClick()
        waitForTag("login_demo")
        ui.onNodeWithTag("login_demo").assertExists()
    }

    @Test fun activityRecreationKeepsSessionAndAgenda() {
        demo()
        ui.activityRule.scenario.recreate()
        ui.waitUntil(30_000) { ui.onAllNodesWithText("Hola, Carlos").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Maquetado móvil").assertExists()
    }
}

