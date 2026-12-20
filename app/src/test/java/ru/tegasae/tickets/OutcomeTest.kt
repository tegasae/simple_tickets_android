package ru.tegasae.tickets

import androidx.lifecycle.viewModelScope
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class OutcomeTest {
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    @Before fun configure() { Dispatchers.setMain(main) }
    @After fun close() { Dispatchers.resetMain(); main.close() }
    private enum class Fault { BEFORE, AFTER, CARD_READ, DROPPED, APPLIED }
    private fun step(reader: Reader, run: Reader.() -> Unit) = runBlocking {
        withTimeout(20000) {
            withContext(main) {
                reader.run()
                val work = reader.viewModelScope.coroutineContext.job
                while (work.children.any()) work.children.toList().joinAll()
                reader.page.value
            }
        }
    }

    private fun checkCase(action: Action, fault: Fault) {
        val api = SyntheticApi()
        val armed = AtomicBoolean()
        val sent = AtomicInteger()
        val applied = AtomicInteger()
        Loopback { q ->
            when {
                armed.get() && q.path == RIGHTS && (fault == Fault.BEFORE ||
                    fault == Fault.AFTER && sent.get() == 1) -> {
                    armed.set(false)
                    Reply(503)
                }
                armed.get() && fault == Fault.CARD_READ && sent.get() == 1 && q.path.startsWith("/admin/tickets/") -> {
                    armed.set(false)
                    null
                }
                q.method != "GET" && q.path.startsWith("/admin/tickets/") -> {
                    sent.incrementAndGet()
                    if (fault == Fault.DROPPED) return@Loopback null
                    val reply = api.respond(q)
                    if (reply?.code in 200..201) applied.incrementAndGet()
                    if (fault == Fault.APPLIED) null else reply
                }
                else -> api.respond(q)
            }
        }.use { server ->
            val reader = Reader { server }
            val list = step(reader) { login("7", UUID.randomUUID().toString()) }
            val p = if (action == Action.NEW) list else step(reader) { open(42) }
            val old = p.rows.singleOrNull()
            val draft = Draft(action, old, p.actor, p, false).also { it.note = "Технический текст" }
            val cmd = Command(action, old, draft.note, title = "Проверить", client = 1)
            armed.set(true)
            val result = step(reader) { diagnostics(true); this.draft = draft; send(cmd); send(cmd) }
            val stored = if (fault in listOf(Fault.BEFORE, Fault.DROPPED)) 0 else 1
            assertEquals(stored, applied.get())
            assertEquals(if (fault == Fault.BEFORE) 0 else 1, sent.get())
            when (fault) {
                Fault.BEFORE -> {
                    assertTrue(result.error, result.error.contains("Не отправлено") && result.error.contains("503"))
                    assertTrue(result.rows.isEmpty())
                    assertSame(draft, reader.draft)
                }
                Fault.AFTER, Fault.CARD_READ -> {
                    assertTrue(result.error, result.error.contains("не обновлена"))
                    assertTrue(result.message.isEmpty() && result.rows.isEmpty())
                    assertNull(reader.draft)
                }
                else -> assertTrue(result.message, result.message.contains("неизвестен"))
            }
            val saved = reader.lastError
            val confirmed = if (fault in listOf(Fault.AFTER, Fault.CARD_READ)) 1 else 0
            assertTrue(saved, "Попыток записи ${sent.get()} · подтверждено $confirmed" in saved)
            val checked = step(reader) { hide(); refresh() }
            assertEquals(saved, reader.lastError)
            assertTrue(checked.error, checked.error.isEmpty())
            if (fault == Fault.APPLIED || fault == Fault.DROPPED) {
                assertEquals(Outcome.UNKNOWN, checked.outcome)
                assertEquals(Outcome.UNKNOWN, step(reader) { send(cmd); back() }.outcome)
                assertEquals(Outcome.UNKNOWN, step(reader) { refresh() }.outcome)
                assertNull(step(reader) { reconciled() }.outcome)
            }
            step(reader) { refresh() }
            assertEquals(stored, applied.get())
            assertEquals(if (fault == Fault.BEFORE) 0 else 1, sent.get())
            if (fault == Fault.BEFORE) {
                assertEquals(draft.note, reader.draft?.note)
                step(reader) { send(cmd) }
                assertEquals(1, applied.get())
            }
        }
    }
    private fun matrix(fault: Fault) {
        for (action in listOf(Action.NOTE, Action.NEW, Action.START)) checkCase(action, fault)
    }
    @Test fun beforeWrite() = matrix(Fault.BEFORE)
    @Test fun confirmedButPermissionReadFailed() = matrix(Fault.AFTER)
    @Test fun confirmedButCardReadFailed() = matrix(Fault.CARD_READ)
    @Test fun lostBeforeApplication() = matrix(Fault.DROPPED)
    @Test fun lostAfterApplication() = matrix(Fault.APPLIED)

    @Test fun departmentSavedButAssignmentOutcomeDiffers() {
        for (response in listOf(403, 0)) {
            val api = SyntheticApi()
            val teams = AtomicInteger()
            val attempts = AtomicInteger()
            Loopback { q ->
                if (q.path.endsWith("/department")) teams.incrementAndGet()
                if (q.path.endsWith("/executor")) {
                    attempts.incrementAndGet()
                    if (response == 0) { api.respond(q); null } else Reply(response)
                } else api.respond(q)
            }.use { server ->
                val reader = Reader { server }
                step(reader) { login("7", UUID.randomUUID().toString()) }
                step(reader) { switch(Board.INBOX) }
                val item = step(reader) { open(46) }.rows.single()
                val result = step(reader) { diagnostics(true); send(Command(Action.GIVE, item, team = 1, executor = 8)) }
                assertTrue(result.message.contains("Отдел сохранён"))
                assertTrue(reader.lastError, "Попыток записи 2 · подтверждено 1" in reader.lastError)
                assertTrue(result.message, result.message.contains(if (response == 0) "неизвестен" else "отклонено"))
                step(reader) { refresh() }
                assertEquals(1, teams.get())
                assertEquals(1, attempts.get())
            }
        }
    }
}
