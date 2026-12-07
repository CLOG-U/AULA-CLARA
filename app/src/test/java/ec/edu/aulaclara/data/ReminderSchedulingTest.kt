package ec.edu.aulaclara.data

import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import ec.edu.aulaclara.di.AulaClaraApplication
import java.time.LocalDateTime
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderSchedulingTest {
    @Test fun futureReminderIsEnqueuedAndCompletionCancelsIt() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<AulaClaraApplication>()
        try {
            val repo = app.agendaRepository
            withTimeout(15_000) { repo.agenda.first { it.loaded } }
            assertTrue(repo.authenticate("Ana", "avisos@ejemplo.com", "AgendaSegura2026", true))
            assertTrue(repo.saveCatalogItem(null, false, "Programación", 0))
            val state = repo.agenda.value
            val id = repo.saveDelivery(Delivery(0, "Revisión final", state.subjects.single().id,
                state.types.first().id, LocalDateTime.now().plusDays(2)))!!
            val manager = WorkManager.getInstance(app)
            repo.setReminders(true)
            suspend fun awaitScheduled(expected: Boolean) = withTimeout(15_000) {
                while (true) {
                    val active = withContext(Dispatchers.IO) {
                        manager.getWorkInfosForUniqueWork("delivery-$id").get().any { it.state == WorkInfo.State.ENQUEUED }
                    }
                    if (active == expected) break
                    delay(50)
                }
            }
            awaitScheduled(true)
            assertTrue(repo.setCompleted(id, true))
            awaitScheduled(false)
        } finally { app.shutdown() }
    }
}
