package ru.tegasae.tickets

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class Page(
    val signedIn: Boolean = false,
    val detailId: Long? = null,
    val loading: Boolean = false,
    val message: String = "",
    val error: String = "",
    val rows: List<Ticket> = emptyList(),
    val companies: Map<Long, Organization> = emptyMap(),
    val contact: Contact? = null,
    val clientAccess: Boolean = false,
    val contactAccess: Boolean = false,
    val board: Board = Board.MINE,
    val filter: Choice? = null,
    val actor: Actor = Actor(),
    val missing: Set<Long> = emptySet(),
    val staff: List<Choice> = emptyList(),
    val teams: List<Choice> = emptyList(),
    val updated: Instant = Instant.now(),
    val generation: Long = 0,
    val resolving: Boolean = false,
    val checking: Boolean = false,
    val partial: Boolean = false,
    val readIssue: String = "",
    val outcome: Outcome? = null,
    val writing: Boolean = false
)

internal enum class Outcome(val retry: String) {
    NOT_SENT("Проверить доступ"), CONFIRMED("Обновить карточку"), UNKNOWN("Сверить"),
    PARTIAL("Обновить карточку"), REJECTED("Проверить доступ")
}

internal class Reader(private val connect: () -> Loopback = {
    Loopback(SyntheticApi()::respond)
}) : ViewModel() {
    @Volatile private var closed = false
    private val fixtures = java.util.concurrent.ConcurrentHashMap<String, Loopback>()
    private val state = MutableStateFlow(Page())
    val page = state.asStateFlow()
    private var session: Session? = null
    private var generation = 0L
    private var reading: Job? = null
    private var board = Board.MINE
    private var clients: Deferred<List<Choice>>? = null
    private var catalogRevision = -1L
    private var lastOutcome: Outcome? = null
    private var notice = ""
    private var trace: ActionTrace? = null
    private var traceNumber = 0L
    var diagnostic = false
        private set
    fun diagnostics(enable: Boolean) {
        diagnostic = enable
        trace = null
    }
    fun summary() = trace?.summary().orEmpty()
    private fun beginTrace() {
        trace = if (diagnostic) ActionTrace(++traceNumber) else null
    }
    fun reconciled() {
        val current = state.value
        if (current.loading || current.checking || current.partial || current.error.isNotEmpty() ||
            lastOutcome != Outcome.UNKNOWN) return
        forgetResult(force = true)
        state.value = current.copy(message = "", outcome = null)
    }
    private fun forgetResult(force: Boolean = false) {
        if (!force && lastOutcome == Outcome.UNKNOWN) return
        lastOutcome = null
        notice = ""
    }
    private fun discard() {
        draft = null
        positions.clear()
        clients?.cancel()
        clients = null
        catalogRevision = -1L
    }
    var draft: Draft? = null
    private var scoped = false
    private var profileStore: Profiles? = null
    val book get() = requireNotNull(profileStore)
    private var local = true
    @Volatile private var certificateInfo = ""
    @Volatile private var viewport = emptySet<Long>()
    private val slots = kotlinx.coroutines.sync.Semaphore(4)
    private val requested = mutableSetOf<Long>()
    private class Position {
        var anchor: Long? = null
        var index = 0
        var offset = 0
        var filter: Choice? = null
    }
    private val positions = mutableMapOf<Board, Position>()
    private val place get() = positions.getOrPut(board) { Position() }
    var restoredIndex = 0
        private set
    var restoredOffset = 0
        private set
    var focus: Long? = null
        private set
    private var selection = 0
    fun focused() { focus = null }

    fun position(first: Long, index: Int, pixels: Int) {
        place.anchor = first
        place.index = index
        place.offset = pixels
    }

    fun init(context: android.content.Context) {
        if (profileStore == null) attach(Profiles(context.applicationContext))
    }

    fun attach(profiles: Profiles) {
        check(profileStore == null)
        profileStore = profiles
        val p = book.selected
        if (p.mayAuto && !p.http) login(p.login, "", true, true, true, automatic = true)
    }

    private fun api(p: Profile): Api {
        if (!p.local) return p.api { if (profileStore?.selected?.id == p.id) certificateInfo = it }
        val server = fixtures.computeIfAbsent(p.id) { connect() }
        if (closed) { server.close(); throw Obsolete() }
        return server.api
    }

    suspend fun check(p: Profile) = withContext(Dispatchers.IO) {
        var info = ""
        val connection = if (p.local) api(p) else p.api { info = it }
        val start = System.nanoTime()
        connection.check()
        val ms = (System.nanoTime() - start) / 1_000_000
        "Соединение установлено. Отклик /health — $ms мс. $info"
    }

    fun login(user: String, password: String, keepLogin: Boolean = false, keepPass: Boolean = false,
              auto: Boolean = false, automatic: Boolean = false, consent: String? = null) {
        if (state.value.loading || session != null) return
        val p = profileStore?.selected ?: Profile("demo", "Учебный", "")
        if (p.http && consent != p.address || automatic && !p.mayAuto) return
        val attempt = ++generation
        state.value = Page(loading = true, generation = attempt)
        local = p.local
        certificateInfo = ""
        viewModelScope.launch {
            try {
                val secret = if (password.isEmpty() && p.login == user) book.password(p) else password
                val opened = withContext(Dispatchers.IO + NonCancellable) { api(p).login(user, secret) }
                if (attempt != generation || profileStore?.selected?.id?.let { it != p.id } == true) {
                    revoke(opened, attempt)
                    return@launch
                }
                session = opened
                opened.rechecking = { epoch, busy, failure ->
                    viewModelScope.launch {
                        if (session === opened && epoch == generation) {
                            val page = state.value
                            if (!page.loading && page.error.isEmpty()) {
                                if (failure != null) failed(failure, page)
                                else if (!busy && page.actor.rights != opened.grants) {
                                    discard()
                                    failed(RightsUnavailable(), page)
                                } else state.value = page.copy(checking = busy || opened.checking)
                            }
                        }
                    }
                }
                val warn = if (!automatic && profileStore != null) runCatching {
                    book.remember(user, secret, keepLogin, keepPass, auto)
                    ""
                }.getOrElse { "Не удалось сохранить данные входа. Проверьте настройки." } else ""
                load(null, warn)
            } catch (e: Exception) {
                if (generation == attempt) state.value = Page(error = errorText(e), generation = attempt)
            }
        }
    }

    fun open(id: Long, direct: Boolean = false) {
        if (state.value.writing || session == null) return
        draft = null
        forgetResult()
        scoped = !direct
        selection = state.value.rows.indexOfFirst { it.id == id }.coerceAtLeast(0)
        focus = if (direct) null else id
        load(id)
    }
    fun switch(next: Board) {
        if (state.value.writing || board == next && state.value.detailId == null) return
        forgetResult()
        draft = null
        board = next
        focus = null
        load(null)
    }
    fun filter(value: Choice?) {
        if (state.value.writing) return
        forgetResult()
        focus = null
        positions[board] = Position().apply { filter = value }
        load(null)
    }
    fun back() { if (!state.value.writing) { draft = null; forgetResult(); load(null) } }
    fun refresh() {
        if (state.value.writing || session == null) return
        if (lastOutcome == Outcome.NOT_SENT || lastOutcome == Outcome.REJECTED) forgetResult()
        load(state.value.detailId, notice)
    }
    fun hide() {
        val current = state.value
        if (current.signedIn && !current.writing) {
            val request = next(requireNotNull(session))
            state.value = Page(true, current.detailId, loading = true, board = board, generation = request)
        }
    }

    private fun next(active: Session): Long {
        active.epoch = ++generation
        reading?.cancel()
        requested.clear()
        if (clients?.isCompleted == false || clients?.isCancelled == true) { clients?.cancel(); clients = null }
        return generation
    }
    private fun io(active: Session, request: Long) =
        Dispatchers.IO + active.stamp.asContextElement(request) + ActionTrace.current.asContextElement(trace)

    private fun load(id: Long?, message: String = "", afterWrite: Boolean = false) {
        if (!afterWrite) beginTrace()
        else trace?.stage = ActionTrace.Stage.SYNC
        val active = session ?: return
        val request = next(active)
        val feedback = if (lastOutcome == Outcome.UNKNOWN) notice else message
        val pending = Page(true, id, loading = true, message = feedback, board = board, outcome = lastOutcome,
            generation = request)
        val filter = place.filter
        val restrict = scoped
        state.value = pending
        reading = viewModelScope.launch {
            try {
                val result = withContext(io(active, request)) {
                    active.updateRights()
                    val item = id?.let { active.ticket(it) }
                    val who = active.actor(local, pending.board == Board.HISTORY || item?.closed == true ||
                        item?.code == "ready_for_review" && "ticket.executed.department" in active.grants)
                    val approved = filter.takeIf { CLIENT in who }
                    val queue = if (id == null) active.board(who, pending.board, approved?.id ?: 0) { rows ->
                        if (who.rights != active.grants || !active.allowed(VIEW)) throw RightsUnavailable()
                        viewModelScope.launch {
                            if (request == generation && (state.value.loading || state.value.partial)) {
                                if (state.value.loading) restore(rows)
                                state.value = pending.copy(rows = rows, loading = false, partial = true,
                                    filter = approved, actor = who, clientAccess = CLIENT in who,
                                    companies = state.value.companies, missing = state.value.missing)
                            }
                        }
                    } else null
                    val ticket = item?.takeIf {
                        if (restrict) who.sees(it, pending.board) else it.code in initialStates ||
                            Board.entries.any { b -> who.sees(it, b) }
                    }
                    if (!active.allowed(VIEW)) throw Forbidden()
                    if (who.rights != active.grants) throw RightsUnavailable()
                    val note = when {
                        queue?.incomplete == true -> "Список изменился. Обновите данные."
                        certificateInfo.startsWith("Внимание") -> certificateInfo
                        else -> ""
                    }
                    pending.copy(loading = false, rows = queue?.rows ?: listOfNotNull(ticket),
                        actor = who, filter = approved, message = listOf(feedback, note).filter { it.isNotBlank() }.joinToString(" "),
                        clientAccess = CLIENT in who, contactAccess = USER in who, resolving = ticket != null,
                        updated = Instant.now())
                }
                if (request != generation) return@launch
                if (!result.clientAccess) { positions.values.forEach { it.filter = null }; clients = null }
                if (id != null && result.rows.isEmpty()) {
                    draft = null
                    load(null, if (!restrict || message.isNotBlank()) "$message №$id недоступна в ваших списках"
                        else if (board == Board.MINE || board == Board.WORK)
                        "№$id больше не назначена вам" else "№$id больше не в этом списке")
                } else {
                    draft = draft?.takeIf { d ->
                        d.actor == result.actor && if (d.t == null) id == null && result.actor.canCreate
                        else id == d.t.id && result.rows.single().copy(seconds = d.t.seconds) == d.t &&
                            d.a in result.actor.actions(d.t)
                    }
                    if (id == null) restore(result.rows)
                    val updated = if (!afterWrite && lastOutcome != null && lastOutcome != Outcome.UNKNOWN) {
                        forgetResult()
                        result.copy(outcome = null, message = result.message.removePrefix(message).trim())
                    } else result
                    state.value = updated.copy(companies = state.value.companies, missing = state.value.missing)
                    if (id != null) enrich(active, updated, request)
                    if (generation == request && lastOutcome == Outcome.CONFIRMED) forgetResult()
                }
            } catch (e: Exception) {
                if (request != generation || e is CancellationException) return@launch
                if (state.value.partial && e is IOException && (e !is HttpFailure || e.status >= 500)) {
                    state.value = state.value.copy(readIssue = "Загружена часть истории. " + errorText(e))
                } else if (id != null && e is HttpFailure && e.status == 404 && lastOutcome == null) load(null, "$message №$id недоступна")
                else failed(e, pending)
            }
        }
    }

    // Publish the authorized ticket first. Each optional field can complete independently.
    private suspend fun enrich(active: Session, page: Page, request: Long) = coroutineScope {
        val ticket = page.rows.single()
        val missing = mutableListOf<String>()
        fun <T> fetch(label: String, get: () -> T, apply: (Page, T) -> Page) = launch {
            val answer = withContext(io(active, request)) {
                slots.acquire()
                try { runCatching { get() } } finally { slots.release() }
            }
            if (generation != request) return@launch
            val error = answer.exceptionOrNull()
            if (error is SignInAgain || error is RightsUnavailable || error is Obsolete) throw error
            if (VIEW !in active.grants) throw Forbidden()
            if (active.grants != page.actor.rights) throw RightsUnavailable()
            if (error == null) state.value = apply(state.value, answer.getOrThrow())
            else {
                missing += if (error is LookupFailed) "$label — ${error.reason}" else if (error is Forbidden) "$label — доступ запрещён" else "$label — нет данных"
                state.value = state.value.copy(readIssue = missing.joinToString(". "))
            }
        }
        if (CLIENT in page.actor) fetch("Организация", { active.organization(ticket.client) }) { old, company ->
            old.copy(companies = mapOf(ticket.client to company))
        }
        if (USER in page.actor && ticket.contact > 0) fetch("Контакт", { active.contact(ticket) }) { old, contact ->
            old.copy(contact = contact)
        }
        if (DEPT in page.actor && ticket.department > 0)
            fetch("Отдел", { active.choice(Catalog.TEAMS, ticket.department) }) { old, team ->
                old.copy(teams = listOf(team))
            }
        if (ADMIN in page.actor) {
            val ids = listOf(ticket.owner, ticket.lastOwner) + (ticket.events + ticket.comments).map { it.actor }
            for (id in ids.distinct().filter { it > 0 }.take(4))
                fetch("Сотрудник", { active.choice(Catalog.STAFF, id) }) { old, person ->
                    old.copy(staff = old.staff + person)
                }
        }
    }.also { if (request == generation) state.value = state.value.copy(resolving = false) }

    private fun failed(e: Exception, previous: Page) {
        if (e is Forbidden || e is Changed || e is SignInAgain) discard()
        if (e is SignInAgain) { logout(notice + " Сеанс завершён. Войдите снова."); return }
        val reason = errorText(e)
        val error = when (lastOutcome) {
            Outcome.CONFIRMED -> "$notice. Карточка не обновлена. $reason"
            Outcome.NOT_SENT -> "Не отправлено. $reason"
            Outcome.UNKNOWN, Outcome.PARTIAL, Outcome.REJECTED -> "$notice $reason"
            null -> reason
        }
        state.value = Page(true, previous.detailId, error = error, outcome = lastOutcome,
            board = board, generation = next(requireNotNull(session)))
    }

    fun retrySearch() {
        if (clients?.isCancelled == true) clients = null
    }

    suspend fun choices(kind: Catalog, client: Long, registration: Boolean = false): List<Choice> {
        val active = session ?: throw Obsolete()
        val request = generation
        return try {
            val rows = if (kind == Catalog.CLIENTS) {
                val revision = active.revision
                if (revision != catalogRevision) clients = null
                catalogRevision = revision
                val data = clients ?: run {
                    beginTrace()
                    trace?.stage = ActionTrace.Stage.SEARCH
                    viewModelScope.async(io(active, request)) {
                        active.choices(kind, 0, false)
                    }.also { clients = it }
                }
                val all = data.await()
                if (revision != active.revision || !active.allowed(CLIENT)) throw Forbidden()
                if (!registration && board == Board.HISTORY) all else all.filter { it.enabled }
            } else withContext(io(active, request) + active.task.asContextElement(currentCoroutineContext().job)) {
                active.choices(kind, client)
            }
            if (request != generation) throw Obsolete()
            if (active.grants != state.value.actor.rights) throw RightsUnavailable()
            rows
        } catch (e: Exception) {
            if (generation == request && (e is SignInAgain || e is RightsUnavailable ||
                active.grants != state.value.actor.rights)) failed(e, state.value)
            throw e
        }
    }

    // Called only for rows in the current viewport. Reuse successes and failures until refresh.
    fun visible(request: Long, clients: List<Long>) {
        val active = session ?: return
        if (request != generation || !state.value.clientAccess) return
        viewport = clients.toSet()
        for (id in clients.filter { requested.add(it) }) viewModelScope.launch {
            try {
                val name = withContext(io(active, request)) {
                    slots.acquire()
                    try {
                        if (id !in viewport) throw Obsolete()
                        directory { active.organization(id) }
                    } finally { slots.release() }
                }
                if (generation != request) return@launch
                val page = state.value
                if (active.grants != page.actor.rights) throw RightsUnavailable()
                state.value = if (name == null) page.copy(missing = page.missing + id)
                    else page.copy(companies = page.companies + (id to name))
            } catch (e: Exception) {
                if (request == generation && e is Obsolete) {
                    requested.remove(id)
                    if (id in viewport) visible(request, viewport.toList())
                } else if (request == generation && e !is CancellationException) failed(e, state.value)
            }
        }
    }

    fun send(command: Command) {
        val active = session ?: return
        val page = state.value
        if (page.loading || page.checking || page.outcome == Outcome.UNKNOWN || page.error.isNotEmpty() || command.ticket?.id != page.detailId) return
        forgetResult()
        beginTrace()
        val request = next(active)
        state.value = Page(true, page.detailId, loading = true, writing = true, board = board, generation = request)
        viewModelScope.launch {
            try {
                val result = withContext(io(active, request)) { active.submit(command, local) }
                if (generation != request) return@launch
                draft = null
                scoped = false
                lastOutcome = Outcome.CONFIRMED
                notice = when (command.action) {
                    Action.NEW -> "Заявка зарегистрирована. ${result.state}"
                    Action.RECORD, Action.FINISH -> "Работа сдана. Проверьте результат и время."
                    Action.NOTE -> "Комментарий добавлен"
                    else -> "Сохранено · ${result.state}"
                }
                load(result.id, notice, afterWrite = true)
            } catch (e: Exception) {
                if (generation != request) return@launch
                val problem = if (e is Partial) e.failure else e
                val partial = e is Partial
                val prefix = if (partial) "Отдел сохранён. " else ""
                if (problem is SignInAgain) {
                    logout(prefix + "Сеанс истёк. Войдите и сверьте данные.")
                    return@launch
                }
                if (!partial && problem !is Uncertain && problem !is Rejected && problem !is Changed &&
                    (problem !is HttpFailure || problem.status >= 500)) {
                    lastOutcome = Outcome.NOT_SENT
                    failed(problem, page)
                    return@launch
                }
                draft = null
                scoped = false
                lastOutcome = when {
                    problem is Uncertain -> Outcome.UNKNOWN
                    partial -> Outcome.PARTIAL
                    else -> Outcome.REJECTED
                }
                notice = prefix + when (problem) {
                    is Uncertain -> "Результат " + (if (partial) "назначения " else "") +
                        "неизвестен. Сверьте данные до новой отправки."
                    is Rejected -> if (partial) "Назначение отклонено. Проверьте права."
                        else "Действие отклонено. Проверьте права."
                    is Changed -> "Не отправлено. Заявка или права изменились."
                    else -> (if (partial) "Назначение не подтверждено. " else "Запрос отклонён. ") + errorText(problem)
                }
                load(page.detailId, notice, afterWrite = true)
            }
        }
    }

    private fun restore(rows: List<Ticket>) {
        val index = rows.indexOfFirst { it.id == place.anchor }
        restoredIndex = if (index >= 0) index else place.index.coerceAtMost(rows.lastIndex).coerceAtLeast(0)
        restoredOffset = if (index >= 0) place.offset else 0
        if (focus != null && rows.none { it.id == focus }) {
            focus = rows.getOrNull(selection.coerceAtMost(rows.lastIndex))?.id
        }
    }

    private fun revoke(old: Session, ticket: Long) {
        old.retire()
        viewModelScope.launch {
            val confirmed = withContext(Dispatchers.IO) { runCatching { old.logout() }.isSuccess }
            if (!confirmed && generation == ticket) {
                state.value = Page(message = "На телефоне выполнен выход. Отзыв сеанса на сервере не подтверждён.")
            }
        }
    }

    fun logout(message: String = "") {
        generation++
        reading?.cancel()
        state.value = Page(message = message)
        if (runCatching { profileStore?.block() }.isFailure)
            state.value = Page(error = "Ошибка хранилища. Проверьте данные входа.")
        discard()
        forgetResult(force = true)
        diagnostics(false)
        board = Board.MINE
        focus = null
        scoped = false
        session?.let { revoke(it, generation) }
        session = null
    }

    override fun onCleared() {
        generation++
        closed = true
        session?.retire()
        fixtures.values.forEach { it.close() }
    }
}

internal fun <T> directory(get: () -> T): T? = try {
    get()
} catch (_: Forbidden) {
    null
} catch (_: InvalidData) {
    null
} catch (_: IOException) {
    null
}

internal fun errorText(error: Exception): String = when (error) {
    is LookupFailed -> error.reason
    is LostKey -> "Ключ недоступен. Введите данные заново."
    is NoDepartment -> "Не удалось подтвердить ваш отдел. История недоступна."
    is javax.net.ssl.SSLPeerUnverifiedException -> "Не удалось подтвердить имя узла в сертификате."
    is javax.net.ssl.SSLException, is java.security.cert.CertificateException ->
        "Ошибка HTTPS. Проверьте доверие, срок сертификата и дату на телефоне."
    is RightsUnavailable -> error.reason
    is java.io.InterruptedIOException -> "Время ожидания истекло. Проверьте связь."
    is Forbidden -> "Нет права просмотра заявок"
    is HttpFailure -> when (error.status) {
        401 -> "Проверьте логин и пароль"
        403 -> "Нет доступа"
        409 -> "Конфликт изменений. Сверьте данные."
        422 -> "Проверьте поля и даты."
        404 -> "Заявка недоступна"
        else -> "Сервер не смог обработать запрос"
    }
    is IOException -> "Не удалось обновить данные. Проверьте связь."
    is InvalidData -> "Получены неполные или повреждённые данные"
    else -> "Не удалось загрузить данные"
}
