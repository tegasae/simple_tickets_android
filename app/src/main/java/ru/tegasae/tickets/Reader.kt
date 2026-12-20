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
    val writing: Boolean = false
)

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
        connection.check()
        "Соединение установлено. $info"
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
        scoped = !direct
        selection = state.value.rows.indexOfFirst { it.id == id }.coerceAtLeast(0)
        focus = if (direct) null else id
        load(id)
    }
    fun switch(next: Board) {
        if (state.value.writing) return
        draft = null
        board = next
        focus = null
        load(null)
    }
    fun filter(value: Choice?) {
        positions[board] = Position().apply { filter = value }
        switch(board)
    }
    fun back() { if (!state.value.writing) { draft = null; load(null) } }
    fun refresh() { if (!state.value.writing) load(state.value.detailId) }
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
        return generation
    }
    private fun io(active: Session, request: Long) =
        Dispatchers.IO + active.stamp.asContextElement(request)

    private fun load(id: Long?, message: String = "") {
        val active = session ?: return
        val request = next(active)
        val pending = Page(true, id, loading = true, message = message, board = board,
            generation = request)
        val filter = place.filter
        val restrict = scoped
        state.value = pending
        reading = viewModelScope.launch {
            try {
                val result = withContext(io(active, request)) {
                    active.updateRights()
                    val who = active.actor(local)
                    val approved = filter.takeIf { CLIENT in who }
                    val queue = if (id == null) active.board(who, pending.board, approved?.id ?: 0) else null
                    val ticket = id?.let { active.ticket(it) }?.takeIf {
                        if (restrict) who.sees(it, pending.board) else it.code in initialStates ||
                            Board.entries.any { b -> who.sees(it, b) }
                    }
                    val companies = if (ticket == null) emptyMap() else
                        directory { mapOf(ticket.client to active.organization(ticket.client)) }.orEmpty()
                    val contact = if (ticket != null && ticket.contact > 0)
                        directory { active.contact(ticket) } else null
                    val staff = if (ticket != null) directory { active.choices(Catalog.STAFF, enabledOnly = false) } else null
                    val teams = if (ticket != null) directory { active.choices(Catalog.TEAMS, enabledOnly = false) } else null
                    if (!active.allowed(VIEW)) throw Forbidden()
                    if (who.rights != active.grants) throw RightsUnavailable()
                    val note = when {
                        queue?.incomplete == true -> "Список изменился. Обновите данные."
                        certificateInfo.startsWith("Внимание") -> certificateInfo
                        else -> ""
                    }
                    pending.copy(loading = false, rows = queue?.rows ?: listOfNotNull(ticket),
                        actor = who, filter = approved, message = listOf(message, note).filter { it.isNotBlank() }.joinToString(" "),
                        companies = companies, contact = contact, clientAccess = CLIENT in who,
                        contactAccess = USER in who, staff = staff.orEmpty(), teams = teams.orEmpty(),
                        updated = Instant.now())
                }
                if (request != generation) return@launch
                if (!result.clientAccess) positions.clear()
                if (id != null && result.rows.isEmpty()) {
                    load(null, if (!restrict) "$message №$id недоступна в ваших списках"
                        else if (board == Board.MINE || board == Board.WORK)
                        "№$id больше не назначена вам" else "№$id больше не в этом списке")
                } else {
                    draft = draft?.takeIf { d ->
                        d.actor == result.actor && if (d.t == null) id == null && result.actor.canCreate
                        else id == d.t.id && result.rows.single().copy(seconds = d.t.seconds) == d.t &&
                            d.a in result.actor.actions(d.t)
                    }
                    if (id == null) restore(result.rows)
                    state.value = result
                }
            } catch (e: Exception) {
                if (request != generation || e is CancellationException) return@launch
                if (id != null && e is HttpFailure && e.status == 404) load(null, "$message №$id недоступна")
                else failed(e, pending)
            }
        }
    }

    private fun failed(e: Exception, previous: Page) {
        if (e is SignInAgain) logout(previous.message + " Сеанс завершён. Войдите снова.")
        else state.value = Page(true, previous.detailId, message = previous.message, error = errorText(e),
            board = board, generation = next(requireNotNull(session)))
    }

    suspend fun choices(kind: Catalog, client: Long): List<Choice> {
        val active = session ?: throw Obsolete()
        val request = generation
        return try {
            val rows = withContext(io(active, request) + active.task.asContextElement(currentCoroutineContext().job)) {
                active.choices(kind, client, kind != Catalog.CLIENTS || state.value.board != Board.HISTORY)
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
        if (page.loading || page.error.isNotEmpty() || command.ticket?.id != page.detailId) return
        val request = next(active)
        draft = null
        state.value = Page(true, page.detailId, loading = true, writing = true, board = board, generation = request)
        viewModelScope.launch {
            try {
                val result = withContext(io(active, request)) { active.submit(command, local) }
                if (generation != request) return@launch
                scoped = false
                val note = when (command.action) {
                    Action.NEW -> "№${result.id} зарегистрирована. ${result.state}"
                    Action.RECORD, Action.FINISH -> "Работа сдана. Проверьте результат и время."
                    Action.NOTE -> "Комментарий добавлен"
                    else -> "№${result.id} · ${result.state}"
                }
                load(result.id, note)
            } catch (e: Exception) {
                if (generation != request) return@launch
                val problem = if (e is Partial) e.failure else e
                val prefix = if (e is Partial) "Отдел сохранён. Назначение не подтверждено. " else ""
                val notice = prefix + when (problem) {
                    is Uncertain -> "Результат неизвестен. Сверьте список, карточку или веб-версию до повтора."
                    is Changed -> "Заявка или права изменились. Проверьте данные."
                    is Forbidden -> "Нет права на действие. Обновляем данные."
                    else -> errorText(problem)
                }
                if (problem is SignInAgain) logout(prefix + "Сеанс истёк. Сверьте данные после входа.")
                else load(page.detailId, notice)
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
        draft = null
        positions.clear()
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
    is LostKey -> "Ключ недоступен. Введите данные заново."
    is NoDepartment -> "Не удалось подтвердить ваш отдел. История недоступна."
    is javax.net.ssl.SSLPeerUnverifiedException -> "Не удалось подтвердить имя узла в сертификате."
    is javax.net.ssl.SSLException, is java.security.cert.CertificateException ->
        "Ошибка HTTPS. Проверьте доверие, срок сертификата и дату на телефоне."
    is RightsUnavailable -> "Не удалось проверить права. Повторите попытку."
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
