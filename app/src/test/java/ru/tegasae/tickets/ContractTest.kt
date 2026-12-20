package ru.tegasae.tickets

import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal const val LOGIN = "/auth/admin/login"
internal const val REFRESH = "/auth/admin/refresh"
internal const val LOGOUT = "/auth/admin/logout"
internal const val RIGHTS = "/admin/admins/permissions"
internal const val MINE = "/admin/tickets/by-executor/7"
internal const val CARD = "/admin/tickets/42"
internal const val CLIENT_PATH = "/admin/clients/1"
internal const val CONTACT = "/admin/users/12"

internal fun Api.enter(name: String = "7") = login(name, UUID.randomUUID().toString()).also { it.updateRights() }

class ContractTest {
    @Test fun routeAndWireFormat() {
        val routes = CopyOnWriteArrayList<String>()
        val fixture = SyntheticApi()
        var valid = true
        Loopback { q ->
            routes.add(q.method + " " + q.path)
            valid = valid && when (q.path) {
                LOGIN -> q.body.startsWith("username=7&password=") &&
                    q.headers["content-type"] == "application/x-www-form-urlencoded"
                LOGOUT -> Json.parseToJsonElement(q.body).jsonObject.keys == setOf("refresh_token")
                else -> q.body.isEmpty() && q.headers["authorization"]?.startsWith("Bearer ") == true
            }
            fixture.respond(q)
        }.use { host ->
            val s = host.api.enter()
            val rows = s.mine().rows
            assertEquals(listOf(42L, 26L, 18L, 24L, 31L, 34L, 37L), rows.map { it.id })
            assertEquals("Обслуживание", rows[1].urgency.label)
            assertEquals("Ожидает подтверждения", rows[4].state)
            assertEquals("", rows[1].instructions)
            val ticket = s.detail(42)!!
            assertEquals("Садовая, 8", s.organization(ticket.client).address)
            assertTrue(ticket.instructions.contains("Лесная"))
            assertEquals("Дежурный филиала", s.contact(ticket).name)
            s.logout()
        }
        assertTrue(valid)
        assertEquals(listOf("POST $LOGIN", "GET $RIGHTS", "GET $MINE", "GET $CARD",
            "GET $CLIENT_PATH", "GET $CONTACT", "POST $LOGOUT"), routes)
    }

    @Test fun changedAssignmentAndEmptyList() {
        val api = SyntheticApi()
        Loopback(api::respond).use {
            assertTrue(it.api.enter("empty").mine().rows.isEmpty())
            val s = it.api.enter("move")
            val colleague = it.api.enter("8")
            assertTrue(colleague.mine().rows.none { row -> row.id == 42L })
            assertNotNull(s.detail(42))
            assertNull(s.detail(42))
            assertFalse(s.mine().rows.any { row -> row.id == 42L })
            assertTrue(colleague.mine().rows.any { row -> row.id == 42L })
            assertEquals("", colleague.detail(42)!!.instructions)
            val only = it.api.enter("service")
            assertEquals(Urgency.MAINTENANCE, only.mine().rows.single().urgency)
            assertEquals(Urgency.MAINTENANCE, only.detail(26)!!.urgency)
        }
    }

    @Test fun malformedOrWrongSubjectNeverReads() {
        for (sub in listOf("", "0", "-1", "1.0", "a", "7")) {
            val count = AtomicInteger()
            Loopback { q ->
                count.incrementAndGet()
                val pair = SyntheticApi().respond(q)!!
                val body = Json.parseToJsonElement(pair.json).jsonObject
                val kind = if (sub == "7") "user" else "admin"
                val claims = """{"subject_type":"$kind","sub":"$sub"}"""
                val payload = Base64.getUrlEncoder().encodeToString(claims.encodeToByteArray())
                Reply(200, JsonObject(body + ("access_token" to JsonPrimitive("x.$payload.y"))).toString())
            }.use { host -> assertThrows(InvalidData::class.java) { host.api.enter() } }
            assertEquals(1, count.get())
        }
    }

    @Test fun lostAccessRechecksRightsBeforeRepeating() {
        var now = java.time.Instant.now()
        val fixture = SyntheticApi { now }
        val renew = AtomicInteger()
        val reads = AtomicInteger()
        Loopback { q ->
            if (q.path == REFRESH) renew.incrementAndGet()
            if (q.path == MINE) reads.incrementAndGet()
            if (q.path == RIGHTS && renew.get() > 0) Reply(200, """{"permissions":[]}""")
            else fixture.respond(q)
        }.use {
            val session = it.api.enter()
            now = now.plusSeconds(301)
            assertThrows(Forbidden::class.java) { session.mine() }
            assertEquals(1, renew.get())
            assertEquals(1, reads.get())
        }
    }

    @Test fun singleRotationAndLate401() {
        val fixture = SyntheticApi()
        val both = CountDownLatch(2)
        val rotated = CountDownLatch(1)
        val calls = ConcurrentHashMap<String, AtomicInteger>()
        var refreshBody = false
        Loopback { q ->
            val attempt = calls.computeIfAbsent(q.path) { AtomicInteger() }.incrementAndGet()
            when {
                q.path == REFRESH -> {
                    refreshBody = q.method == "POST" && q.headers["content-type"]?.startsWith("application/json") == true &&
                        Json.parseToJsonElement(q.body).jsonObject.keys == setOf("refresh_token")
                    fixture.respond(q).also { rotated.countDown() }
                }
                q.path in listOf(CLIENT_PATH, CARD) && attempt == 1 -> {
                    both.countDown()
                    both.await(5, TimeUnit.SECONDS)
                    if (q.path == CARD) rotated.await(5, TimeUnit.SECONDS)
                    Reply(401)
                }
                else -> fixture.respond(q)
            }
        }.use {
            val s = it.api.enter()
            val first = CompletableFuture.supplyAsync { s.organization(1) }
            val second = CompletableFuture.supplyAsync { s.detail(42) }
            first.get(15, TimeUnit.SECONDS)
            second.get(15, TimeUnit.SECONDS)
            s.logout()
            assertTrue(refreshBody)
            assertEquals(1, calls[REFRESH]!!.get())
            assertEquals(2, calls[CLIENT_PATH]!!.get())
            assertEquals(2, calls[CARD]!!.get())
            assertEquals(2, calls[RIGHTS]!!.get())
        }
    }

    @Test fun postIsNeverRetried() {
        for (failure in listOf(null, Reply(503, retryAfterZero = true))) {
            val posts = AtomicInteger()
            Loopback { posts.incrementAndGet(); failure }.use {
                assertThrows(IOException::class.java) { it.api.enter() }
            }
            assertEquals(1, posts.get())
        }
    }

    @Test fun lostRefreshOrRepeated401RequiresLogin() {
        for (drop in listOf(true, false)) {
            val api = SyntheticApi()
            val gets = AtomicInteger()
            val renew = AtomicInteger()
            Loopback { q ->
                when (q.path) {
                    MINE -> { gets.incrementAndGet(); Reply(401) }
                    REFRESH -> { renew.incrementAndGet(); if (drop) null else api.respond(q) }
                    else -> api.respond(q)
                }
            }.use { host ->
                val s = host.api.enter()
                assertThrows(SignInAgain::class.java) { s.mine() }
                assertEquals(if (drop) 1 else 2, gets.get())
                assertEquals(1, renew.get())
            }
        }
    }

    @Test fun contactMustMatchBothIds() {
        for (ids in listOf("1:13", "2:12")) {
            val fixture = SyntheticApi()
            Loopback { q ->
                if (q.path == CONTACT) Reply(200, """
                    {"employee_id":${ids.substringAfter(':')},"client_id":${ids.substringBefore(':')},
                     "first_name":"Чужой","last_name":"","phone":""}
                """) else fixture.respond(q)
            }.use {
                val s = it.api.enter()
                val t = s.detail(42)!!
                assertThrows(InvalidData::class.java) { s.contact(t) }
            }
        }
    }

    @Test fun mixedOwnersAreFiltered() {
        val fixture = SyntheticApi()
        Loopback { q ->
            val answer = fixture.respond(q)
            if (q.path == MINE) Reply(200, answer!!.json.replaceFirst(
                "\"current_executor_id\":7", "\"current_executor_id\":8")) else answer
        }.use {
            val list = it.api.enter().mine()
            assertEquals(listOf(42L, 26L, 24L, 31L, 34L, 37L), list.rows.map { ticket -> ticket.id })
            assertTrue(list.incomplete)
        }
    }
}
