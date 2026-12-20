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

internal val initialStates = setOf("created", "created_from_request_user", "created_from_ticket_user")
internal val activeOwners = setOf("assigned", "at_work", "paused", "ready_for_review")
internal val completed = setOf("executed", "confirmed_by_user")
internal val terminal = completed + setOf("rejected", "cancelled", "cancelled_by_user", "suspended")
internal fun statusName(code: String) = when (code) {
    in initialStates -> "Новая"
    "accepted" -> "Принята"
    "deferred" -> "Отложена"
    "assigned" -> "Назначена"
    "at_work" -> "В работе"
    "paused" -> "Приостановлена"
    "ready_for_review" -> "Ожидает подтверждения"
    "executed" -> "Исполнена"
    "confirmed_by_user" -> "Подтверждена клиентом"
    "suspended" -> "Приостановлено обслуживание"
    "rejected" -> "Отклонена"
    "cancelled", "cancelled_by_user" -> "Отменена"
    else -> throw InvalidData()
}

internal enum class Board(val title: String, val short: String = title) {
    MINE("Назначены"), WORK("В работе"), REVIEW("Ожидают подтверждения", "Проверка"),
    INBOX("Входящие"), HISTORY("История")
}

internal data class Entry(
    val id: Long, val code: String, val actor: Long, val at: Instant, val text: String,
    val executor: Long = 0, val remote: Boolean = false,
    val start: Instant? = null, val end: Instant? = null, val duration: Long = 0
)

internal data class Ticket(
    val id: Long, val client: Long, val contact: Long, val title: String, val description: String,
    val urgency: Urgency, val planned: Instant?, val created: Instant, val finished: Instant?,
    val department: Long, val owner: Long, val lastOwner: Long, val recommended: Boolean,
    val seconds: Long, val events: List<Entry>, val comments: List<Entry>
) {
    val code get() = events.last().code
    val state get() = statusName(code)
    val closed get() = code in terminal
    val instructions get() = if (owner == 0L) "" else events.last { it.code == "assigned" }.text
    val result: String get() {
        val i = events.indexOfLast { it.code == "ready_for_review" }
        if (i < 0) return ""
        val prior = events.getOrNull(i - 1)
        return events[i].text.ifBlank {
            prior?.takeIf { it.code == "at_work" && (it.duration > 0 || it.start != null && it.end != null) }?.text.orEmpty()
        }
    }
}

internal val queueOrder = compareBy<Ticket>(
    { it.urgency != Urgency.URGENT }, { it.planned == null }, { it.planned }, { it.id }
)
internal fun JsonObject.flag(key: String): Boolean =
    getValue(key).jsonPrimitive.let { if (it.isString) throw InvalidData() else it.boolean }
private fun JsonObject.moment(key: String) = when (get(key)) {
    null, JsonNull -> null
    else -> Instant.parse(string(key))
}

internal fun JsonObject.parseTicket(requested: Long? = null): Ticket {
    val id = number("ticket_id")
    checkData(id > 0 && (requested == null || requested == id))
    fun entries(key: String) = getValue(key).jsonArray.map {
        val row = it.jsonObject
        val status = key == "statuses"
        Entry(row.number("id"), if (status) row.string("status") else "",
            row.number("actor_id"), Instant.parse(row.string("date_created")), row.string("comment"),
            if (status) row.number("executor_id") else 0,
            row["work_is_remote"]?.jsonPrimitive?.booleanOrNull ?: false,
            row.moment("actual_started_at"), row.moment("actual_finished_at"),
            row["duration"]?.jsonPrimitive?.contentOrNull?.let { value ->
                value.toDoubleOrNull()?.toLong() ?: java.time.Duration.parse(value).seconds
            } ?: 0)
    }
    val events = entries("statuses")
    checkData(events.isNotEmpty() && events.all { it.id > 0 } &&
        events.zipWithNext().all { (a,b) -> a.id < b.id })
    events.forEach { statusName(it.code) }
    val code = events.last().code
    val owner = number("current_executor_id")
    checkData(flag("is_closed") == (code in terminal) && (owner > 0) == (code in activeOwners))
    if (owner > 0) {
        val assignment = events.asReversed().takeWhile { it.code in activeOwners }
            .firstOrNull { it.code == "assigned" }
        checkData(assignment?.executor == owner)
    }
    checkData(number("client_id") > 0 && string("text_of_ticket").isNotBlank())
    return Ticket(id, number("client_id"), number("contact_user_id"), string("text_of_ticket"),
        string("description"), Urgency.valueOf(string("urgency").uppercase()), moment("planned_at"),
        Instant.parse(string("date_created")), moment("date_finished"), number("department_id"),
        owner, number("last_executor_id"), flag("remote_work_recommended"), number("time_spent"),
        events, entries("comments"))
}

internal data class Organization(val name: String, val address: String)
internal data class Contact(val name: String, val phone: String)
internal data class Choice(val id: Long, val name: String, val department: Long = 0, val enabled: Boolean = true,
                           val hint: String = "", val ambiguous: Boolean = false)

internal const val ADMIN = "admin.view"
internal const val DEPT = "department.view"
internal const val OP = "ticket.operation"
internal const val CREATE = "ticket.created"
internal const val ACCEPT = "ticket.accepted"
internal const val ASSIGN = "ticket.assign_executor"
internal const val RECOMMEND = "ticket.set_remote_recommendation"
internal const val WORK = "ticket.at_work"
internal const val REMOTE = "ticket.at_work_remote"
internal const val RETRO = "ticket.at_work_retrospective"
internal const val EXECUTE = "ticket.executed"

internal enum class Action(val label: String, val path: String) {
    NEW("Принять заявку", ""), ACCEPTED("Принять", "accept"), TEAM("Сохранить отдел", "department"),
    GIVE("Назначить исполнителя", "executor"), REPLACE("Сменить исполнителя", "executor"),
    NOTE("Добавить комментарий", "comments"), START("Взять в работу", "start-work"),
    DISTANT("Взять удалённо", "start-remote-work"), PAUSE("Приостановить", "pause-work"),
    RESUME("Продолжить", "resume-work"), FINISH("Завершить работу", "finish-work"),
    RECORD("Учесть работу задним числом", "complete-work-retroactively"),
    CONFIRM("Подтвердить выполнение", "execute")
}

internal data class Actor(
    val id: Long = 0, val rights: Set<String> = emptySet(), val department: Long = 0,
    val reports: Set<Long> = emptySet()
) {
    operator fun contains(right: String) = right in rights
    val canCreate get() = VIEW in this && (CREATE in this || OP in this)
    fun confirms(t: Ticket) = EXECUTE in this ||
        (t.owner == id && "ticket.executed.own" in this) ||
        (department > 0 && t.department == department && "ticket.executed.department" in this)

    fun sees(t: Ticket, board: Board): Boolean = VIEW in this && when (board) {
        Board.MINE -> t.owner == id && t.code == "assigned"
        Board.WORK -> t.owner == id && t.code in setOf("at_work", "paused")
        Board.REVIEW -> t.code == "ready_for_review" && (t.owner == id || t.owner in reports)
        Board.INBOX -> !t.closed && t.events.any { it.code == "accepted" && it.actor == id }
        Board.HISTORY -> department > 0 && t.department == department && t.code in completed
    }

    fun canPick(t: Ticket, employee: Long) = employee > 0 && t.owner != employee &&
        if (employee == id) REMOTE in this && t.recommended && t.code == "accepted"
        else ASSIGN in this

    fun actions(t: Ticket): Set<Action> = buildSet {
        if (VIEW !in rights || t.closed) return@buildSet
        if (OP in rights) add(Action.NOTE)
        if (ACCEPT in rights && t.code in initialStates) add(Action.ACCEPTED)
        val own = t.owner == id
        if (ADMIN in rights && (t.department > 0 || OP in rights && DEPT in rights)) {
            if (t.code in setOf("accepted", "deferred") && (ASSIGN in rights || canPick(t, id)))
                add(Action.GIVE)
            if (ASSIGN in rights && t.owner > 0 && !(own && t.code == "at_work"))
                add(Action.REPLACE)
        }
        if (t.code == "ready_for_review" && confirms(t)) add(Action.CONFIRM)
        if (!own) return@buildSet
        when (t.code) {
            "assigned" -> {
                if (WORK in rights) add(Action.START)
                else if (REMOTE in rights && t.recommended) add(Action.DISTANT)
                if (RETRO in rights) add(Action.RECORD)
            }
            "at_work" -> if (WORK in rights || REMOTE in rights && t.events.last().remote) {
                add(Action.PAUSE)
                add(Action.FINISH)
            }
            "paused" -> if (WORK in rights || REMOTE in rights && t.recommended) add(Action.RESUME)
        }
    }
}
