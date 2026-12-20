package ru.tegasae.tickets

import java.time.*
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class OperationTest {
    private var now = Instant.now()
    private val fixture = SyntheticApi { now }
    private val changes = CopyOnWriteArrayList<Query>()
    private fun run(test: (Api) -> Unit) = Loopback { q ->
        if (q.method != "GET" && q.path.startsWith("/admin")) changes += q
        fixture.respond(q)
    }.use { test(it.api) }
    private fun Session.ids(b: Board, c: Long = 0) = board(actor(true), b, c).rows.map { it.id }.toSet()
    private fun Session.save(cmd: Command) = submit(cmd, true)

    @Test fun fiveBoardsAndHistoryCursor() = run { api ->
        val s = api.enter()
        assertEquals(setOf(42L, 26L, 18L), s.ids(Board.MINE))
        assertEquals(setOf(24L, 34L, 37L), s.ids(Board.WORK))
        assertEquals(setOf(31L, 30L), s.ids(Board.REVIEW))
        assertEquals(setOf(31L), api.enter("own").ids(Board.REVIEW))
        assertEquals(setOf(46L, 40L, 42L, 31L), s.ids(Board.INBOX))
        assertEquals(setOf(14L, 19L, 21L), s.ids(Board.HISTORY))
        assertEquals(setOf(19L, 21L), s.ids(Board.HISTORY, 1))
        assertThrows(NoDepartment::class.java) { api.enter("nodept").ids(Board.HISTORY) }
        assertFalse(s.actor(false).sees(s.ticket(30), Board.REVIEW))
        for (id in listOf(19L, 21L)) {
            assertTrue(s.actor(true).actions(s.ticket(id)).isEmpty())
            assertThrows(Changed::class.java) { s.save(Command(Action.NOTE, s.ticket(id), "Запрещено")) }
        }
        assertTrue(changes.isEmpty())
    }

    @Test fun createThenAssignAndComment() = run { api ->
        val s = api.enter()
        val t = s.save(Command(Action.NEW, client = 1, contact = 12, title = "Нет связи", text = "Вход",
            remote = true, urgency = Urgency.URGENT, planned = LocalDate.now(ZoneOffset.UTC).plusDays(1)))
        assertEquals("accepted", t.code)
        assertEquals(0L, t.owner)
        assertEquals(1, changes.size)
        val given = s.save(Command(Action.GIVE, t, "Садовая", 1, 8))
        assertEquals("Садовая", given.instructions)
        assertTrue(t.id in s.ids(Board.INBOX))
        assertFalse(t.id in s.ids(Board.MINE))
        assertTrue(t.id in api.enter("8").ids(Board.MINE))
        val note = s.save(Command(Action.NOTE, given, "Порт 1"))
        assertEquals("Порт 1", note.comments.last().text)
        assertEquals(given.events, note.events)
        assertEquals(listOf("POST", "PATCH", "PATCH", "POST"), changes.map { it.method })
        assertEquals(2, changes.mapNotNull { it.headers["idempotency-key"]?.let(UUID::fromString) }.distinct().size)
        assertTrue(changes.filter { it.method == "PATCH" }.none { "idempotency-key" in it.headers })
        assertFalse("user_id" in Json.parseToJsonElement(changes.first().body).jsonObject)
    }

    @Test fun manualAcceptanceAndLimitedRights() = run { api ->
        val s = api.enter("create")
        val t = s.save(Command(Action.NEW, client = 1, title = "Звонок"))
        assertEquals("created", t.code)
        assertFalse(t.id in s.ids(Board.INBOX))
        val limited = api.enter("limited")
        val who = limited.actor(true)
        val accepted = limited.save(Command(Action.ACCEPTED, t))
        assertTrue(accepted.id in limited.ids(Board.INBOX))
        assertEquals(0L, accepted.owner)
        assertFalse(Action.GIVE in who.actions(accepted))
        assertEquals(setOf(Action.START), who.actions(limited.ticket(42)))
        assertTrue(Action.ACCEPTED in who.actions(limited.ticket(47)))
        assertEquals(2, changes.size)
    }

    @Test fun assignmentLimitsAndPartial() = run { api ->
        val s = api.enter("partial")
        val empty = s.ticket(46)
        assertThrows(Partial::class.java) { s.save(Command(Action.GIVE, empty, team = 1, executor = 8)) }
        val saved = s.ticket(46)
        assertEquals(1L, saved.department)
        assertEquals(0L, saved.owner)
        val a = api.enter("assign")
        assertTrue(Action.GIVE in a.actor(true).actions(saved))
        assertFalse(Action.GIVE in a.actor(true).actions(empty))
        val own = a.ticket(42)
        assertFalse(a.actor(true).canPick(own, 7))
        assertThrows(Changed::class.java) { a.save(Command(Action.REPLACE, own, executor = 10)) }
        assertEquals(8L, a.save(Command(Action.REPLACE, own, executor = 8)).owner)
        assertThrows(Changed::class.java) { s.save(Command(Action.START, own)) }
        assertEquals(3, changes.size)
    }

    @Test fun liveWorkAndSeparateConfirmation() = run { api ->
        val s = api.enter()
        val started = s.save(Command(Action.START, s.ticket(42)))
        now = now.plusSeconds(90)
        val paused = s.save(Command(Action.PAUSE, started))
        assertTrue(42L in s.ids(Board.WORK))
        now = now.plusSeconds(120)
        val resumed = s.save(Command(Action.RESUME, paused, remote = true))
        now = now.plusSeconds(45)
        val done = s.save(Command(Action.FINISH, resumed, "Восстановлено"))
        assertEquals(135L, done.seconds)
        assertEquals("Восстановлено", done.result)
        assertTrue(42L in s.ids(Board.REVIEW) && 42L in s.ids(Board.INBOX))
        assertEquals(0, changes.count { it.path.endsWith("/execute") })
        val own = Actor(7, setOf(VIEW, "ticket.executed.own"))
        val team = Actor(9, setOf(VIEW, "ticket.executed.department"), 1)
        assertTrue(own.confirms(done) && team.confirms(done))
        assertFalse(own.copy(id = 9).confirms(done) || team.copy(department = 2).confirms(done))
        assertTrue(Actor(8, setOf(VIEW, EXECUTE)).confirms(done))
        s.save(Command(Action.CONFIRM, done))
        assertEquals(1, changes.count { it.path.endsWith("/execute") })
        assertTrue(42L in s.ids(Board.HISTORY) && 42L !in s.ids(Board.INBOX))
    }

    @Test fun actualTimeOrDuration() = run { api ->
        val s = api.enter()
        val cmd = Command(Action.RECORD, s.ticket(42), "Готово", duration = 420, remote = true)
        val interval = cmd.copy(duration = null, ticket = s.ticket(18), start = now.minusSeconds(60), end = now)
        for (invalid in listOf(cmd.copy(duration = 0), cmd.copy(duration = -1),
                interval.copy(duration = 30), interval.copy(start = null), interval.copy(end = now.plusSeconds(86400)),
                interval.copy(start = now))) assertThrows(InvalidData::class.java) { invalid.payload() }
        assertNull(parseLocal("31.02.2026 23:01"))
        assertNull(parseLocal("25.10.2026 02:30", ZoneId.of("Europe/Berlin")))
        val ready = s.save(cmd)
        assertEquals("ready_for_review", ready.code)
        assertEquals("Готово", ready.result)
        assertEquals(420L, ready.seconds)
        assertEquals(60L, s.save(interval).seconds)
        assertFalse(changes.any { it.path.endsWith("/execute") })
    }

    @Test fun noRetryOnMutationFailure() {
        for (code in listOf(0, 401, 403, 409, 503, 200)) {
            var writes = 0
            Loopback { q ->
                if (q.method == "PATCH") {
                    writes++
                    if (code == 0) null else Reply(code, retryAfterZero = true)
                } else fixture.respond(q)
            }.use { host ->
                val s = host.api.enter()
                val cause = runCatching { s.save(Command(Action.START, s.ticket(42))) }.exceptionOrNull()
                assertEquals(1, writes)
                assertEquals(when (code) {
                    401 -> SignInAgain::class.java
                    403 -> Forbidden::class.java
                    409 -> HttpFailure::class.java
                    else -> Uncertain::class.java
                }, cause?.javaClass)
            }
        }
    }

    @Test fun revokeAfterFormOpened() {
        var revoke = false
        Loopback { q ->
            check(q.method != "PATCH")
            if (q.path == RIGHTS && revoke) Reply(200, """{"permissions":["ticket.view","admin.view"]}""")
            else fixture.respond(q)
        }.use {
            val s = it.api.enter()
            val cmd = Command(Action.REPLACE, s.ticket(42), executor = 8)
            revoke = true
            assertThrows(Changed::class.java) { s.save(cmd) }
        }
    }
}
