package ru.tegasae.tickets

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

@Composable
internal fun Directory(reader: Reader, page: Page, kind: Catalog, client: Long = 0,
                       eligible: (Choice) -> Boolean = { true }, onPick: (Choice) -> Unit) {
    var query by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<Choice>?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(kind, client, query.isNotBlank()) {
        if (query.isBlank() || items != null) return@LaunchedEffect
        error = ""
        if (kind.right !in page.actor) error = "Нет права на справочник"
        else try { items = reader.choices(kind, client) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { error = if (e is Forbidden) "Нет доступа" else "Справочник недоступен. " + errorText(e) }
    }
    Input(when (kind) {
        Catalog.STAFF -> "Имя сотрудника"
        Catalog.CLIENTS -> "Поиск по клиенту"
        Catalog.CONTACTS -> "Контактное лицо"
        Catalog.TEAMS -> "Название отдела"
    }, query) { query = it }
    if (query.isBlank()) return
    var count by remember(query) { mutableIntStateOf(40) }
    val results = items?.let { suggestions(it.filter(eligible), query, count + 1) }
    when {
        error.isNotEmpty() -> { Notice(error); CopyFailure(reader) }
        results == null -> LinearProgressIndicator()
        results.isEmpty() -> Text("Совпадений нет")
        else -> {
            for (c in results.take(count)) Suggestion(c, false, onPick)
            if (results.size > count) TextButton({ count += 40 }, action) { Text("Показать ещё") }
        }
    }
}

internal fun parseLocal(value: String, zone: ZoneId = ZoneId.systemDefault()): Instant? = runCatching {
    val date = LocalDateTime.parse(value.trim(), DateTimeFormatter.ofPattern("dd.MM.uuuu HH:mm")
        .withResolverStyle(ResolverStyle.STRICT))
    date.toInstant(zone.rules.getValidOffsets(date).single())
}.getOrNull()

// Volatile editor state. Never put client details or passwords into a saved-state Bundle.
internal class Draft(val a: Action, val t: Ticket?, val actor: Actor, p: Page, fixed: Boolean) {
    var team by mutableStateOf(Choice(t?.department ?: 0, p.department(t?.department ?: 0)))
    var client by mutableStateOf<Choice?>(null)
    var contact by mutableStateOf<Choice?>(null)
    var executor by mutableStateOf<Choice?>(null)
    var title by mutableStateOf("")
    var description by mutableStateOf("")
    var note by mutableStateOf("")
    var plan by mutableStateOf("")
    var urgency by mutableStateOf(Urgency.NORMAL)
    var remote by mutableStateOf(fixed)
    var interval by mutableStateOf(false)
    var minutes by mutableStateOf("")
    var start by mutableStateOf("")
    var end by mutableStateOf("")
}

@Composable
internal fun CommandForm(a: Action, t: Ticket?, reader: Reader, p: Page, input: ClientInput, back: () -> Unit) {
    val fixed = a == Action.DISTANT || a == Action.RESUME && WORK !in p.actor
    val draft = remember { reader.draft ?: Draft(a, t, p.actor, p, fixed) }
    SideEffect { reader.draft = draft }
    with(draft) {
        var pick by remember { mutableStateOf<Catalog?>(null) }
        var changing by remember { mutableStateOf(false) }
        var confirm by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf("") }
        val teamLabel = if (team.id == t?.department && team.id > 0) p.department(team.id) else team.name
        val assign = a == Action.GIVE || a == Action.REPLACE
        val kind = pick
        if (kind != null) {
            Sheet(when (kind) {
                Catalog.TEAMS -> "Отдел"
                Catalog.CLIENTS -> "Клиент"
                Catalog.CONTACTS -> "Контакт"
                Catalog.STAFF -> "Исполнитель"
            }, { pick = null }) {
                if (kind == Catalog.CONTACTS) TextButton({ contact = null; pick = null }) { Text("Без контакта") }
                if (kind == Catalog.TEAMS && a == Action.NEW)
                    TextButton({ team = Choice(0, "Не выбран"); pick = null }) { Text("Выбрать позже") }
                Directory(reader, p, kind, client?.id ?: 0,
                    { kind != Catalog.STAFF || it.department == team.id && p.actor.canPick(requireNotNull(t), it.id) }) {
                    when (kind) {
                        Catalog.TEAMS -> { team = it; executor = null }
                        Catalog.STAFF -> executor = it
                        Catalog.CLIENTS -> error("Use ClientSearch")
                        Catalog.CONTACTS -> contact = it
                    }
                    pick = null
                }
            }
            return
        }
        if (changing) AlertDialog(onDismissRequest = { changing = false },
            title = { Text("Сменить клиента?") },
            text = { Text("Контакт, тема, описание и комментарий будут очищены.") },
            confirmButton = { TextButton({
                client = null; changing = false; contact = null; title = ""; note = ""; description = ""
            }) { Text("Сменить") } },
            dismissButton = { TextButton({ changing = false }) { Text("Отмена") } })
        Sheet(a.label, back) {
            if (t != null) Text("№${t.id} · ${t.title}", style = type.titleMedium)
            if (a == Action.NEW) {
                Notice("Регистрация обращения без назначения исполнителя")
                ClientSearch(reader, p, client, input, registration = true) { selected ->
                    if (client != null && (contact != null || title.isNotEmpty() ||
                        note.isNotEmpty() || description.isNotEmpty())) changing = true
                    else client = selected
                }
                if (client != null && USER in p.actor) OutlinedButton({ pick = Catalog.CONTACTS }, action) {
                    Text(contact?.caption ?: "Выбрать контакт")
                }
                Input("Тема", title, true) { title = it }
                Input("Описание", description, true) { description = it }
                Text("Срочность", style = type.titleMedium)
                Urgency.entries.forEach { u ->
                    TextButton({ urgency = u }, action) { Text((if (u == urgency) "✓  " else "") + u.label) }
                }
                Input("Плановая дата · ДД.ММ.ГГГГ", plan) { plan = it }
                if (RECOMMEND in p.actor) Toggle("Рекомендовать удалённую работу", remote) { remote = it }
            }
            if (a == Action.REPLACE) Text("Сейчас — " + p.person(requireNotNull(t).owner))
            if (a == Action.NEW || assign) {
                if (DEPT in p.actor && (a == Action.NEW || a == Action.GIVE && OP in p.actor))
                    OutlinedButton({ pick = Catalog.TEAMS }, action) { Text("Отдел · " + teamLabel) }
                else Text("Отдел · " + teamLabel)
            }
            if (assign) {
                OutlinedButton({ pick = Catalog.STAFF }, action, enabled = team.id > 0) {
                    Text(executor?.caption ?: "Выбрать исполнителя")
                }
                if (team.id != t?.department) Notice("Сначала сохранится отдел, затем назначение.")
            }
            if (a in setOf(Action.START, Action.RESUME, Action.RECORD, Action.DISTANT)) {
                if (fixed) Text("Удалённая работа")
                else {
                    Toggle("Удалённая работа", remote) { remote = it }
                    Text(if (remote) "Удалённо" else "Выезд")
                }
            }
            if (a == Action.RECORD) {
                Toggle("Указать начало и окончание", interval) { interval = it }
                if (interval) {
                    Text("ДД.ММ.ГГГГ ЧЧ:ММ · " + ZoneId.systemDefault().id)
                    Input("Начало", start) { start = it }
                    Input("Окончание", end) { end = it }
                } else Input("Длительность в минутах", minutes) { minutes = it }
            }
            val finish = a == Action.RECORD || a == Action.FINISH
            if (finish) Notice("После сдачи вы сможете проверить результат. Подтверждение выполняется отдельно.")
            if (a == Action.CONFIRM) Notice("Заявка будет закрыта. Результат — " + t?.result.orEmpty().ifBlank { "без текста" })
            if (a != Action.NOTE) Text("Комментарий к статусу может увидеть клиент.", style = type.bodySmall)
            Input(when {
                finish -> "Результат"
                a == Action.NOTE -> "Технический комментарий"
                else -> "Комментарий"
            }, note, true) { note = it }
            Notice(error)
            val date = runCatching { LocalDate.parse(plan.trim(),
                DateTimeFormatter.ofPattern("dd.MM.uuuu").withResolverStyle(ResolverStyle.STRICT)) }.getOrNull()
            val cmd = Command(a, t, note, team.id, executor?.id ?: 0, remote, client?.id ?: 0, contact?.id ?: 0,
                title, description, urgency, date, if (interval) null else minutes.toIntOrNull()?.times(60L),
                if (interval) parseLocal(start) else null, if (interval) parseLocal(end) else null)
            Button({
                error = when {
                    a == Action.NEW && client == null -> "Выберите клиента"
                    a == Action.NEW && (title.trim().length !in 2..4000 || description.length > 4000) ->
                        "Тема от 2 до 4000 знаков, описание до 4000"
                    plan.isNotBlank() && (date == null || date < LocalDate.now(ZoneOffset.UTC)) ->
                        "Проверьте дату. Не раньше сегодняшнего дня по UTC."
                    a == Action.NOTE && note.isBlank() -> "Введите комментарий"
                    note.trim().length > 1000 -> "Допустимо до 1000 знаков"
                    assign && executor == null -> "Выберите отдел и исполнителя"
                    a == Action.RECORD && !cmd.validTime(Instant.now()) ->
                        "Нужны положительная длительность или корректный интервал без будущих дат."
                    else -> ""
                }
                if (error.isBlank()) {
                    if (assign) confirm = true else reader.send(cmd)
                }
            }, action.testTag("submit")) {
                Text(when (a) {
                    Action.NEW -> "Зарегистрировать"
                    Action.NOTE -> "Добавить"
                    Action.RECORD, Action.FINISH -> "Сдать на проверку"
                    else -> a.label
                })
            }
            TextButton(back, action) { Text("Отмена") }
            if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Подтвердите назначение") },
                text = { Text("№${t?.id} · $teamLabel\n${executor?.caption}") },
                confirmButton = { TextButton({ confirm = false; reader.send(cmd) }) { Text("Назначить") } },
                dismissButton = { TextButton({ confirm = false }) { Text("Отмена") } })
        }
    }
}
