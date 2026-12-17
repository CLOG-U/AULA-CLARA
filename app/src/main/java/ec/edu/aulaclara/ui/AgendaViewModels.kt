package ec.edu.aulaclara.ui

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ec.edu.aulaclara.data.ActivityType
import ec.edu.aulaclara.data.Agenda
import ec.edu.aulaclara.data.AgendaRepository
import ec.edu.aulaclara.data.Delivery
import ec.edu.aulaclara.data.DeliveryFilter
import ec.edu.aulaclara.data.DeliveryOrder
import ec.edu.aulaclara.data.Preferences
import ec.edu.aulaclara.data.Priority
import ec.edu.aulaclara.data.Session
import ec.edu.aulaclara.data.Subject
import ec.edu.aulaclara.data.normalizedName
import ec.edu.aulaclara.data.remote.ImportedMoodleCourse
import ec.edu.aulaclara.data.remote.MoodleActivity
import ec.edu.aulaclara.data.remote.MoodleCatalog
import ec.edu.aulaclara.data.remote.MoodleCourse
import ec.edu.aulaclara.data.visibleDeliveries
import ec.edu.aulaclara.data.weeklyPending
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

@Immutable
internal data class AppUiState(val signedIn: Boolean, val theme: String, val loaded: Boolean)

internal class AppViewModel(repository: AgendaRepository) : ViewModel() {
    private fun state(agenda: Agenda) =
        AppUiState(agenda.session != null, agenda.preferences.theme, agenda.loaded)

    val uiState = repository.agenda.map(::state)
        .stateIn(viewModelScope, SharingStarted.Eagerly, state(repository.agenda.value))
}

@Immutable
internal data class DeliveryItem(val delivery: Delivery, val subject: Subject?, val type: ActivityType?)

private fun Agenda.item(delivery: Delivery) = DeliveryItem(
    delivery, subjects.find { it.id == delivery.subjectId }, types.find { it.id == delivery.typeId },
)

internal sealed class AgendaEntry(val title: String, val due: LocalDateTime?, val priority: Priority?) {
    class Manual(val item: DeliveryItem) : AgendaEntry(item.delivery.title, item.delivery.due, item.delivery.priority)
    class Imported(val activity: MoodleActivity, val course: MoodleCourse) : AgendaEntry(
        activity.title, activity.due?.atZoneSameInstant(ZoneId.systemDefault())?.toLocalDateTime(), null,
    )
}

private val byDue = compareBy(nullsLast(), AgendaEntry::due)
private fun Agenda.importedCourses() = MoodleCatalog.load(moodleCache)?.selectedCourses.orEmpty()
private fun List<ImportedMoodleCourse>.entries() = flatMap { selection ->
    selection.activities.map { AgendaEntry.Imported(it, selection.course) }
}

@Immutable
internal data class HomeUiState(
    val name: String,
    val today: LocalDate,
    val empty: Boolean,
    val weeklyPending: Int,
    val overdue: Int,
    val upcoming: List<AgendaEntry>,
    val importedCourses: List<ImportedMoodleCourse>,
)

internal class HomeViewModel(repository: AgendaRepository) : ViewModel() {
    private fun state(agenda: Agenda): HomeUiState {
        val now = LocalDateTime.now()
        val today = now.toLocalDate()
        val courses = agenda.importedCourses()
        val imported = courses.entries()
        val moodlePending = imported.filter { it.activity.pending }
        val pending = agenda.deliveries.filterNot { it.completed }.map { AgendaEntry.Manual(agenda.item(it)) } + moodlePending
        val monday = today.minusDays(today.dayOfWeek.ordinal.toLong())
        val nextMonday = monday.plusWeeks(1)
        val moodleThisWeek = moodlePending.count { it.due?.toLocalDate()?.let { date -> date >= monday && date < nextMonday } == true }
        return HomeUiState(
            agenda.session?.name.orEmpty().substringBefore(' '), today, agenda.deliveries.isEmpty() && imported.isEmpty(),
            weeklyPending(agenda.deliveries, today) + moodleThisWeek, pending.count { it.due?.isBefore(now) == true },
            pending.filter { it.due?.isBefore(now) != true }.sortedWith(byDue).take(2), courses,
        )
    }

    val uiState = repository.agenda.map(::state)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), state(repository.agenda.value))
}

@Immutable
internal data class DeliveryFilters(
    val query: String = "",
    val status: DeliveryFilter = DeliveryFilter.PENDING,
    val subjectKey: String? = null,
)

internal data class AgendaSubject(val id: Long, val name: String, val moodle: Boolean) {
    val key get() = "${if (moodle) "moodle" else "local"}/$id"
    val label get() = if (moodle) "$name · Moodle" else name
}

@Immutable
internal data class DeliveryListUiState(
    val filters: DeliveryFilters,
    val subjects: List<AgendaSubject>,
    val order: DeliveryOrder,
    val empty: Boolean,
    val visible: List<AgendaEntry>,
)

internal class DeliveryListViewModel(repository: AgendaRepository) : ViewModel() {
    private val filters = MutableStateFlow(DeliveryFilters())

    private fun state(agenda: Agenda, selected: DeliveryFilters): DeliveryListUiState {
        val courses = agenda.importedCourses()
        val subjects = agenda.subjects.map { AgendaSubject(it.id, it.name, moodle = false) } +
            courses.map { AgendaSubject(it.course.id, it.course.name, moodle = true) }
        val subject = subjects.find { it.key == selected.subjectKey }
        val criteria = selected.copy(subjectKey = subject?.key)
        val order = agenda.preferences.order
        val manual = if (subject?.moodle == true) emptyList() else visibleDeliveries(
            agenda.deliveries, agenda.subjects, agenda.types, criteria.query, criteria.status, subject?.id, order,
        ).map { AgendaEntry.Manual(agenda.item(it)) }
        val imported = courses.entries()
        val needle = normalizedName(criteria.query)
        val moodle = imported.filter { entry ->
            val matchesStatus = when (criteria.status) {
                DeliveryFilter.ALL -> true
                DeliveryFilter.PENDING -> entry.activity.pending || entry.activity.status == "unknown"
                DeliveryFilter.COMPLETED -> entry.activity.status == "submitted"
            }
            matchesStatus && (subject == null || (subject.moodle && subject.id == entry.course.id)) &&
                normalizedName("${entry.title} ${entry.course.name} Moodle").contains(needle)
        }
        val visible = manual + moodle
        val sorted = when (order) {
            DeliveryOrder.DATE -> visible.sortedWith(byDue)
            DeliveryOrder.PRIORITY -> visible.sortedWith(compareByDescending<AgendaEntry> { it.priority?.ordinal ?: -1 }.then(byDue))
            DeliveryOrder.TITLE -> visible.sortedBy { normalizedName(it.title) }
        }
        return DeliveryListUiState(criteria, subjects, order, agenda.deliveries.isEmpty() && imported.isEmpty(), sorted)
    }

    val uiState = combine(repository.agenda, filters, ::state)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), state(repository.agenda.value, filters.value))

    fun setQuery(query: String) = filters.update { it.copy(query = query) }
    fun applyFilters(status: DeliveryFilter, subjectKey: String?) = filters.update { it.copy(status = status, subjectKey = subjectKey) }
    fun clearFilters() { filters.value = DeliveryFilters(status = DeliveryFilter.ALL) }
}

@Immutable
internal data class DeliveryDetailUiState(val item: DeliveryItem?, val reminders: Boolean, val overdue: Boolean)

internal class DeliveryDetailViewModel(private val repository: AgendaRepository, private val id: Long) : ActionViewModel() {
    private fun state(agenda: Agenda): DeliveryDetailUiState {
        val delivery = agenda.deliveries.find { it.id == id }
        return DeliveryDetailUiState(
            delivery?.let(agenda::item), agenda.preferences.reminders,
            delivery != null && !delivery.completed && delivery.due.isBefore(LocalDateTime.now()),
        )
    }

    val uiState = repository.agenda.map(::state)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), state(repository.agenda.value))

    fun toggleCompleted() {
        val delivery = repository.agenda.value.deliveries.find { it.id == id } ?: return
        val completed = !delivery.completed
        perform {
            if (!repository.setCompleted(id, completed)) ScreenAction.Message("La entrega ya no está disponible.")
            else ScreenAction.Message(if (completed) "Entrega completada" else "Entrega marcada como pendiente")
        }
    }

    fun delete() = perform {
        if (repository.deleteDelivery(id)) ScreenAction.Deleted
        else ScreenAction.Message("La entrega ya no está disponible.")
    }
}

@Immutable
internal data class CatalogRow(val id: Long, val name: String, val count: Int, val color: Int = 0)
@Immutable
internal data class CatalogUiState(val typesTab: Boolean, val rows: List<CatalogRow>)

internal class CatalogViewModel(repository: AgendaRepository) : ViewModel() {
    private val typesTab = MutableStateFlow(false)

    private fun state(agenda: Agenda, types: Boolean): CatalogUiState {
        val rows = if (types) {
            agenda.types.map { type -> CatalogRow(type.id, type.name, agenda.deliveries.count { it.typeId == type.id }) }
        } else {
            agenda.subjects.map { subject ->
                CatalogRow(subject.id, subject.name, agenda.deliveries.count { it.subjectId == subject.id }, subject.color)
            }
        }
        return CatalogUiState(types, rows)
    }

    val uiState = combine(repository.agenda, typesTab, ::state)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), state(repository.agenda.value, false))

    fun selectTypes(show: Boolean) { typesTab.value = show }
}

@Immutable
internal data class SettingsUiState(val session: Session?, val preferences: Preferences)

internal class SettingsViewModel(private val repository: AgendaRepository) : ActionViewModel() {
    private fun state(agenda: Agenda) = SettingsUiState(agenda.session, agenda.preferences)

    val uiState = repository.agenda.map(::state)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), state(repository.agenda.value))

    fun setTheme(theme: String) = perform { repository.setTheme(theme); ScreenAction.Idle }
    fun setReminders(enabled: Boolean) = perform { repository.setReminders(enabled); ScreenAction.Idle }
    fun setOrder(order: DeliveryOrder) = perform { repository.setOrder(order); ScreenAction.Idle }
}

