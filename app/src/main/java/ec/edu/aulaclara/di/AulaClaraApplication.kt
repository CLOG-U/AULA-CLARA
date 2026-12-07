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
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import ec.edu.aulaclara.reminders.AgendaReminders
import androidx.work.Configuration

class AulaClaraApplication : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val storage = lazy { AgendaDatabase.open(this) }
    private val database by storage
    private val repository: AgendaRepository by lazy {
        RoomAgendaRepository(database, applicationScope).also {
            AgendaReminders(this, it, applicationScope)
        }
    }

    // Android terminates the process directly; test runtimes explicitly dispose resources.
    internal suspend fun shutdown() = withContext(Dispatchers.IO) {
        applicationScope.coroutineContext[Job]!!.cancelAndJoin()
        if (storage.isInitialized()) database.close()
    }

    override fun onTerminate() {
        runBlocking(Dispatchers.IO) { shutdown() }
        super.onTerminate()
    }

    internal inline fun <reified T : ViewModel> factory(
        crossinline create: (AgendaRepository) -> T,
    ): ViewModelProvider.Factory = viewModelFactory {
        initializer { create(agendaRepository) }
    }

    @PublishedApi
    internal val agendaRepository: AgendaRepository get() = repository
}

