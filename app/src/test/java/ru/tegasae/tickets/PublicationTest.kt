package ru.tegasae.tickets

import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.*

@OptIn(ExperimentalCoroutinesApi::class)
class PublicationTest {
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    @Before fun setup() { Dispatchers.setMain(main) }
    @After fun done() { Dispatchers.resetMain(); main.close() }

    @Test fun keepAccess() = exercise("keep")
    @Test fun loseAccess() = exercise("revoke")
    @Test fun newScreen() = exercise("screen")
    @Test fun newSession() = exercise("session")

    private fun exercise(mode: String) {
        val api = SyntheticApi()
        val pair = CyclicBarrier(2)
        val latch = CountDownLatch(1)
        val holdPage = CountDownLatch(1)
        val pageReady = CountDownLatch(1)
        val armed = AtomicBoolean()
        val rights = AtomicInteger()
        val writes = AtomicInteger()
        val pages = AtomicInteger()
        Loopback(false) { q ->
            if (q.method != "GET" && q.path.startsWith("/admin/tickets/")) writes.incrementAndGet()
            when {
                q.path.contains("/page?") && pages.incrementAndGet() == 2 -> {
                    holdPage.await(8, TimeUnit.SECONDS)
                    api.respond(q).also { pageReady.countDown() }
                }
                q.path in listOf(CLIENT_PATH, "/admin/clients/2") -> {
                    pair.await(5, TimeUnit.SECONDS)
                    armed.set(true)
                    Reply(403)
                }
                q.path == RIGHTS && armed.get() && rights.incrementAndGet() == 1 -> {
                    latch.await(8, TimeUnit.SECONDS)
                    if (mode == "revoke") Reply(200, """{"permissions":[]}""") else api.respond(q)
                }
                else -> api.respond(q)
            }
        }.use { host ->
            val reader = Reader { host }
            runBlocking(main) {
                withTimeout(18000) {
                    suspend fun ready() = reader.page.first { !it.loading && !it.checking }
                    reader.login("7", UUID.randomUUID().toString())
                    ready()
                    reader.switch(Board.HISTORY)
                    ready()
                    reader.diagnostics(true)
                    reader.filter(Choice(1, "Север"))
                    val page = ready()
                    assertTrue(page.partial)
                    reader.choices(Catalog.CLIENTS, 0)
                    reader.visible(page.generation, listOf(1, 2))
                    reader.page.first { it.checking }
                    val search = async { runCatching { reader.choices(Catalog.CLIENTS, 0) } }
                    try {
                        holdPage.countDown()
                        assertTrue(pageReady.await(3, TimeUnit.SECONDS))
                        withTimeout(3000) {
                            while ("Ожидание общей проверки" !in reader.summary()) yield()
                        }
                        yield()
                        assertTrue(reader.page.value.checking && reader.page.value.error.isBlank())
                        assertFalse("Cached search must await the shared check", search.isCompleted)
                        if (mode == "screen") reader.switch(Board.MINE)
                        if (mode == "session") {
                            reader.logout()
                            reader.login("8", UUID.randomUUID().toString())
                        }
                    } finally { latch.countDown() }
                    val result = search.await()
                    val end = reader.page.first { !it.checking && !it.loading && !it.partial }
                    when (mode) {
                        "keep" -> {
                            assertTrue(result.isSuccess)
                            assertTrue(end.error, end.error.isBlank())
                            assertEquals(setOf(19L, 21L), end.rows.map { it.id }.toSet())
                        }
                        "revoke" -> assertTrue(result.isFailure && end.rows.isEmpty() && end.error.isNotEmpty())
                        "screen" -> assertEquals(Board.MINE, end.board)
                        "session" -> assertEquals(8L, end.actor.id)
                    }
                    if (mode == "keep" || mode == "revoke") assertEquals(1, rights.get())
                    assertEquals(0, writes.get())
                }
            }
        }
    }
}
