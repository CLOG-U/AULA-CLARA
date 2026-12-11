package ec.edu.aulaclara.data

import androidx.room.withTransaction
import ec.edu.aulaclara.data.local.*
import java.time.LocalDateTime
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Room is the only durable source. No Activity, DAO or SQL types escape this boundary. */
internal class RoomAgendaRepository(
    private val database: AgendaDatabase,
    scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AgendaRepository {
    private val dao = database.agendaDao()
    private val mutex = Mutex()
    private val current = MutableStateFlow(Agenda(loaded = false))
    override val agenda = current.asStateFlow()

    init {
        scope.launch(io) {
            dao.observeActive().flowOn(io).collect {
                // Read again inside the lock: an earlier invalidation must never overwrite a newer save.
                mutex.withLock { current.value = database.withTransaction { dao.active().toAgenda() } }
            }
        }
    }

    private suspend fun <T> transaction(work: () -> T): T = withContext(io) {
        mutex.withLock {
            val result = database.withTransaction { work() }
            current.value = database.withTransaction { dao.active().toAgenda() }
            result
        }
    }

    override suspend fun authenticate(name: String, email: String, password: String, register: Boolean): Boolean = transaction {
        val key = email.trim().lowercase(Locale.ROOT)
        if (key.isBlank() || key == "demo@aula-clara.local" || password.length < 8) return@transaction false
        val existing = dao.account(key)
        val id = if (register) {
            if (existing != null || name.isBlank()) return@transaction false
            val salt = PasswordHash.salt()
            dao.insertAccount(AccountEntity(name = name.trim(), email = key, salt = salt,
                passwordHash = PasswordHash.derive(password, salt))).also { defaultTypes(it) }
        } else {
            if (existing == null || !PasswordHash.matches(password, existing.salt, existing.passwordHash)) return@transaction false
            existing.id
        }
        dao.session(SessionEntity(accountId = id))
        true
    }

    override suspend fun signInInstitutional(profile: InstitutionalProfile) = transaction {
        val email = profile.email?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val local = email?.let(dao::account)
        val existing = dao.institutionalAccount(profile.id)
            ?: local?.takeIf { it.institutionalId == null }
        val id = if (existing != null) {
            dao.updateAccount(existing.copy(name = profile.name, institutionalId = profile.id,
                institutionalLogin = profile.login))
            existing.id
        } else {
            dao.insertAccount(AccountEntity(name = profile.name, email = if (local == null && email != null) email
                else "moodle-${profile.id}@aulaclara.invalid", salt = "", passwordHash = "",
                institutionalId = profile.id, institutionalLogin = profile.login)).also { defaultTypes(it) }
        }
        dao.session(SessionEntity(accountId = id))
    }

    override suspend fun saveMoodleCache(accountId: String, cache: String): Boolean = transaction {
        val active = dao.active()?.account?.takeIf { it.institutionalId == accountId } ?: return@transaction false
        dao.updateAccount(active.copy(moodleCache = cache))
        true
    }

    private fun defaultTypes(owner: Long) = listOf("Proyecto", "Examen", "Lectura")
        .map { dao.insertType(TypeEntity(owner = owner, name = it)) }

    override suspend fun signOut() = transaction { dao.session(SessionEntity(accountId = null)) }

    override suspend fun saveDelivery(delivery: Delivery): Long? = transaction {
        val before = dao.active() ?: return@transaction null
        val original = before.deliveries.find { it.id == delivery.id }
        if ((delivery.id != 0L && original == null) || delivery.title.isBlank() ||
            before.subjects.none { it.id == delivery.subjectId } || before.types.none { it.id == delivery.typeId }
        ) return@transaction null
        val entity = DeliveryEntity(delivery.id, before.account.id, delivery.title.trim(), delivery.subjectId,
            delivery.typeId, delivery.due.toString(), delivery.priority.name, delivery.notes.trim(), original?.completed ?: false)
        if (original == null) dao.insertDelivery(entity) else { dao.updateDelivery(entity); entity.id }
    }

    override suspend fun setCompleted(id: Long, completed: Boolean): Boolean = transaction {
        val item = dao.active()?.deliveries?.find { it.id == id } ?: return@transaction false
        dao.updateDelivery(item.copy(completed = completed)); true
    }

    override suspend fun deleteDelivery(id: Long): Boolean = transaction {
        val item = dao.active()?.deliveries?.find { it.id == id } ?: return@transaction false
        dao.deleteDelivery(item); true
    }

    override suspend fun saveCatalogItem(id: Long?, isType: Boolean, name: String, color: Int): Boolean = transaction {
        val before = dao.active() ?: return@transaction false
        val names = if (isType) before.types.associate { it.id to it.name } else before.subjects.associate { it.id to it.name }
        if (name.isBlank() || (id != null && id !in names) ||
            isDuplicateName(name, names.filterKeys { it != id }.values.toList())) return@transaction false
        if (isType) {
            val item = TypeEntity(id ?: 0, before.account.id, name.trim())
            if (id == null) dao.insertType(item) else dao.updateType(item)
        } else {
            val item = SubjectEntity(id ?: 0, before.account.id, name.trim(), color.coerceIn(0, 5))
            if (id == null) dao.insertSubject(item) else dao.updateSubject(item)
        }
        true
    }

    override suspend fun deleteCatalogItem(id: Long, isType: Boolean): Boolean = transaction {
        val before = dao.active() ?: return@transaction false
        if (isType) {
            val item = before.types.find { it.id == id } ?: return@transaction false
            if (before.deliveries.any { it.typeId == id }) return@transaction false
            dao.deleteType(item)
        } else {
            val item = before.subjects.find { it.id == id } ?: return@transaction false
            if (before.deliveries.any { it.subjectId == id }) return@transaction false
            dao.deleteSubject(item)
        }
        true
    }

    private suspend fun preferences(update: (AccountEntity) -> AccountEntity) = transaction {
        dao.active()?.account?.let { dao.updateAccount(update(it)) }; Unit
    }
    override suspend fun setTheme(theme: String) = preferences { it.copy(theme = theme.takeIf { t -> t in listOf("Sistema", "Claro", "Oscuro") } ?: "Sistema") }
    override suspend fun setReminders(enabled: Boolean) = preferences { it.copy(reminders = enabled) }
    override suspend fun setOrder(order: DeliveryOrder) = preferences { it.copy(deliveryOrder = order.name) }

    private fun AccountSnapshot?.toAgenda(): Agenda {
        val snapshot = this ?: return Agenda()
        return Agenda(session = Session(snapshot.account.name, snapshot.account.institutionalLogin ?: snapshot.account.email,
            snapshot.account.institutionalId),
            subjects = snapshot.subjects.sortedBy { it.id }.map { Subject(it.id, it.name, it.color) },
            types = snapshot.types.sortedBy { it.id }.map { ActivityType(it.id, it.name) },
            deliveries = snapshot.deliveries.sortedBy { it.id }.map { Delivery(it.id, it.title, it.subjectId, it.typeId,
                LocalDateTime.parse(it.due), Priority.valueOf(it.priority), it.notes, it.completed) },
            preferences = Preferences(snapshot.account.theme, snapshot.account.reminders, DeliveryOrder.valueOf(snapshot.account.deliveryOrder)),
            moodleCache = snapshot.account.moodleCache)
    }
}
