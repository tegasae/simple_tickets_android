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
    private class Actor(val scenario: String, val id: Long) {
        val visits = AtomicInteger()
    }
    private class Grant(val actor: Actor, val expires: Instant)
    private val access = ConcurrentHashMap<String, Grant>()
    private val refresh = ConcurrentHashMap<String, Actor>()
    // Shared across logins so the receiving employee can verify the transfer.
    @Volatile private var owner42 = 7L
    private val plan = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MINUTES)

    private fun issue(actor: Actor): Reply {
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

    private fun handle(q: Query): Reply? {
        if (q.method == "POST") {
            val type = q.headers["content-type"]?.substringBefore(';')
            if (q.path == "/auth/admin/login") {
                if (type != "application/x-www-form-urlencoded") return Reply(400)
                val form = q.body.split('&').associate {
                    it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
                }
                val scenario = form["username"] ?: return Reply(400)
                if (scenario !in listOf("7","8","empty","denied","service","offline","move","limited") ||
                    form["password"].isNullOrBlank()) return Reply(401)
                if (scenario == "move") owner42 = 7L
                return issue(Actor(scenario, if (scenario == "8") 8L else 7L))
            }
            if (type != "application/json" || q.path !in listOf("/auth/admin/refresh", "/auth/admin/logout")) return Reply(400)
            val key = Json.parseToJsonElement(q.body).jsonObject["refresh_token"]?.jsonPrimitive?.content
                ?: return Reply(400)
            val actor = refresh.remove(key) ?: return Reply(401)
            return if (q.path.endsWith("/refresh")) issue(actor)
            else Reply(200, """{"message":"Logged out successfully"}""")
        }
        if (q.method != "GET") return Reply(405)
        val grant = access[q.headers["authorization"]?.removePrefix("Bearer ") ?: ""] ?: return Reply(401)
        if (grant.expires <= now()) return Reply(401)
        val actor = grant.actor
        val mode = actor.scenario
        if (mode == "denied" && q.path != "/admin/admins/permissions") return Reply(403)
        val mine = actor.id
        return when (q.path) {
            "/admin/admins/permissions" -> {
                val rights = when (mode) {
                    "denied" -> emptyList()
                    "limited" -> listOf(VIEW, CLIENT)
                    else -> listOf(VIEW, CLIENT, USER)
                }
                Reply(200, buildJsonObject { put("permissions", JsonArray(rights.map(::JsonPrimitive))) }.toString())
            }
            "/admin/tickets/by-executor/$mine" -> {
                if (mode == "offline" && actor.visits.getAndIncrement() == 0) return null
                val ids = when (mode) {
                    "empty" -> emptyList()
                    "service" -> listOf(26)
                    "8" -> if (owner42 == mine) listOf(39, 42) else listOf(39)
                    else -> if (owner42 == mine) listOf(18, 26, 42) else listOf(18, 26)
                }
                Reply(200, JsonArray(ids.map { sample(it, mine) }).toString())
            }
            "/admin/tickets/42" -> {
                if (mode == "move" && actor.visits.incrementAndGet() > 1) owner42 = 8L
                Reply(200, sample(42, owner42).toString())
            }
            "/admin/tickets/18", "/admin/tickets/26", "/admin/tickets/39" ->
                Reply(200, sample(q.path.substringAfterLast('/').toInt(), if (q.path.endsWith("/39")) 8L else 7L).toString())
            "/admin/clients/1" -> Reply(200, """{"client_id":1,"name":"Учебный центр «Север»","address":"Садовая, 8"}""")
            "/admin/clients/2" -> Reply(200, """{"client_id":2,"name":"Учебный центр «Юг»","address":"Парковая, 5"}""")
            "/admin/users/12" -> if (mode == "limited") Reply(403) else Reply(200,
                """{"employee_id":12,"client_id":1,"first_name":"Дежурный","last_name":"филиала","phone":"000-00-00"}""")
            else -> Reply(404)
        }
    }

    private fun sample(id: Int, employee: Long) = buildJsonObject {
        val north = id == 42 || id == 26
        put("ticket_id", id)
        put("current_executor_id", employee)
        put("client_id", if (north) 1 else 2)
        put("contact_user_id", if (north) 12 else 0)
        put("text_of_ticket", when (id) {
            42 -> "Не работает камера"
            26 -> "Плановая проверка датчиков"
            39 -> "Настроить рабочее место"
            else -> "Проверить подключение"
        })
        put("description", if (id == 42) "Нет изображения у входа. Проверить питание камеры."
            else "Связаться с дежурным перед выездом.")
        put("urgency", when (id) { 42 -> "urgent"; 26 -> "maintenance"; else -> "normal" })
        if (north) put("planned_at", plan.plusSeconds(if (id == 42) 1800 else 0).toString())
        putJsonArray("statuses") {
            val original = if (id == 42) 7L else employee
            fun event(key: Int, state: String, comment: String = "", owner: Long = original) = addJsonObject {
                put("id", key)
                put("status", state)
                put("executor_id", if (state == "assigned") owner else 0L)
                put("comment", comment)
            }
            event(1, "created")
            event(2, "accepted")
            event(3, "assigned", "Старое место выезда")
            event(4, "assigned", if (id == 42) "Выезд в филиал, Лесная, 24. Вход со двора." else "")
            if (id == 42 && employee != original) event(5, "assigned", owner = employee)
            if (id == 18) {
                event(5, "at_work")
                event(6, "ready_for_review")
            }
        }
    }
}
