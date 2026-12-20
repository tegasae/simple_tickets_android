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
    val updated: Instant = Instant.now(),
)

internal class Reader(private val connect: () -> Loopback = {
    Loopback(SyntheticApi()::respond)
}) : ViewModel() {
    @Volatile private var closed = false
    private val fixture = lazy {
        connect().also { if (closed) it.close() }
    }
    private val state = MutableStateFlow(Page())
    val page = state.asStateFlow()
    private var session: Session? = null
    private var generation = 0L
    private var reading: Job? = null
    private var anchor: Long? = null
    private var previousIndex = 0
    private var offset = 0
    var restoredIndex = 0
        private set
    var restoredOffset = 0
        private set
    var focus: Long? = null
        private set

    fun position(first: Long, index: Int, pixels: Int) {
        anchor = first
        previousIndex = index
        offset = pixels
    }

    private var selection = 0
    fun focused() { focus = null }

    fun login(user: String, password: String) {
        if (state.value.loading || session != null) return
        val attempt = ++generation
        state.value = Page(loading = true)
        viewModelScope.launch {
            try {
                // Even a login completed after local cancellation must be revoked.
                val opened = withContext(Dispatchers.IO + NonCancellable) {
                    fixture.value.api.login(user, password)
                }
                if (attempt != generation) {
                    revoke(opened, attempt)
                    return@launch
                }
                session = opened
                load(null)
            } catch (e: Exception) {
                if (generation == attempt) state.value = Page(error = errorText(e))
            }
        }
    }

    fun open(id: Long) {
        selection = state.value.rows.indexOfFirst { it.id == id }.coerceAtLeast(0)
        focus = id
        load(id)
    }

    fun back() = load(null)
    fun refresh() = load(state.value.detailId)

    private fun load(id: Long?, message: String = "") {
        val active = session ?: return
        val request = ++generation
        reading?.cancel()
        state.value = Page(signedIn = true, detailId = id, loading = true, message = message)
        reading = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    active.updateRights()
                    ensureActive()
                    val queue = if (id == null) active.mine() else null
                    val rows = queue?.rows ?: listOfNotNull(active.detail(requireNotNull(id)))
                    ensureActive()
                    val companies = rows.map { it.client }.distinct().map { client ->
                        async {
                            directory { active.organization(client) }?.let { client to it }
                        }
                    }
                    val contact = if (id != null && rows.singleOrNull()?.contact?.let { it > 0 } == true) {
                        directory { active.contact(rows.single()) }
                    } else null
                    val names = companies.awaitAll().filterNotNull().toMap()
                    if (!active.allowed(VIEW)) throw Forbidden()
                    Page(
                        signedIn = true, detailId = id, rows = rows,
                        message = if (queue?.incomplete == true) "Список изменился. Обновите данные." else message,
                        companies = if (active.allowed(CLIENT)) names else emptyMap(),
                        contact = contact.takeIf { active.allowed(USER) },
                        clientAccess = active.allowed(CLIENT), contactAccess = active.allowed(USER)
                    )
                }
                if (request != generation) return@launch
                if (id != null && result.rows.isEmpty()) {
                    load(null, "№$id больше не назначена вам")
                } else {
                    if (id == null) restore(result.rows)
                    state.value = result
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (generation != request) return@launch
                when {
                    e is SignInAgain -> logout("Сеанс завершён. Войдите снова.")
                    id != null && e is HttpFailure && e.status == 404 ->
                        load(null, "№$id недоступна")
                    else -> state.value = Page(signedIn = true, detailId = id, error = errorText(e))
                }
            }
        }
    }

    private fun restore(rows: List<Ticket>) {
        val index = rows.indexOfFirst { it.id == anchor }
        restoredIndex = if (index >= 0) index else previousIndex.coerceAtMost(rows.lastIndex).coerceAtLeast(0)
        restoredOffset = if (index >= 0) offset else 0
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
        anchor = null
        focus = null
        previousIndex = 0
        offset = 0
        session?.let { revoke(it, generation) }
        session = null
    }

    override fun onCleared() {
        generation++
        closed = true
        session?.retire()
        if (fixture.isInitialized()) fixture.value.close()
    }
}

private fun <T> directory(get: () -> T): T? = try {
    get()
} catch (_: Forbidden) {
    null
} catch (_: InvalidData) {
    null
} catch (_: IOException) {
    null
}

private fun errorText(error: Exception): String = when (error) {
    is RightsUnavailable -> "Не удалось проверить права. Повторите попытку."
    is Forbidden -> "Нет права просмотра заявок"
    is HttpFailure -> when (error.status) {
        401 -> "Проверьте логин и пароль"
        403 -> "Нет доступа"
        404 -> "Заявка недоступна"
        else -> "Сервер не смог обработать запрос"
    }
    is IOException -> "Не удалось обновить данные. Проверьте связь."
    is InvalidData -> "Получены неполные или повреждённые данные"
    else -> "Не удалось загрузить данные"
}
