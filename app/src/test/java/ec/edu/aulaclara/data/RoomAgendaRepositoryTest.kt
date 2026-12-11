package ec.edu.aulaclara.data

import android.content.Context
import ec.edu.aulaclara.di.AulaClaraApplication
import androidx.test.core.app.ApplicationProvider
import ec.edu.aulaclara.data.local.AgendaDatabase
import androidx.room.withTransaction
import java.time.LocalDateTime
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomAgendaRepositoryTest {
    private lateinit var context: Context
    private lateinit var db: AgendaDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var repo: RoomAgendaRepository
    private val file = "room-agenda-test.db"

    @Before fun setup() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(file)
        open()
    }
    private suspend fun open() {
        db = AgendaDatabase.open(context, file)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        repo = RoomAgendaRepository(db, scope)
        withTimeout(15_000) { repo.agenda.first { it.loaded } }
    }
    private suspend fun close() {
        scope.coroutineContext[Job]!!.cancelAndJoin()
        db.close()
    }
    @After fun cleanup() = runBlocking {
        close(); context.deleteDatabase(file)
        (context as AulaClaraApplication).shutdown()
    }

    private suspend fun account(email: String = "ana@ejemplo.com") {
        assertTrue(repo.authenticate("Ana", email, "ClaveSegura2026", true))
    }
    private suspend fun draft(): Delivery {
        assertTrue(repo.saveCatalogItem(null, false, "Programación", 2))
        val state = repo.agenda.value
        return Delivery(0, "Proyecto Room", state.subjects.last().id, state.types.first().id,
            LocalDateTime.of(2026, 12, 20, 18, 0))
    }

    @Test fun crudAndPreferencesSurviveClosingAndReopeningDatabase() = runBlocking {
        account()
        val draft = draft()
        val id = repo.saveDelivery(draft)!!
        assertTrue(repo.setCompleted(id, true))
        assertEquals(id, repo.saveDelivery(draft.copy(id = id, title = "Proyecto final")))
        repo.setTheme("Oscuro"); repo.setOrder(DeliveryOrder.TITLE); repo.setReminders(true)
        close(); open()
        val restored = repo.agenda.value
        assertEquals("Ana", restored.session!!.name)
        assertEquals("Proyecto final", restored.deliveries.single().title)
        assertTrue(restored.deliveries.single().completed)
        assertEquals(Preferences("Oscuro", true, DeliveryOrder.TITLE), restored.preferences)
        assertTrue(repo.deleteDelivery(id))
        close(); open()
        assertTrue(repo.agenda.value.deliveries.isEmpty())
    }

    @Test fun authenticationIsolatesAccountsAndSignOutKeepsStoredAgenda() = runBlocking {
        assertFalse(repo.authenticate("Demo", "demo@aula-clara.local", "ClaveSegura2026", true))
        account()
        val draft = draft()
        val id = repo.saveDelivery(draft)!!
        repo.signOut()
        assertNull(repo.agenda.value.session)
        assertNull(repo.saveDelivery(draft))
        assertFalse(repo.authenticate("", "ana@ejemplo.com", "incorrecta", false))
        assertFalse(repo.authenticate("Ana", " ANA@EJEMPLO.COM ", "ClaveSegura2026", true))
        account("bea@ejemplo.com")
        assertTrue(repo.agenda.value.deliveries.isEmpty())
        assertFalse(repo.deleteDelivery(id))
        assertNull(repo.saveDelivery(draft))
        repo.signOut()
        assertTrue(repo.authenticate("", " ANA@EJEMPLO.COM ", "ClaveSegura2026", false))
        assertEquals(id, repo.agenda.value.deliveries.single().id)
    }

    @Test fun catalogsEnforceDuplicatesAndReferencesAcrossConcurrentWrites() = runBlocking {
        account()
        val draft = draft()
        assertFalse(repo.saveCatalogItem(null, false, " PROGRAMACION ", 1))
        val ids = listOf(async { repo.saveDelivery(draft) }, async { repo.saveDelivery(draft.copy(title = "Segundo")) })
            .map { it.await()!! }
        assertEquals(2, ids.toSet().size)
        assertFalse(repo.deleteCatalogItem(draft.subjectId, false))
        assertFalse(repo.deleteCatalogItem(draft.typeId, true))
        assertTrue(repo.saveCatalogItem(draft.subjectId, false, "Desarrollo móvil", 3))
        assertTrue(repo.saveCatalogItem(draft.typeId, true, "Trabajo final", 0))
        ids.forEach { assertTrue(repo.deleteDelivery(it)) }
        assertTrue(repo.deleteCatalogItem(draft.subjectId, false))
        assertTrue(repo.deleteCatalogItem(draft.typeId, true))
    }

    @Test fun flowPublishesCommittedChangesAndInstitutionalLoginRetainsAgenda() = runBlocking {
        account()
        val profile = InstitutionalProfile("moodle-1", "Ana", "ana", repo.agenda.value.session!!.email)
        val id = repo.saveDelivery(draft())!!
        repo.signInInstitutional(profile)
        assertTrue(repo.saveMoodleCache(profile.id, "{fixture}"))
        assertFalse(repo.saveMoodleCache("other", "unrelated"))
        val changed = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(10_000) { repo.agenda.first { state -> state.deliveries.any { it.id == id && it.completed } } }
        }
        // Change SQLite directly to prove DAO invalidation reaches the repository's Flow.
        withContext(Dispatchers.IO) {
            db.withTransaction {
                val dao = db.agendaDao()
                val item = dao.active()!!.deliveries.first { it.id == id }
                dao.updateDelivery(item.copy(completed = true))
            }
        }
        assertTrue(changed.await().deliveries.first { it.id == id }.completed)
        assertTrue(repo.deleteDelivery(id))
        repo.signOut(); repo.signInInstitutional(profile)
        assertEquals("{fixture}", repo.agenda.value.moodleCache)
        assertEquals(0, repo.agenda.value.deliveries.size)
        assertFalse(repo.agenda.value.deliveries.any { it.id == id })
    }
}
