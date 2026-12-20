package ru.tegasae.tickets

import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

// Identical harness for both revisions. Uses the actual HTTP profile, not Reader.connect.
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class ScenarioTiming {
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val trace = CopyOnWriteArrayList<String>()
    private val bytes = AtomicInteger()
    private val file = File("build/a32/timing.csv")
    private var began = 0L
    private fun elapsed() = (System.nanoTime() - began) / 1_000_000
    private val directory = (1..10000).joinToString(",", "[", "]") { id ->
        """{"name":"Объект $id","client_id":$id,"enabled":true,"address":"Улица"}"""
    }

    @Test fun externalHttp() {
        val study = System.getenv("A32_BENCH") == "yes"
        Dispatchers.setMain(main)
        requireNotNull(file.parentFile).mkdirs()
        file.writeText("delay,run,action,first,enabled,done,requests,bodyBytes,sequence\n")
        try {
            for (ms in if (study) listOf(0, 200) else listOf(0)) {
                for (n in 0..(if (study) 20 else 0)) {
                    val fixture = SyntheticApi()
                    Loopback(false) { q ->
                        val label = when {
                            q.path.endsWith("permissions") -> "rights"
                            q.path.endsWith("comments") -> "post"
                            q.path.contains("/page") -> "page"
                            q.path.contains("by-") -> "list"
                            else -> q.path.split('/').getOrNull(2) ?: "other"
                        }
                        val start = elapsed()
                        if (ms > 0) Thread.sleep(ms.toLong())
                        val reply = if (q.path == "/admin/clients/") Reply(200, directory) else fixture.respond(q)
                        bytes.addAndGet(reply?.json.orEmpty().toByteArray().size)
                        trace += "$label@$start-${elapsed()}"
                        reply
                    }.use { host ->
                        val book = Profiles(RuntimeEnvironment.getApplication())
                        val p = book.configure(Profile(name = "HTTP", address = host.address))
                        val reader = Reader()
                        reader.attach(book)
                        fun begin() { trace.clear(); bytes.set(0); began = System.nanoTime() }
                        fun record(name: String, first: Long = elapsed(), enabled: Long = first) {
                            file.appendText("$ms,$n,$name,$first,$enabled,${elapsed()},${trace.size},${bytes.get()},${trace.joinToString("|")}\n")
                            if (trace.isNotEmpty()) check(elapsed() >= ms)
                        }
                        fun step(name: String, trigger: Reader.() -> Unit) = runBlocking {
                            begin()
                            withContext(main) { reader.trigger() }
                            val first = withTimeout(15000) {
                                reader.page.first { it.rows.isNotEmpty() || it.message.contains("добавлен") || it.error.isNotEmpty() }
                            }
                            val useful = elapsed()
                            check(first.error.isEmpty()) { name }
                            val ready = withTimeout(15000) { reader.page.first { !it.loading && it.rows.isNotEmpty() } }
                            val enabled = elapsed()
                            withContext(main) {
                                if (ready.detailId == null)
                                    reader.visible(ready.generation, ready.rows.take(3).map { it.client })
                                withTimeout(15000) {
                                    val job = reader.viewModelScope.coroutineContext.job
                                    while (job.children.any()) job.children.toList().joinAll()
                                }
                            }
                            record(name, useful, enabled)
                            reader.page.value
                        }
                        step("login") { login("7", UUID.randomUUID().toString(), consent = p.address) }
                        for (pass in 1..2) {
                            step("work$pass") { switch(Board.WORK) }
                            step("mine$pass") { switch(Board.MINE) }
                            val card = step("card$pass") { open(42) }
                            check(card.contact != null)
                            step("comment$pass") { send(Command(Action.NOTE, card.rows.single(), "Проверено")) }
                            step("back$pass") { back() }
                            step("history$pass") { switch(Board.HISTORY) }
                            begin()
                            val rows = runBlocking(main) { reader.choices(Catalog.CLIENTS, 0) }
                            check(rows.single { it.id == 9999L }.name == "Объект 9999")
                            record("catalog$pass")
                            step("client$pass") { filter(rows.first()) }
                            if (pass == 1) step("clear") { filter(null) }
                        }
                        val api = p.api().login("7", UUID.randomUUID().toString())
                        api.updateRights()
                        begin()
                        api.ticket(42)
                        record("direct")
                        runBlocking(main) {
                            reader.logout()
                            reader.viewModelScope.coroutineContext.job.children.toList().joinAll()
                        }
                        book.delete(p)
                    }
                }
            }
        } finally { Dispatchers.resetMain(); main.close() }
    }
}
