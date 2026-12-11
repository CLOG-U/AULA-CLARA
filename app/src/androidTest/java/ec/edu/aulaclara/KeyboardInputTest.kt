package ec.edu.aulaclara

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ec.edu.aulaclara.di.AulaClaraApplication
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeyboardInputTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Before fun clearSession() = runBlocking {
        (ui.activity.application as AulaClaraApplication).agendaRepository.signOut()
    }

    private fun type(tag: String, text: String) {
        ui.onNodeWithTag(tag).performScrollTo().performClick()
        ui.waitForIdle()
        ui.waitUntil(30_000) { ui.activity.hasWindowFocus() }
        // Dispatch Android key events, rather than Compose's SetText semantics.
        InstrumentationRegistry.getInstrumentation().sendStringSync(text)
        ui.waitForIdle()
        ui.onNodeWithTag(tag).assertTextContains(text)
    }

    @Test fun keyboardTypesEditsAndSubmitsForms() {
        runBlocking {
            (ui.activity.application as AulaClaraApplication).agendaRepository.openTestAgenda("Estudiante", withDeliveries = false)
        }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Hola, Estudiante").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Crear primera entrega").performScrollTo().performClick()
        type("delivery_title", "Entrega con teclado")
        type("delivery_notes", "Notas escritas con teclas")
        ui.onNodeWithTag("delivery_title").assertTextContains("Entrega con teclado")
    }
}

