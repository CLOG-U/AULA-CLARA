package ec.edu.aulaclara.data

import java.time.LocalDateTime
import org.junit.Assert.*
import org.junit.Test

class ReminderPolicyTest {
    @Test fun remindersSkipCompletedAndLateItemsAndUse24HoursBeforeDue() {
        val now = LocalDateTime.of(2026, 12, 6, 10, 0)
        val item = Delivery(1, "Proyecto", 1, 1, now.plusHours(25))
        assertEquals(3_600_000L, reminderDelay(item, now))
        assertNull(reminderDelay(item.copy(completed = true), now))
        assertNull(reminderDelay(item.copy(due = now.plusHours(24)), now))
        assertNull(reminderDelay(item.copy(due = now.plusHours(2)), now))
        assertNull(reminderDelay(item.copy(due = now.minusHours(2)), now))
    }
}
