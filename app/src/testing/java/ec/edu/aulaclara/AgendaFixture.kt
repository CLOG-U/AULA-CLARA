package ec.edu.aulaclara

import ec.edu.aulaclara.data.AgendaRepository
import ec.edu.aulaclara.data.Delivery
import ec.edu.aulaclara.data.InstitutionalProfile
import java.time.LocalDateTime
import java.util.UUID

internal suspend fun AgendaRepository.openTestAgenda(name: String = "Carlos Ortiz", withDeliveries: Boolean = true) {
    val id = UUID.randomUUID().toString()
    signInInstitutional(InstitutionalProfile(id, name, "estudiante", null))
    if (withDeliveries) {
        val subjects = listOf("Diseño de apps", "Bases de datos", "Interacción", "Estadística")
        subjects.forEachIndexed { color, title -> saveCatalogItem(null, false, title, color) }
        val saved = agenda.value
        val project = saved.types.first { it.name == "Proyecto" }.id
        val reading = saved.types.first { it.name == "Lectura" }.id
        val today = LocalDateTime.now()
        listOf("Maquetado móvil", "Informe de bases", "Lectura unidad 3").forEachIndexed { index, title ->
            val subject = saved.subjects.first { it.name == subjects[index] }.id
            saveDelivery(Delivery(0, title, subject, if (index == 2) reading else project, today.plusDays(2L * index + 1)))
        }
    }
}
