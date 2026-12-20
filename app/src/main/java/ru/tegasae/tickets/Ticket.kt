package ru.tegasae.tickets

import java.time.Instant
import kotlinx.serialization.json.*

internal class InvalidData : Exception()
internal fun checkData(ok: Boolean) { if (!ok) throw InvalidData() }

internal inline fun <T> decoded(block: () -> T): T = try {
    block()
} catch (_: RuntimeException) {
    throw InvalidData()
}

internal fun JsonObject.string(key: String): String {
    val field = get(key) as? JsonPrimitive ?: throw InvalidData()
    checkData(field.isString)
    return field.content
}

internal fun JsonObject.number(key: String): Long {
    val field = get(key) as? JsonPrimitive ?: throw InvalidData()
    checkData(!field.isString)
    return field.longOrNull?.takeIf { it >= 0 } ?: throw InvalidData()
}

internal enum class Urgency(val label: String) {
    URGENT("Срочно"), NORMAL("Обычная"), MAINTENANCE("Обслуживание")
}

private val activeStates = mapOf(
    "assigned" to "Назначена мне",
    "at_work" to "В работе",
    "paused" to "Работа приостановлена",
    "ready_for_review" to "Ожидает проверки",
)

internal data class Ticket(
    val id: Long,
    val client: Long,
    val contact: Long,
    val title: String,
    val description: String,
    val state: String,
    val urgency: Urgency,
    val planned: Instant?,
    val instructions: String,
)

internal val queueOrder = compareBy<Ticket>(
    { it.urgency != Urgency.URGENT }, { it.planned == null }, { it.planned }, { it.id }
)

// Null means a valid ticket no longer assigned to this employee.
internal fun JsonObject.ticket(employee: Long, requested: Long? = null): Ticket? {
    val id = number("ticket_id")
    checkData(id > 0 && (requested == null || requested == id))
    if (number("current_executor_id") != employee) return null
    val history = getValue("statuses").jsonArray.map { it.jsonObject }
    checkData(history.isNotEmpty() && history.zipWithNext().all { (a,b) -> a.number("id") < b.number("id") })
    val state = activeStates[history.last().string("status")] ?: throw InvalidData()
    val assignment = history.asReversed().first {
        checkData(it.number("id") > 0 && it.string("status") in activeStates)
        it.string("status") == "assigned"
    }
    checkData(assignment.number("executor_id") == employee)
    val client = number("client_id")
    val title = string("text_of_ticket")
    checkData(client > 0 && title.isNotBlank())
    return Ticket(
        id, client, number("contact_user_id"), title, string("description"), state,
        Urgency.valueOf(string("urgency").uppercase()),
        when (get("planned_at")) {
            null, JsonNull -> null
            else -> Instant.parse(string("planned_at"))
        },
        assignment.string("comment")
    )
}

internal data class Organization(val name: String, val address: String)
internal data class Contact(val name: String, val phone: String)
