package ec.edu.aulaclara.data

import java.time.Duration
import java.time.LocalDateTime

/** Do not send retroactive reminders, or reminders for completed deliveries. */
internal fun reminderDelay(delivery: Delivery, now: LocalDateTime): Long? {
    if (delivery.completed) return null
    val delay = Duration.between(now, delivery.due.minusHours(24)).toMillis()
    return delay.takeIf { it > 0 }
}
