package ec.edu.aulaclara.di

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import ec.edu.aulaclara.data.AgendaRepository
import ec.edu.aulaclara.data.RoomAgendaRepository
import ec.edu.aulaclara.data.local.AgendaDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import ec.edu.aulaclara.reminders.AgendaReminders

class AulaClaraApplication : Application() {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repository: AgendaRepository by lazy {
        RoomAgendaRepository(AgendaDatabase.open(this), applicationScope)
    }

    override fun onCreate() {
        super.onCreate()
        AgendaReminders(this, repository, applicationScope)
    }

    internal inline fun <reified T : ViewModel> factory(
        crossinline create: (AgendaRepository) -> T,
    ): ViewModelProvider.Factory = viewModelFactory {
        initializer { create(agendaRepository) }
    }

    @PublishedApi
    internal val agendaRepository: AgendaRepository get() = repository
}

