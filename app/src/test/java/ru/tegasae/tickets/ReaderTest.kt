package ru.tegasae.tickets

import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.serialization.json.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderTest {
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val sample = SyntheticApi(java.time.Instant.now().let { now -> { now } })
    private val routes = CopyOnWriteArrayList<String>()
    private lateinit var server: Loopback
    private lateinit var reader: Reader

    @Before fun setup() { Dispatchers.setMain(main) }
    @After fun cleanup() {
        if (::server.isInitialized) server.close()
        Dispatchers.resetMain()
        main.close()
    }

    private fun start(answer: (Query) -> Reply?) {
        server = Loopback { q -> routes.add(q.path); answer(q) }
        reader = Reader { server }
    }

    private fun runAction(action: Reader.() -> Unit): Page = runBlocking {
        withContext(main) { reader.action() }
        withTimeout(15000) { reader.page.first { !it.loading && !it.resolving && !it.partial } }
    }

    private fun enter(name: String = "7") = runAction { login(name, UUID.randomUUID().toString()) }

    @Test fun readOnlyRoundTripPreservesTicketsAndClearsBackStack() {
        val snapshots = CopyOnWriteArrayList<String>()
        val posts = CopyOnWriteArrayList<String>()
        start { q ->
            if (q.method != "GET") posts.add(q.method + " " + q.path)
            val reply = sample.respond(q)
            if (q.path == MINE) snapshots.add(requireNotNull(reply).json)
            reply
        }
        enter()
        runAction { open(42) }
        runAction { refresh() }
        runAction { back() }
        runAction { logout() }
        settle()
        val login = runAction { back() }
        assertFalse(login.signedIn)
        assertNull(login.detailId)
        assertTrue(login.rows.isEmpty() && login.companies.isEmpty() && login.contact == null)
        assertEquals(2, snapshots.size)
        assertEquals(snapshots.first(), snapshots.last())
        assertEquals(listOf("POST $LOGIN", "POST $LOGOUT"), posts)
    }

    @Test fun listTimeoutRequiresManualRetry() {
        val hold = CountDownLatch(1)
        val reads = AtomicInteger()
        start { q ->
            if (q.path == MINE && reads.incrementAndGet() == 1) hold.await(20, TimeUnit.SECONDS)
            sample.respond(q)
        }
        try {
            val failed = enter()
            assertTrue(failed.rows.isEmpty() && failed.error.contains("связь"))
            assertEquals(1, reads.get())
        } finally {
            hold.countDown()
        }
        assertTrue(runAction { refresh() }.rows.isNotEmpty())
        assertEquals(2, reads.get())
    }

    @Test fun noTicketRightNeverFetches() {
        start(sample::respond)
        val page = enter("denied")
        assertTrue(page.error.contains("права"))
        assertEquals(listOf(LOGIN, RIGHTS), routes)
    }

    @Test fun noContactAccessKeepsCard() {
        start(sample::respond)
        enter("limited")
        val page = runAction { open(42) }
        assertEquals(42L, page.rows.single().id)
        assertFalse(page.contactAccess)
        assertNull(page.contact)
        assertFalse(CONTACT in routes)
    }

    @Test fun emptyInvalidOfflineForbiddenThenRecovery() {
        val reads = AtomicInteger()
        start { q ->
            if (q.path == MINE) when (reads.incrementAndGet()) {
                1 -> Reply(200, "[]")
                2 -> Reply(200, "{")
                3 -> null
                4 -> Reply(403)
                else -> sample.respond(q)
            } else sample.respond(q)
        }
        val page = enter()
        assertTrue(page.signedIn && page.error.isEmpty() && page.rows.isEmpty())
        assertTrue(runAction { refresh() }.error.contains("повреждённые"))
        assertTrue(runAction { refresh() }.error.contains("связь"))
        assertTrue(runAction { refresh() }.error.contains("403"))
        assertTrue(runAction { refresh() }.rows.isNotEmpty())
        assertFalse(REFRESH in routes)
        // Empty and failed responses must never trigger a broader query.
        assertEquals(5, routes.count { it == MINE })
        assertEquals(setOf(LOGIN, RIGHTS, MINE), routes.toSet())
    }

    @Test fun forbiddenDirectoryChecksRightsAndFailsClosedOnBrokenVerification() {
        var denied = false
        var broken = false
        start { q ->
            when {
                q.path == CONTACT -> { denied = true; Reply(403) }
                q.path == RIGHTS && denied && broken -> null
                else -> sample.respond(q)
            }
        }
        enter()
        val card = runAction { open(42) }
        assertNull(card.contact)
        assertEquals(1, card.rows.size)
        assertEquals(3, routes.count { it == RIGHTS })
        denied = false
        broken = true
        val blocked = runAction { refresh() }
        assertTrue(blocked.error.isNotEmpty() && blocked.rows.isEmpty() && blocked.companies.isEmpty())
        assertFalse(REFRESH in routes)
    }

    @Test fun reassignedRestoresNearestPosition() {
        start(sample::respond)
        enter("move")
        runAction { position(42, 0, 30); open(42) }
        val page = runAction { refresh() }
        assertNull(page.detailId)
        assertTrue(page.message.contains("42"))
        assertEquals(listOf(26L,18L), page.rows.map { it.id })
        assertEquals(26L, reader.focus)
        assertEquals(0, reader.restoredOffset)
    }

    @Test fun lateOldContactAfterReplacement() = staleContact(false)
    @Test fun lateOldContactAfterRevocation() = staleContact(true)

    @Test fun obsolete401() = staleContact(false, 401)
    @Test fun obsolete403() = staleContact(false, 403)

    @Test fun rowsBeforeNames() {
        val gate = CountDownLatch(1)
        start { q ->
            if (q.path == CLIENT_PATH) gate.await(8, TimeUnit.SECONDS)
            sample.respond(q)
        }
        try {
            runBlocking {
                withContext(main) { reader.login("7", UUID.randomUUID().toString()) }
                withTimeout(4000) { reader.page.first { it.rows.isNotEmpty() } }
            }
        } finally {
            gate.countDown()
            settle()
        }
    }

    private fun staleContact(revoke: Boolean, failure: Int? = null) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cards = AtomicInteger()
        start { q ->
            when {
                q.path == RIGHTS && entered.count == 0L && revoke ->
                    Reply(200, """{"permissions":["ticket.view","client.view"]}""")
                q.path == CARD && cards.incrementAndGet() == 2 -> Reply(200,
                    sample.respond(q)!!.json.replace("\"contact_user_id\":12", "\"contact_user_id\":13"))
                q.path == CONTACT -> {
                    entered.countDown()
                    release.await(6, TimeUnit.SECONDS)
                    if (failure == null) sample.respond(q) else Reply(failure)
                }
                q.path == "/admin/users/13" -> Reply(200,
                    """{"client_id":1,"employee_id":13,"first_name":"Новый","last_name":"","phone":""}""")
                else -> sample.respond(q)
            }
        }
        enter()
        runBlocking(main) { reader.open(42) }
        assertTrue(entered.await(6, TimeUnit.SECONDS))
        val updated = runAction { refresh() }
        assertEquals(if (revoke) null else "Новый", updated.contact?.name)
        val before = routes.toList()
        release.countDown()
        settle()
        assertEquals(before, routes)
        assertSame(updated, reader.page.value)
        if (revoke) assertFalse("/admin/users/13" in routes)
        else assertTrue(runAction { back() }.rows.isNotEmpty())
    }

    private fun settle() = runBlocking(main) {
        withTimeout(8000) { reader.viewModelScope.coroutineContext.job.children.toList().joinAll() }
    }

    @Test fun previousEmployees401CannotRenewNewSession() = secondEmployee(401)
    @Test fun previousEmployeesDataCannotReplaceNewSession() = secondEmployee(200)

    @Test fun exitDuringRotationRevokesOnlyLatePair() {
        val rotated = CountDownLatch(1)
        val release = CountDownLatch(1)
        var expected = ""
        var correctLogout = false
        start { q ->
            when (q.path) {
                CARD -> Reply(401)
                REFRESH -> {
                    val fresh = sample.respond(q)!!
                    expected = Json.parseToJsonElement(fresh.json).jsonObject.string("refresh_token")
                    rotated.countDown()
                    release.await(8, TimeUnit.SECONDS)
                    fresh
                }
                LOGOUT -> {
                    correctLogout = Json.parseToJsonElement(q.body).jsonObject.string("refresh_token") == expected
                    sample.respond(q)
                }
                else -> sample.respond(q)
            }
        }
        enter()
        runBlocking(main) { reader.open(42) }
        assertTrue(rotated.await(5, TimeUnit.SECONDS))
        runBlocking(main) { reader.logout() }
        val current = enter("8")
        release.countDown()
        settle()
        assertSame(current, reader.page.value)
        assertEquals(1, routes.count { it == LOGOUT })
        assertTrue(correctLogout)
        assertEquals(listOf(39L, 40L), runAction { refresh() }.rows.map { it.id })
    }

    private fun secondEmployee(status: Int) {
        val first = CountDownLatch(1)
        val release = CountDownLatch(1)
        start { q ->
            when (q.path) {
                CARD -> {
                    val old = sample.respond(q)
                    first.countDown()
                    release.await(6, TimeUnit.SECONDS)
                    if (status == 401) Reply(401) else old
                }
                LOGOUT -> null
                else -> sample.respond(q)
            }
        }
        enter()
        runBlocking(main) { reader.open(42) }
        assertTrue(first.await(6, TimeUnit.SECONDS))
        runBlocking(main) {
            reader.logout()
            assertFalse(reader.page.value.signedIn)
            assertTrue(reader.page.value.rows.isEmpty())
        }
        val next = enter("8")
        assertEquals(listOf(39L, 40L), next.rows.map { it.id })
        release.countDown()
        settle()
        assertFalse(REFRESH in routes)
        assertSame(next, reader.page.value)
    }
    @Test fun viewportBoundedAndFilteredBeyondScreen() {
        val gate = CountDownLatch(1)
        val first = CountDownLatch(4)
        start { q ->
            if (q.path.startsWith("/admin/clients/")) {
                first.countDown()
                gate.await(6, TimeUnit.SECONDS)
                if (q.path == CLIENT_PATH) return@start Reply(503)
            }
            sample.respond(q)
        }
        val list = enter("busy")
        assertTrue(list.rows.map { it.client }.distinct().size > 8)
        assertFalse(CLIENT_PATH in routes)
        try {
            runBlocking(main) { reader.visible(list.generation, (1L..12L).toList() + 1L) }
            assertTrue(first.await(5, TimeUnit.SECONDS))
            assertEquals(4, routes.count { it.startsWith("/admin/clients/") })
            assertFalse(reader.page.value.loading)
        } finally { gate.countDown() }
        runBlocking { withTimeout(12000) { reader.page.first { it.companies.size == 11 && 1L in it.missing } } }
        runBlocking(main) { reader.visible(list.generation, listOf(2, 1)) }
        settle()
        assertEquals(1, routes.count { it == CLIENT_PATH })
        val filtered = runAction { filter(Choice(32, "Объект №32")) }
        assertEquals(132L, filtered.rows.single().id)
        runAction { open(132) }
        assertEquals(32L, runAction { back() }.filter?.id)
    }

    @Test fun directAccessAndDirectoryRevocation() {
        var revoke = false
        start { q -> if (revoke && q.path == RIGHTS)
            Reply(200, """{"permissions":["ticket.view"]}""") else sample.respond(q) }
        enter()
        assertNull(runAction { open(11, true) }.detailId)
        assertNull(runAction { open(39, true) }.detailId)
        assertEquals(47L, runAction { open(47, true) }.detailId)
        runAction { back() }
        runAction { filter(Choice(1, "Север")) }
        revoke = true
        val updated = runAction { refresh() }
        assertNull(updated.filter)
        assertTrue(updated.companies.isEmpty() && !updated.clientAccess)
    }

    @Test fun doubleClickAndLostResponse() {
        val gate = CountDownLatch(1)
        start { q ->
            val reply = sample.respond(q)
            if (q.path.endsWith("/comments")) { gate.await(5, TimeUnit.SECONDS); null } else reply
        }
        enter()
        val ticket = runAction { open(42) }.rows.single()
        val cmd = Command(Action.NOTE, ticket, "Повтор запрещён")
        val result = runAction { send(cmd); send(cmd); gate.countDown() }
        assertTrue(result.message.contains("неизвестен"))
        assertEquals(1, routes.count { it.endsWith("/comments") })
        assertEquals(1, result.rows.single().comments.count { it.text == cmd.text })
    }
    @Test fun threeSecondBarrierDoesNotBlockAuthorizedCardOrAnotherBoard() {
        val ready = CountDownLatch(1)
        val finished = CountDownLatch(1)
        start { q ->
            if (q.path == CONTACT) {
                ready.countDown()
                Thread.sleep(3000)
                finished.countDown()
            }
            sample.respond(q)
        }
        enter()
        runBlocking(main) { reader.open(42) }
        assertTrue(ready.await(8, TimeUnit.SECONDS))
        val card = reader.page.value
        assertTrue(!card.loading && card.resolving && card.contact == null)
        assertTrue(Action.START in card.actor.actions(card.rows.single()))
        val other = runAction { switch(Board.WORK); repeat(10) { switch(Board.WORK) } }
        assertEquals(1L, finished.count)
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals(other, reader.page.value)
        assertEquals(2, routes.count { it == MINE })
    }

    @Test fun cancelledClientConsumerCannotStrandPermissionsCheck() {
        val release = CountDownLatch(1)
        start { q ->
            when {
                q.path == "/admin/clients/" -> Reply(403)
                q.path == RIGHTS && routes.contains("/admin/clients/") -> {
                    release.await(5, TimeUnit.SECONDS)
                    Reply(503)
                }
                else -> sample.respond(q)
            }
        }
        enter()
        runBlocking {
            withTimeout(10000) {
                val task = launch(main) { runCatching { reader.choices(Catalog.CLIENTS, 0) } }
                reader.page.first { it.checking }
                task.cancelAndJoin()
                release.countDown()
                val end = reader.page.first { !it.checking }
                assertTrue(end.error.contains("503") && end.rows.isEmpty())
            }
        }
    }

    @Test fun lateHistoryAndInterruptedTail() {
        val fail = java.util.concurrent.atomic.AtomicBoolean(true)
        val seen = CountDownLatch(1)
        val release = CountDownLatch(1)
        start { q ->
            if (q.path.endsWith("/comments")) null
            else if (!q.path.contains("/page?")) sample.respond(q)
            else {
                val cursor = q.path.substringAfter("after_ticket_id=").toInt()
                val id = when (cursor) { 0 -> 11; 11 -> 19; else -> 21 }
                if (id == 21 && fail.get()) {
                    seen.countDown()
                    release.await(7, TimeUnit.SECONDS)
                    Reply(503)
                } else {
                    val ticket = sample.respond(Query("GET", "/admin/tickets/$id", q.headers, ""))!!
                    Reply(200, """{"items":[${ticket.json}],"next_after_ticket_id":${if (id == 21) "null" else id}}""")
                }
            }
        }
        enter()
        val ticket = runAction { open(42) }.rows.single()
        runAction { send(Command(Action.NOTE, ticket, "Сверка")) }
        runAction { switch(Board.HISTORY) }
        runBlocking(main) { reader.filter(Choice(1, "Север")) }
        assertTrue(seen.await(5, TimeUnit.SECONDS))
        val partial = runBlocking { withTimeout(4000) { reader.page.first { it.partial } } }
        assertEquals(19L, partial.rows.single().id)
        runBlocking(main) { reader.reconciled() }
        assertEquals(Outcome.UNKNOWN, reader.page.value.outcome)
        release.countDown()
        settle()
        assertTrue(reader.page.value.partial && reader.page.value.readIssue.contains("часть"))
        fail.set(false)
        val complete = runAction { refresh() }
        assertEquals(setOf(19L, 21L), complete.rows.map { it.id }.toSet())
        assertEquals(completed, complete.rows.map { it.code }.toSet())
        assertEquals(Outcome.UNKNOWN, complete.outcome)
        runBlocking(main) { reader.reconciled() }
        assertNull(reader.page.value.outcome)
        assertEquals(complete.rows.sortedByDescending { it.finished }, complete.rows)
    }

    @Test fun permissionReasonsAndPreflightDirectoryDenial() {
        val reply = java.util.concurrent.atomic.AtomicReference<Reply>()
        start { q -> when (q.path) {
            RIGHTS -> reply.get() ?: sample.respond(q)
            "/admin/admins/8" -> Reply(403)
            else -> sample.respond(q)
        } }
        enter()
        runAction { switch(Board.INBOX) }
        val item = runAction { open(46) }.rows.single()
        val denial = runAction { send(Command(Action.GIVE, item, team = 1, executor = 8)) }
        assertTrue(denial.error, denial.error.contains("Не отправлено") && denial.error.contains("справочнику"))
        assertFalse(routes.any { it.endsWith("/department") || it.endsWith("/executor") })
        for ((response, marker) in listOf(Reply(200, "{") to "формат", Reply(503) to "503",
            Reply(403) to "403", Reply(401) to "Сеанс")) {
            reply.set(response)
            val page = runAction { refresh() }
            assertTrue(page.error + page.message, marker in page.error + page.message && page.rows.isEmpty())
        }
    }

    @Test fun permissionTimeoutDoesNotWrite() {
        var hold = false
        start { q ->
            if (hold && q.path == RIGHTS) Thread.sleep(13000)
            sample.respond(q)
        }
        enter()
        val item = runAction { open(42) }.rows.single()
        hold = true
        val error = runAction { send(Command(Action.NOTE, item, "Проверка")) }.error
        assertTrue(error, error.contains("Не отправлено") && error.contains("время проверки прав"))
        assertFalse(routes.any { it.endsWith("comments") })
    }

    @Test fun privateTraceIsOptInAndEndsWithSession() {
        val marker = "SENSITIVE" + UUID.randomUUID()
        start { q -> sample.respond(q) }
        enter()
        assertEquals("", reader.summary())
        val item = runAction { diagnostics(true); open(42) }.rows.single()
        runAction { send(Command(Action.NOTE, item, marker)) }
        val trace = reader.summary()
        assertTrue(trace, trace.contains("Попыток записи 1 · подтверждено 1"))
        assertTrue(trace.contains("POST /admin/tickets/{id}/comments"))
        val test = ActionTrace(Board.MINE, false, ActionTrace.Event.REFRESH)
        test.add(marker, "/admin/clients/654321?$marker", 1000, 403, HttpFailure(403))
        test.add("GET", "/$marker", 1000, null, java.io.IOException(marker))
        for (s in listOf(marker, "654321", "/42", "Bearer", server.address, "Садовая", "Север"))
            assertFalse((trace + test.summary()).contains(s))
        runBlocking(main) { reader.logout() }
        assertTrue(!reader.diagnostic && reader.summary().isEmpty())
    }

    @Test fun cancelFormDuringSharedRevocation() {
        val release = CountDownLatch(1)
        start { q ->
            when {
                q.path == "/admin/departments/" -> Reply(403)
                q.path == RIGHTS && routes.contains("/admin/departments/") -> {
                    release.await(6, TimeUnit.SECONDS)
                    Reply(200, """{"permissions":[]}""")
                }
                else -> sample.respond(q)
            }
        }
        enter()
        runBlocking {
            withTimeout(10000) {
                val job = launch(main) { runCatching { reader.choices(Catalog.TEAMS, 0) } }
                reader.page.first { it.checking }
                job.cancel()
                release.countDown()
                val page = reader.page.first { !it.checking }
                assertTrue(page.error, page.error.contains("права") && page.rows.isEmpty())
                job.join()
            }
        }
    }

    @Test fun primaryChecksAndSafeErrorSnapshot() {
        val responses = ConcurrentLinkedQueue<Reply>()
        start { q ->
            if (q.path == RIGHTS && responses.isNotEmpty()) responses.remove() else sample.respond(q)
        }
        runBlocking(main) { reader.diagnostics(true) }
        enter()
        assertTrue(reader.summary().contains("Первичная проверка"))
        for ((response, label) in listOf(
            Reply(200, "{}") to "Неверная схема",
            Reply(200, """{"permissions":true}""") to "Неверная схема",
            Reply(200, "{") to "повреждённый JSON",
            Reply(200, """{"permissions":[]}""") to "просмотр запрещён",
            Reply(403) to "Проверка отклонена",
            Reply(503) to "503"
        )) {
            responses.add(response)
            val page = runAction { refresh() }
            val saved = reader.lastError
            assertTrue(page.rows.isEmpty() && page.error.isNotBlank())
            for (part in listOf(BuildConfig.VERSION_NAME, label, "запросов 1", "Попыток записи 0", "Обновление"))
                assertTrue(saved, part in saved)
            assertTrue(runAction { resume() }.rows.isNotEmpty())
            assertEquals(saved, reader.lastError)
        }
        responses.add(Reply(401))
        assertTrue(runAction { refresh() }.rows.isNotEmpty())
        assertTrue(reader.summary().contains("После обновления токена"))
        assertTrue(reader.summary().contains("Ответ на 401"))
        responses.addAll(listOf(Reply(401), Reply(401)))
        assertFalse(runAction { refresh() }.signedIn)
        assertFalse(reader.diagnostic)
        assertTrue(reader.lastError.isBlank())
    }

    @Test fun manyAuthorsUseOneDirectoryAndRespectRevocation() {
        var mode = 0
        val path = "/admin/admins/"
        start { q ->
            val response = requireNotNull(sample.respond(q))
            when {
                q.path == "/admin/tickets/42" -> {
                    val ticket = Json.parseToJsonElement(response.json).jsonObject
                    val comments = JsonArray((7..12).map {
                        buildJsonObject {
                            put("id", it); put("actor_id", it)
                            put("date_created", "2026-01-01T12:00:00Z"); put("comment", "Тест")
                        }
                    })
                    Reply(200, JsonObject(ticket + ("comments" to comments)).toString())
                }
                q.path == path && mode == 1 -> Reply(503)
                q.path == path -> Reply(200, (7..12).joinToString(",", "[", "]") {
                    """{"employee_id":$it,"first_name":"Автор","last_name":"Тест","department_id":1,"enabled":${it != 12}}"""
                })
                q.path == RIGHTS && mode == 2 -> Reply(200, """{"permissions":["ticket.view"]}""")
                else -> response
            }
        }
        enter()
        val page = runAction { open(42) }
        assertEquals(6, page.staff.size)
        assertFalse(page.staff.single { it.id == 12L }.enabled)
        assertEquals(1, routes.count { it == path })
        assertFalse(routes.any { it.matches(Regex("/admin/admins/[0-9]+")) })
        mode = 1
        val partial = runAction { refresh() }
        assertTrue(partial.rows.size == 1 && partial.staff.isEmpty() && partial.readIssue.contains("Сотрудники"))
        mode = 2
        val denied = runAction { refresh() }
        assertTrue(denied.staff.isEmpty() && ADMIN !in denied.actor)
        assertEquals(2, routes.count { it == path })
    }

    @Test fun sharedCatalogAndBoundedSearch() {
        val data = (1..10000).joinToString(",", "[", "]") {
            val name = when (it) {
                9999, 10000 -> "Север Ёлка"
                41 -> "Сервис 24"
                42, 43 -> "Близнецы"
                44 -> "Север"
                else -> "Северный $it"
            }
            val address = when(it) { 9999 -> "Лесная, 5"; 10000 -> "Береговая, 7"; else -> "" }
            """{"name":"$name","address":"$address","client_id":$it,"enabled":${it != 44}}"""
        }
        start { q -> if (q.path == "/admin/clients/") Reply(200, data) else sample.respond(q) }
        enter()
        runAction { switch(Board.HISTORY) }
        assertFalse(routes.contains("/admin/clients/"))
        fun heap(): Long {
            System.gc()
            Thread.sleep(100)
            return Runtime.getRuntime().run { totalMemory() - freeMemory() }
        }
        val (rows, active) = runBlocking(main) {
            val a = async { reader.choices(Catalog.CLIENTS, 0) }
            val b = async { reader.choices(Catalog.CLIENTS, 0, true) }
            a.await() to b.await()
        }
        // Amplify a retained projection, independent strings (exclude HTTP/JSON temporaries).
        heap()
        val before = heap()
        val copies = List(16) { rows.map { it.copy(name = String(it.name.toCharArray())) } }
        val footprint = (heap() - before) / copies.size
        java.lang.ref.Reference.reachabilityFence(copies)
        assertEquals(10000, rows.size)
        assertEquals(9999, active.size)
        assertTrue(suggestions(rows, "  ").isEmpty())
        assertEquals(44L, suggestions(rows, "СЕВЕР").first().id)
        assertFalse(suggestions(active, "Север").any { it.id == 44L })
        assertEquals(8, suggestions(rows, "се").size)
        assertTrue(suggestions(rows, "9999").isEmpty())
        assertEquals(41L, suggestions(rows, "сервис 24").single().id)
        assertTrue(suggestions(rows, "Близнецы").single { it.id == 42L }.ambiguous)
        assertEquals(listOf("Лесная, 5", "Береговая, 7"),
            suggestions(rows, "Север Ёлка").filterNot { it.ambiguous }.map { it.hint })
        val duplicates = List(9) { Choice(it.toLong(), "Филиал", hint = (it % 8).toString()) }
        assertTrue(suggestions(duplicates, "Филиал").first().ambiguous)
        val output = java.io.File("build/a32").apply { mkdirs() }.resolve("search.csv")
        output.writeText("iteration,bodyBytes,heapDeltaBytes,searchUs\n")
        repeat(21) {
            val start = System.nanoTime()
            val result = suggestions(rows, "  сеВер   елкА  ")
            val delay = (System.nanoTime() - start) / 1000
            assertEquals(listOf(9999L, 10000L), result.map { row -> row.id })
            output.appendText("$it,${data.encodeToByteArray().size},$footprint,$delay\n")
        }
        runBlocking(main) { reader.choices(Catalog.CLIENTS, 0) }
        assertEquals(1, routes.count { it == "/admin/clients/" })
    }
}
