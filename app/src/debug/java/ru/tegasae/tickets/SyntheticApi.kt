package ru.tegasae.tickets

import java.net.URLDecoder
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.*

/** All identifiers and events here are local examples. No password is stored or recorded. */
internal class SyntheticApi(private val now: () -> Instant = Instant::now) {
    private class Account(val scenario: String, val id: Long) {
        val visits = AtomicInteger()
    }
    private class Grant(val actor: Account, val expires: Instant)
    private val access = ConcurrentHashMap<String, Grant>()
    private val refresh = ConcurrentHashMap<String, Account>()
    private val plan = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MINUTES)

    private fun issue(actor: Account): Reply {
        val claims = """{"sub":"${actor.id}","subject_type":"admin"}"""
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(claims.encodeToByteArray())
        val token = "${UUID.randomUUID()}.$payload.${UUID.randomUUID()}"
        val key = UUID.randomUUID().toString()
        access.entries.removeIf { it.value.expires <= now() }
        access[token] = Grant(actor, now().plusSeconds(300))
        refresh[key] = actor
        return Reply(200, buildJsonObject {
            put("access_token", token)
            put("refresh_token", key)
            put("expires_in", 300)
            put("scope", "")
            put("token_type", "bearer")
        }.toString())
    }

    fun respond(q: Query): Reply? = try {
        handle(q)
    } catch (_: IllegalArgumentException) { Reply(400) }

    @Synchronized private fun handle(q: Query): Reply? {
        if (q.path == "/health") return Reply(200, """{"status":"ok"}""")
        if (q.method == "POST" && q.path.startsWith("/auth/")) {
            val type = q.headers["content-type"]?.substringBefore(';')
            if (q.path == "/auth/admin/login") {
                if (type != "application/x-www-form-urlencoded") return Reply(400)
                val form = q.body.split('&').associate {
                    it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
                }
                val scenario = form["username"] ?: return Reply(400)
                if (scenario !in listOf("7","8","empty","denied","service","offline","move","limited","create","partial","busy","nodept","assign","own") ||
                    form["password"].isNullOrBlank()) return Reply(401)
                if (scenario == "move") data[42] = seed(42, "assigned")
                return issue(Account(scenario, if (scenario == "8") 8L else 7L))
            }
            if (type != "application/json" || q.path !in listOf("/auth/admin/refresh", "/auth/admin/logout")) return Reply(400)
            val key = Json.parseToJsonElement(q.body).jsonObject["refresh_token"]?.jsonPrimitive?.content
                ?: return Reply(400)
            val actor = refresh.remove(key) ?: return Reply(401)
            return if (q.path.endsWith("/refresh")) issue(actor)
            else Reply(200, """{"message":"Logged out successfully"}""")
        }
        val grant = access[q.headers["authorization"]?.removePrefix("Bearer ")] ?: return Reply(401)
        if (grant.expires <= now()) return Reply(401)
        val login = grant.actor
        val mode = login.scenario
        val me = login.id
        val full = setOf(VIEW, ADMIN, DEPT, CLIENT, USER, OP, CREATE, ACCEPT, ASSIGN,
            RECOMMEND, REMOTE, WORK, RETRO, "ticket.executed.own", "ticket.executed.department")
        val rights = when (mode) {
            "denied" -> emptySet()
            "limited" -> setOf(VIEW, CLIENT, ACCEPT, CREATE, WORK)
            "create" -> full - ACCEPT - ASSIGN - REMOTE
            "assign" -> full - OP - DEPT
            "own", "8" -> full - "ticket.executed.department"
            else -> full
        }
        val dept = if (mode == "nodept") 0L else 1L
        val who = Actor(me, rights, dept)
        if (q.path == "/admin/admins/permissions") return Reply(200, buildJsonObject {
            put("permissions", JsonArray(rights.map(::JsonPrimitive)))
        }.toString())
        if (VIEW !in rights) return Reply(403)
        if (q.method != "GET") {
            val key = q.headers["idempotency-key"]?.let { "$me|${q.path}|$it" }
            if (q.method == "POST" && key == null) return Reply(400)
            if (key != null) replies[key]?.let { return if (it.first == q.body) it.second else Reply(409) }
            val answer = change(q, who, mode == "partial")
            if (key != null && answer.code in 200..201) replies[key] = q.body to answer
            return answer
        }
        val clients = (1L..if (mode == "busy") 32L else 2L).map { id ->
            buildJsonObject {
                put("client_id", id); put("enabled", true)
                put("name", when (id) {
                    1L -> "Учебный центр «Север»"
                    2L -> "Учебный центр «Юг»"
                    else -> "Объект №$id"
                })
                put("address", if (id == 1L) "Садовая, 8" else "Парковая, $id")
            }
        }
        val rows = data.values.toList()
        fun list(tickets: List<Ticket>) = Reply(200, JsonArray(tickets.map { it.json() }).toString())
        val path = q.path.substringBefore('?')
        val id = path.substringAfterLast('/').toLongOrNull()
        return when {
            path == "/admin/admins/$me" -> Reply(200, person(me, dept).toString())
            path.startsWith("/admin/admins/") && id != null && id in 7..10 ->
                Reply(200, person(id, if (id == 10L) 2 else 1).toString())
            path.startsWith("/admin/departments/") && id != null && id in 1..2 -> Reply(200, buildJsonObject {
                put("department_id", id); put("name", if (id == 1L) "Сервис" else "Сети"); put("enabled", true)
            }.toString())
            path == "/admin/admins/" -> Reply(200, JsonArray((7L..10L).map { person(it, if (it == 10L) 2 else 1) }).toString())
            path == "/admin/departments/" -> Reply(200, """[{"department_id":1,"name":"Сервис","enabled":true},{"department_id":2,"name":"Сети","enabled":true}]""")
            path == "/admin/clients/" -> Reply(200, JsonArray(clients).toString())
            path.startsWith("/admin/clients/") -> clients.find { it.number("client_id") == id }
                ?.let { Reply(200, it.toString()) } ?: Reply(404)
            path.startsWith("/admin/users/") -> {
                if (USER !in rights) return Reply(403)
                val multiple = "/client/" in path
                val c = if (multiple) requireNotNull(id) else requireNotNull(id) - 11
                val contact = buildJsonObject {
                    put("employee_id", c + 11); put("client_id", c); put("enabled", true)
                    put("first_name", "Дежурный"); put("last_name", "филиала"); put("phone", "000-00-00")
                }
                Reply(200, if (!multiple) contact.toString() else "[$contact]")
            }
            path == "/admin/tickets/by-executor/$me" -> {
                if (mode == "offline" && login.visits.getAndIncrement() == 0) return null
                val own = rows.filter { it.owner == me }
                list(when (mode) {
                    "empty" -> emptyList()
                    "service" -> own.filter { it.id == 26L }
                    "busy" -> own + (3L..32L).map { seed(100 + it, "assigned").copy(client = it) }
                    else -> own
                })
            }
            path == "/admin/tickets/open" -> list(rows.filterNot { it.closed })
            path.startsWith("/admin/tickets/by-department/") -> list(rows.filter { it.department == id })
            path.endsWith("/page") -> {
                val c = path.substringBeforeLast('/').substringAfterLast('/').toLong()
                val cursor = q.path.substringAfter("after_ticket_id=").toLong()
                val matching = rows.filter { it.client == c && it.id > cursor }.sortedBy { it.id }
                Reply(200, buildJsonObject {
                    put("items", JsonArray(matching.take(2).map { it.json() }))
                    put("next_after_ticket_id", if (matching.size > 2) JsonPrimitive(matching[1].id) else JsonNull)
                }.toString())
            }
            path.startsWith("/admin/tickets/") && id != null -> {
                if (mode == "move" && id == 42L && login.visits.incrementAndGet() > 1)
                    data[id] = seed(id, "assigned", 8)
                val item = data[id] ?: if (mode == "busy" && id in 103..132)
                    seed(id, "assigned").copy(client = id - 100) else return Reply(404)
                Reply(200, item.json().toString())
            }
            else -> Reply(404)
        }
    }

    private fun person(id: Long, team: Long) = buildJsonObject {
        put("employee_id", id); put("department_id", team); put("enabled", true)
        put("first_name", listOf("Сергей", "Анна", "Иван", "Мария")[(id - 7).toInt()])
        put("last_name", listOf("Орлов", "Волкова", "Громов", "Шилова")[(id - 7).toInt()])
    }

    private val replies = mutableMapOf<String, Pair<String, Reply>>()
    private val data = listOf(
        seed(18, "assigned"), seed(26, "assigned"), seed(42, "assigned"),
        seed(39, "assigned", 8), seed(40, "assigned", 8), seed(46, "accepted"),
        seed(47, "created_from_ticket_user"), seed(37, "at_work"), seed(34, "at_work"),
        seed(24, "paused"), seed(31, "ready_for_review"), seed(30, "ready_for_review", 8),
        seed(21, "confirmed_by_user"), seed(19, "executed", 8), seed(14, "executed"),
        seed(11, "executed", 10), seed(10, "ready_for_review", 9)
    ).associateBy { it.id }.toMutableMap()

    private fun seed(id: Long, code: String, executor: Long = 7): Ticket {
        val instant = now().minusSeconds(86400)
        val events = mutableListOf<Entry>()
        fun add(s: String, text: String = "", by: Long = executor, to: Long = 0) {
            events.add(Entry(events.size + 1L, s, by, instant.plusSeconds(events.size * 600L), text, to))
        }
        add(if (code in initialStates) code else "created", by = 7)
        if (code !in initialStates) add("accepted", by = if (id in listOf(42L, 46L, 40L, 31L)) 7 else 9)
        if (code in activeOwners || code in completed) {
            add("assigned", "Старое место выезда", 9, 9)
            add("assigned", if (id == 42L && executor == 7L)
                "Выезд в филиал, Лесная, 24. Вход со двора." else "", 9, executor)
            if (code != "assigned") add("at_work")
            if (code == "paused") add("paused", "Ждём доступ в помещение")
            if (code == "ready_for_review" || code in completed) add("ready_for_review", "Связь восстановлена")
            if (code == "executed") add("executed")
            if (code == "confirmed_by_user") add(code, by = 0)
        }
        val client = if (id in listOf(42L, 26L, 46L, 40L, 21L, 19L, 11L)) 1L else 2L
        return Ticket(id, client, client + 11, when (id.toInt()) {
            42 -> "Не работает камера"
            26 -> "Плановая проверка датчиков"
            39 -> "Настроить рабочее место"
            46 -> "Нет связи с кассой"
            47 -> "Обращение из личного кабинета"
            31 -> "Заменить блок питания"
            30 -> "Восстановить доступ к сети"
            24 -> "Обновить прошивку"
            37 -> "Проверить сигнализацию"
            34 -> "Настроить маршрутизатор"
            else -> "Проверить подключение"
        }, if (id == 42L) "Нет изображения у входа. Проверить питание камеры."
            else "Связаться с дежурным перед выездом.",
            when (id) { 42L -> Urgency.URGENT; 26L -> Urgency.MAINTENANCE; else -> Urgency.NORMAL },
            if (id == 42L || id == 26L) plan else null, instant, if (code in completed) events.last().at else null,
            when (id) { 11L -> 2; 46L, 47L -> 0; else -> 1 },
            if (code in activeOwners) executor else 0, if (events.size >= 4) executor else 0,
            id == 18L, if (events.size >= 6) 600 else 0, events,
            if (id == 42L) listOf(Entry(1, "", 9, instant, "Проверить разъём питания")) else emptyList())
    }

    private fun change(q: Query, who: Actor, partial: Boolean): Reply {
        val b = Json.parseToJsonElement(q.body).jsonObject
        val at = now()
        val note = b["comment"]?.jsonPrimitive?.content.orEmpty()
        val me = who.id
        val updated = if (q.path == "/admin/tickets/") {
            if (!who.canCreate || q.method != "POST") return Reply(403)
            val events = mutableListOf(Entry(1, "created", me, at, ""))
            if (ACCEPT in who) events.add(Entry(2, "accepted", me, at, note))
            Ticket(data.keys.max() + 1, b.number("client_id"), b.number("contact_user_id"),
                b.string("text_of_ticket"), b.string("description"), Urgency.valueOf(b.string("urgency").uppercase()),
                b["planned_at"]?.let { Instant.parse(b.string("planned_at")) }, at, null, b.number("department_id"),
                0, 0, b["remote_work_recommended"]?.jsonPrimitive?.boolean ?: false, 0, events, if (note.isBlank()) emptyList() else listOf(Entry(1, "", me, at, note)))
        } else {
            val id = q.path.substringBeforeLast('/').substringAfterLast('/').toLongOrNull() ?: return Reply(400)
            val t = data[id] ?: return Reply(404)
            val suffix = q.path.substringAfterLast('/')
            val action = if (suffix == "department" && OP in who && t.code in listOf("accepted", "deferred"))
                Action.TEAM else who.actions(t).firstOrNull { it.path == suffix } ?: return Reply(403)
            if (q.method != (if (action == Action.NOTE) "POST" else "PATCH")) return Reply(405)
            val count = t.events.last().id + 1
            fun event(code: String, executor: Long = 0, remote: Boolean = false) =
                Entry(count, code, me, at, note, executor, remote)
            fun spent() = t.seconds + java.time.Duration.between(t.events.last().at, at).seconds.coerceAtLeast(0)
            when (action) {
                Action.TEAM -> t.copy(department = b.number("department_id"))
                Action.NOTE -> t.copy(comments = t.comments + Entry(t.comments.size + 1L, "", me, at, note))
                Action.ACCEPTED -> t.copy(events = t.events + event("accepted"))
                Action.GIVE, Action.REPLACE -> {
                    val to = b.number("executor_id")
                    if (partial || !who.canPick(t, to) || to !in 7L..10L ||
                        t.department != (if (to == 10L) 2L else 1L)) return Reply(403)
                    t.copy(events = t.events + event("assigned", to), owner = to, lastOwner = to)
                }
                Action.START, Action.RESUME, Action.DISTANT -> t.copy(events = t.events +
                    event("at_work", remote = action == Action.DISTANT || b.flag("work_is_remote")))
                Action.PAUSE -> t.copy(events = t.events + event("paused"), seconds = spent())
                Action.FINISH -> t.copy(events = t.events + event("ready_for_review"), seconds = spent())
                Action.RECORD -> {
                    val duration = b["duration"]?.jsonPrimitive?.long ?: java.time.Duration.between(
                        Instant.parse(b.string("actual_started_at")), Instant.parse(b.string("actual_finished_at"))).seconds
                    if (duration <= 0) return Reply(422)
                    t.copy(events = t.events + event("at_work", remote = b.flag("work_is_remote")).copy(
                        start = b["actual_started_at"]?.let { Instant.parse(it.jsonPrimitive.content) },
                        end = b["actual_finished_at"]?.let { Instant.parse(it.jsonPrimitive.content) },
                        duration = b["duration"]?.jsonPrimitive?.long ?: 0) +
                        Entry(count + 1, "ready_for_review", me, at, ""), seconds = t.seconds + duration)
                }
                Action.CONFIRM -> t.copy(events = t.events + event("executed"), owner = 0, finished = at)
                else -> return Reply(400)
            }
        }
        data[updated.id] = updated
        return Reply(if (q.path == "/admin/tickets/") 201 else 200, updated.json().toString())
    }

    private fun Ticket.json() = buildJsonObject {
        put("ticket_id", id); put("client_id", client); put("contact_user_id", contact)
        put("text_of_ticket", title); put("description", description); put("urgency", urgency.name.lowercase())
        put("planned_at", planned?.toString()); put("date_created", created.toString()); put("date_finished", finished?.toString())
        put("department_id", department); put("current_executor_id", owner); put("last_executor_id", lastOwner)
        put("remote_work_recommended", recommended); put("time_spent", seconds + if (code == "at_work")
            java.time.Duration.between(events.last().at, now()).seconds.coerceAtLeast(0) else 0); put("is_closed", closed)
        fun records(list: List<Entry>) = JsonArray(list.map { e ->
            buildJsonObject {
                put("id", e.id); put("actor_id", e.actor); put("date_created", e.at.toString())
                put("comment", e.text); put("status", e.code); put("executor_id", e.executor)
                put("work_is_remote", e.remote); put("duration", e.duration)
                put("actual_started_at", e.start?.toString()); put("actual_finished_at", e.end?.toString())
            }
        })
        put("statuses", records(events)); put("comments", records(comments))
    }
}
