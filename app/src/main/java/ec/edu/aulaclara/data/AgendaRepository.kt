package ec.edu.aulaclara.data

import kotlinx.coroutines.flow.StateFlow

internal data class Session(val name: String, val email: String, val institutionalId: String? = null)

internal data class InstitutionalProfile(val id: String, val name: String, val login: String, val email: String?)

internal data class Preferences(
    val theme: String = "Sistema",
    val reminders: Boolean = false,
    val order: DeliveryOrder = DeliveryOrder.DATE,
)

internal data class Agenda(
    val loaded: Boolean = true,
    val session: Session? = null,
    val subjects: List<Subject> = emptyList(),
    val types: List<ActivityType> = emptyList(),
    val deliveries: List<Delivery> = emptyList(),
    val preferences: Preferences = Preferences(),
    val moodleCache: String? = null,
)

internal interface AgendaRepository {
    val agenda: StateFlow<Agenda>
    suspend fun authenticate(name: String, email: String, password: String, register: Boolean): Boolean
    suspend fun signInInstitutional(profile: InstitutionalProfile)
    suspend fun saveMoodleCache(accountId: String, cache: String): Boolean
    suspend fun signOut()
    suspend fun saveDelivery(delivery: Delivery): Long?
    suspend fun setCompleted(id: Long, completed: Boolean): Boolean
    suspend fun deleteDelivery(id: Long): Boolean
    suspend fun saveCatalogItem(id: Long?, isType: Boolean, name: String, color: Int): Boolean
    suspend fun deleteCatalogItem(id: Long, isType: Boolean): Boolean
    suspend fun setTheme(theme: String)
    suspend fun setReminders(enabled: Boolean)
    suspend fun setOrder(order: DeliveryOrder)
}

