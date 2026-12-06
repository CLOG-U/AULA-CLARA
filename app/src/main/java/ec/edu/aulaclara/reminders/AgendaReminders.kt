package ec.edu.aulaclara.reminders

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import ec.edu.aulaclara.MainActivity
import ec.edu.aulaclara.R
import ec.edu.aulaclara.data.AgendaRepository
import ec.edu.aulaclara.data.reminderDelay
import ec.edu.aulaclara.di.AulaClaraApplication
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private const val TAG = "agenda-reminders"
private const val CHANNEL = "academic-deliveries"

/** Observes only repository state. WorkManager persists requests through process restarts. */
internal class AgendaReminders(context: Context, repository: AgendaRepository, scope: CoroutineScope) {
    init {
        scope.launch(Dispatchers.IO) {
            val work = WorkManager.getInstance(context)
            repository.agenda.filter { it.loaded }.map {
                Triple(it.session?.email, it.preferences.reminders, it.deliveries)
            }.distinctUntilChanged().collect { (email, enabled, deliveries) ->
                work.cancelAllWorkByTag(TAG).result.get()
                if (email != null && enabled) {
                    val now = LocalDateTime.now()
                    deliveries.forEach { delivery ->
                        val delay = reminderDelay(delivery, now) ?: return@forEach
                        val request = OneTimeWorkRequestBuilder<DeliveryReminderWorker>()
                            .setInputData(workDataOf("email" to email, "deliveryId" to delivery.id))
                            .setInitialDelay(delay, TimeUnit.MILLISECONDS).addTag(TAG).build()
                        work.enqueueUniqueWork("delivery-${delivery.id}", ExistingWorkPolicy.REPLACE, request)
                    }
                }
            }
        }
    }
}

class DeliveryReminderWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result = runBlocking(Dispatchers.IO) {
        val repository = (applicationContext as AulaClaraApplication).agendaRepository
        val state = withTimeoutOrNull(15_000) { repository.agenda.first { it.loaded } } ?: return@runBlocking Result.retry()
        if (state.session?.email != inputData.getString("email") || !state.preferences.reminders) return@runBlocking Result.success()
        val delivery = state.deliveries.find { it.id == inputData.getLong("deliveryId", -1) }
            ?.takeIf { !it.completed && it.due.isAfter(LocalDateTime.now()) } ?: return@runBlocking Result.success()
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(applicationContext,
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return@runBlocking Result.success()
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Entregas acad�micas", NotificationManager.IMPORTANCE_DEFAULT))
        val intent = PendingIntent.getActivity(applicationContext, delivery.id.toInt(), Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(delivery.id.toInt(), NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground).setContentTitle(delivery.title)
            .setContentText("Entrega: ${delivery.due.toLocalDate()} a las ${delivery.due.toLocalTime()}")
            .setContentIntent(intent).setAutoCancel(true).build())
        Result.success()
    }
}
