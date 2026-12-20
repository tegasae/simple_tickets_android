package ru.tegasae.tickets

import java.time.*
import java.util.UUID
import kotlinx.serialization.json.*

internal class LookupFailed(val reason: String) : Exception()
internal class Rejected : Exception()
internal class Obsolete : Exception()
internal class Uncertain : Exception()
internal class Changed : Exception()
internal class NoDepartment : Exception()
internal class Partial(val failure: Exception) : Exception()

internal fun Session.actor(local: Boolean, departmentRequired: Boolean = true): Actor {
    val dept = if (departmentRequired && allowed(ADMIN)) directory {
        decoded {
            val profile = read("/admin/admins/$employee", ADMIN).jsonObject
            checkData(profile.number("employee_id") == employee && profile.flag("enabled"))
            profile.number("department_id")
        }
    } ?: 0 else 0
    awaitAccess()
    return Actor(employee, grants, if (allowed(ADMIN)) dept else 0,
        if (local && employee == 7L && ADMIN in grants && "ticket.executed.department" in grants) setOf(8L) else emptySet())
}

internal enum class Catalog(val right: String, val path: String, val key: String) {
    CLIENTS(CLIENT, "clients", "client_id"), TEAMS(DEPT, "departments", "department_id"),
    STAFF(ADMIN, "admins", "employee_id"), CONTACTS(USER, "users", "employee_id")
}

internal fun Session.choices(kind: Catalog, client: Long = 0, enabledOnly: Boolean = true): List<Choice> = decoded {
    val contacts = kind == Catalog.CONTACTS
    val path = "/admin/${kind.path}/" + if (contacts) "client/$client" else ""
    read(path, kind.right).jsonArray.mapNotNull {
        val row = it.jsonObject
        if (contacts && row.number("client_id") != client || enabledOnly && !row.flag("enabled")) null
        else Choice(row.number(kind.key), if (kind.key == "employee_id")
            (row.string("first_name") + " " + row.string("last_name")).trim() else row.string("name"),
            if (kind == Catalog.STAFF) row.number("department_id") else 0, row.flag("enabled"),
            when (kind) {
                Catalog.CLIENTS -> row.optionalText("address")
                Catalog.STAFF -> row.optionalText("job_title")
                Catalog.CONTACTS -> listOf(row.optionalText("phone"), row.optionalText("email"))
                    .filter(String::isNotEmpty).joinToString(" · ")
                Catalog.TEAMS -> ""
            })
    }.also { rows -> checkData(rows.all { it.id > 0 } && rows.distinctBy { it.id }.size == rows.size) }
}

private fun JsonObject.optionalText(key: String) =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()

private const val ROOT = "/admin/tickets/"
internal fun Session.choice(kind: Catalog, id: Long): Choice = decoded {
    val row = try {
        read("/admin/${kind.path}/$id", kind.right).jsonObject
    } catch (e: Forbidden) {
        if (!allowed(VIEW)) throw e
        throw LookupFailed("Доступ к справочнику запрещён.")
    } catch (e: HttpFailure) {
        if (e.status != 404) throw e
        throw LookupFailed("Запись в справочнике не найдена.")
    }
    checkData(row.number(kind.key) == id)
    if (kind == Catalog.STAFF) Choice(id, (row.string("first_name") + " " + row.string("last_name")).trim(),
        row.number("department_id"), row.flag("enabled"))
    else Choice(id, row.string("name"), enabled = row.flag("enabled"))
}

private fun Session.history(client: Long, who: Actor, progress: (List<Ticket>) -> Unit): List<Ticket> = buildList {
    var cursor = 0L
    while (true) {
        val page = read("${ROOT}by-client/$client/page?limit=30&after_ticket_id=$cursor").jsonObject
        val rows = page.getValue("items").jsonArray.map { it.jsonObject.parseTicket() }
        checkData(rows.all { it.client == client && it.id > cursor } && rows.zipWithNext().all { (a,b) -> a.id < b.id })
        addAll(rows)
        if (page.getValue("next_after_ticket_id") == JsonNull) break
        val next = page.number("next_after_ticket_id")
        checkData(next > cursor && rows.lastOrNull()?.id == next)
        cursor = next
        val allowed = filter { who.sees(it, Board.HISTORY) }
        if (allowed.isNotEmpty() && rows.any { who.sees(it, Board.HISTORY) })
            progress(allowed.sortedByDescending { it.finished ?: it.created })
    }
}

internal fun Session.board(who: Actor, board: Board, client: Long, progress: (List<Ticket>) -> Unit = {}): Session.Queue = decoded {
    var incomplete = false
    val all = when {
        board == Board.HISTORY -> {
            if (who.department == 0L || !allowed(ADMIN)) throw NoDepartment()
            if (client > 0) history(client, who, progress)
            else read("${ROOT}by-department/${who.department}").jsonArray.map { it.jsonObject.parseTicket() }
        }
        board == Board.INBOX || board == Board.REVIEW && who.reports.isNotEmpty() ->
            read("${ROOT}open").jsonArray.map { it.jsonObject.parseTicket() }
        else -> mine().also { incomplete = it.incomplete }.rows
    }
    checkData(all.distinctBy { it.id }.size == all.size)
    val filtered = all.filter { who.sees(it, board) && (client == 0L || it.client == client) }
    Session.Queue(if (board == Board.HISTORY) filtered.sortedByDescending { it.finished ?: it.created }
        else filtered.sortedWith(queueOrder), incomplete)
}

internal data class Command(
    val action: Action, val ticket: Ticket? = null, val text: String = "",
    val team: Long = ticket?.department ?: 0, val executor: Long = 0, val remote: Boolean = false,
    val client: Long = 0, val contact: Long = 0, val title: String = "", val description: String = "",
    val urgency: Urgency = Urgency.NORMAL, val planned: LocalDate? = null,
    val duration: Long? = null, val start: Instant? = null, val end: Instant? = null
) {
    val key = if (action == Action.NEW || action == Action.NOTE) UUID.randomUUID().toString() else null
    fun validTime(now: Instant) = if (duration != null)
        duration > 0 && start == null && end == null
    else start != null && end != null && end > start && end <= now && Duration.between(start, end).seconds > 0

    fun payload() = buildJsonObject {
        checkData(text.trim().length <= 1000 && (action != Action.NOTE || text.isNotBlank()))
        if (action != Action.TEAM) put("comment", text.trim())
        when (action) {
            Action.NEW -> {
                checkData(client > 0 && title.trim().length in 2..4000 && description.length <= 4000)
                put("client_id", client); put("contact_user_id", contact)
                put("department_id", team); put("text_of_ticket", title.trim())
                put("description", description.trim()); put("urgency", urgency.name.lowercase())
                if (remote) put("remote_work_recommended", true)
                if (planned != null) {
                    checkData(planned >= LocalDate.now(ZoneOffset.UTC))
                    put("planned_at", planned.atTime(12, 0).toInstant(ZoneOffset.UTC).toString())
                }
            }
            Action.TEAM -> put("department_id", team)
            Action.GIVE, Action.REPLACE -> put("executor_id", executor)
            Action.RESUME, Action.START -> put("work_is_remote", remote)
            Action.RECORD -> {
                checkData(validTime(Instant.now()))
                put("work_is_remote", remote)
                if (duration != null) put("duration", duration)
                else {
                    put("actual_started_at", start.toString())
                    put("actual_finished_at", end.toString())
                }
            }
            else -> Unit
        }
    }

    fun matches(t: Ticket, employee: Long): Boolean {
        val old = ticket
        if (old != null && action !in setOf(Action.NOTE, Action.TEAM)) {
            if (t.events.take(old.events.size) != old.events) return false
            val added = t.events.drop(old.events.size)
            if (added.size != (if (action == Action.RECORD) 2 else 1) ||
                added.any { it.actor != employee } || added.first().text != text.trim()) return false
            val event = added.first()
            if (action == Action.RECORD && (event.code != "at_work" || event.remote != remote ||
                event.start != start || event.end != end || duration != null && event.duration != duration)) return false
            if (action in setOf(Action.START, Action.RESUME, Action.DISTANT) &&
                event.remote != (remote || action == Action.DISTANT)) return false
        }
        return matchesState(t, employee)
    }

    private fun matchesState(t: Ticket, employee: Long): Boolean = when (action) {
        Action.NEW -> t.events.all { it.actor == employee } && t.title == title.trim() &&
            t.client == client && t.owner == 0L && t.events.map { it.code } in
            listOf(listOf("created"), listOf("created", "accepted"))
        Action.NOTE -> t.comments.any { it.actor == employee && it.text == text.trim() && ticket!!.comments.none { old -> old.id == it.id } }
        Action.ACCEPTED -> t.code == "accepted" && t.owner == 0L
        Action.GIVE, Action.REPLACE -> t.code == "assigned" && t.owner == executor && t.department == team
        Action.TEAM -> t.department == team
        Action.START, Action.DISTANT, Action.RESUME -> t.code == "at_work" && t.owner == employee
        Action.PAUSE -> t.code == "paused" && t.owner == employee
        Action.FINISH, Action.RECORD -> t.code == "ready_for_review" && t.owner == employee
        Action.CONFIRM -> t.code == "executed"
    }
}

private fun Session.commit(command: Command, expected: Long): Ticket {
    val path = ROOT + (command.ticket?.let { "${it.id}/${command.action.path}" } ?: "")
    val response = write(path, command.payload(), command.key, expected)
    return try {
        response.parseTicket(command.ticket?.id).also { checkData(command.matches(it, employee)); ActionTrace.current.get()?.confirmed() }
    } catch (_: Exception) { throw Uncertain() }
}

internal fun Session.submit(cmd: Command, local: Boolean): Ticket {
    ActionTrace.current.get()?.stage = ActionTrace.Stage.CHECK
    updateRights()
    val expected = revision
    val old = cmd.ticket
    if (old == null) {
        val who = Actor(employee, grants)
        if (cmd.action != Action.NEW || !who.canCreate || CLIENT !in who ||
            cmd.remote && RECOMMEND !in who || cmd.contact > 0 && USER !in who ||
            cmd.team > 0 && DEPT !in who) throw Changed()
        return commit(cmd, expected)
    }
    val current = ticket(old.id)
    val who = actor(local, cmd.action == Action.CONFIRM)
    if (current.copy(seconds = old.seconds) != old || cmd.action !in who.actions(current) ||
        cmd.action == Action.RESUME && WORK !in who && !cmd.remote) throw Changed()
    if (cmd.action == Action.GIVE || cmd.action == Action.REPLACE) {
        if (cmd.team <= 0 || !who.canPick(current, cmd.executor) ||
            !choice(Catalog.STAFF, cmd.executor).let { it.enabled && it.department == cmd.team }) throw Changed()
        if (cmd.team != old.department) {
            if (cmd.action != Action.GIVE || OP !in grants || DEPT !in grants ||
                !choice(Catalog.TEAMS, cmd.team).enabled) throw Changed()
            val saved = commit(Command(Action.TEAM, old, team = cmd.team), expected)
            try {
                if (saved.copy(department = old.department, seconds = old.seconds) != old) throw Changed()
                return submit(cmd.copy(ticket = saved), local)
            } catch (e: Exception) { throw Partial(e) }
        }
    }
    if (grants != who.rights) throw Changed()
    return commit(cmd, expected)
}
