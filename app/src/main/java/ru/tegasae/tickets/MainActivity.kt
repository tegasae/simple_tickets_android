package ru.tegasae.tickets

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.*
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    private val reader by viewModels<Reader>()
    private var returning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        reader.init(applicationContext)
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xFF70DACE))
                else lightColorScheme(primary = Color(0xFF00685F), background = Color(0xFFF2F6F6),
                    surface = Color.White, onSurface = Color(0xFF142F3F))) {
                Tickets(reader) { moveTaskToBack(true) }
            }
        }
    }

    override fun onStop() {
        if (!isChangingConfigurations) { returning = true; reader.hide() }
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        if (returning) reader.refresh()
        returning = false
    }
}

internal val inset = Modifier.padding(horizontal = 16.dp)
internal val action = Modifier.fillMaxWidth().heightIn(min = 50.dp)
internal val colors @Composable get() = MaterialTheme.colorScheme
internal val type @Composable get() = MaterialTheme.typography
internal val compact @Composable get() = with(LocalDensity.current) {
    val size = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
    size.width.toDp() < 360.dp || fontScale > 1.15f || size.height.toDp() < 500.dp
}

@Composable
internal fun Notice(text: String) {
    if (text.isNotBlank()) Text(text, Modifier.fillMaxWidth().background(colors.secondaryContainer, RoundedCornerShape(12.dp))
        .semantics { liveRegion = LiveRegionMode.Polite }.padding(12.dp), color = colors.onSecondaryContainer)
}

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun Sheet(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler { dismiss() }
    Column(inset.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = dismiss) { Text("‹  Назад") }
        Text(title, Modifier.semantics { heading() }, style = type.headlineSmall, fontWeight = FontWeight.Bold)
        content()
    }
}

@Composable
internal fun Input(label: String, value: String, many: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = !many, shape = RoundedCornerShape(12.dp))
}

@Composable
internal fun Toggle(label: String, value: Boolean, update: (Boolean) -> Unit) {
    Row(action.toggleable(value, role = Role.Checkbox, onValueChange = update),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(value, null)
        Text(label, Modifier.padding(start = 12.dp))
    }
}

@Composable
private fun Tickets(reader: Reader, leave: () -> Unit) {
    val page by reader.page.collectAsStateWithLifecycle()
    BackHandler { if (page.detailId != null) reader.back() else leave() }
    Surface(color = colors.background, modifier = Modifier.fillMaxSize()) {
        Box(Modifier.safeDrawingPadding().imePadding()) {
            if (!page.signedIn) Login(page, reader)
            else key(page.generation) { Workspace(page, reader) }
        }
    }
}

@Composable
private fun Workspace(page: Page, reader: Reader) {
    var panel by remember { mutableStateOf("") }
    var command by remember(page.loading) { mutableStateOf(if (page.loading || page.error.isNotEmpty()) null else reader.draft?.a) }
    val back = { panel = "" }
    val t = page.rows.singleOrNull()?.takeIf { page.detailId != null }
    val uncertain = page.outcome == Outcome.UNKNOWN
    val acts = t?.takeUnless { uncertain }?.let { page.actor.actions(it) }.orEmpty()
    var hasSearchFocus by remember { mutableStateOf(false) }
    val searching = hasSearchFocus && WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val input = remember(command) { ClientInput() }
    val labels = listOf("Заявка", "Комментарии", "Статусы")
    var tab by remember { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    val narrow = compact
    when {
        page.checking -> Notice("Перепроверяем доступ…")
        command != null -> CommandForm(requireNotNull(command), t, reader, page, input) { reader.draft = null; command = null }
        panel == "user" -> Sheet("Сотрудник №${page.actor.id}", back) {
            Text(reader.book.selected.name)
            if (reader.book.selected.local) Notice("Учебные данные. Изменения хранятся до остановки процесса.")
            var id by remember { mutableStateOf("") }
            Input("Номер заявки", id) { id = it.filter(Char::isDigit) }
            OutlinedButton({ reader.open(id.toLong(), true) }, action, enabled = (id.toLongOrNull() ?: 0) > 0) {
                Text("Открыть по номеру")
            }
            var enabled by remember { mutableStateOf(reader.diagnostic) }
            var copied by remember { mutableStateOf(false) }
            Toggle("Диагностика последнего действия", enabled) {
                reader.diagnostics(it)
                enabled = it
                copied = false
            }
            if (enabled) {
                Text("Только в памяти до выхода. Ничего не отправляется автоматически.")
                val summary = reader.summary()
                if (summary.isNotBlank()) {
                    Text(summary)
                    val clipboard = androidx.compose.ui.platform.LocalContext.current
                        .getSystemService(android.content.ClipboardManager::class.java)
                    OutlinedButton({
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Диагностика", reader.summary()))
                        copied = true
                    }, action) { Text(if (copied) "Сводка скопирована" else "Копировать сводку") }
                }
            }
            Button({ reader.logout() }, action) { Text("Выйти") }
        }
        panel == "lists" -> Sheet("Списки", back) {
            Board.entries.forEach { b -> OutlinedButton({ reader.switch(b); back() }, action) { Text(b.title) } }
        }
        panel == "tabs" -> Sheet("Карточка", back) {
            labels.forEachIndexed { index, label ->
                OutlinedButton({ tab = index; back() }, action) { Text(label) }
            }
        }
        else -> Column(Modifier.fillMaxSize()) {
            if (!searching) Surface {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (page.detailId != null) IconButton(reader::back, enabled = !page.writing) {
                        Icon(painterResource(R.drawable.ic_back), "К списку")
                    }
                    Text(page.detailId?.let { "№$it" } ?: if (narrow) page.board.short else page.board.title,
                        Modifier.weight(1f).padding(start = 6.dp).semantics { heading() },
                        style = if (narrow) type.titleSmall else type.titleLarge, fontWeight = FontWeight.Bold)
                    if (page.detailId == null && !page.loading && page.error.isEmpty()) Text((if (page.partial) "≥" else "") + page.rows.size,
                        Modifier.background(colors.secondaryContainer, RoundedCornerShape(20.dp)).padding(6.dp),
                        style = type.labelLarge, color = colors.onSecondaryContainer)
                    IconButton(reader::refresh, enabled = !page.writing) {
                        Icon(painterResource(R.drawable.ic_refresh), "Обновить")
                    }
                    if (page.detailId == null || reader.diagnostic) IconButton({ panel = "user" }, enabled = !page.writing) {
                        Text("Я", Modifier.semantics { contentDescription = "Профиль" }.background(colors.primaryContainer, RoundedCornerShape(24.dp)).padding(8.dp),
                            color = colors.onPrimaryContainer, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                    if (Action.REPLACE in acts) Box {
                        IconButton({ menu = true }) { Icon(painterResource(R.drawable.ic_more), "Ещё") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text(Action.REPLACE.label) }, {
                                menu = false
                                command = Action.REPLACE
                            })
                        }
                    }
                }
            }
            if (page.detailId == null && !page.writing) {
                if (narrow && !searching) TextButton({ panel = "lists" }, inset) { Text("Списки") }
                if (!page.loading && page.error.isEmpty()) {
                    Box(inset) {
                        ClientSearch(reader, page, page.filter, input, focusChanged = { hasSearchFocus = it }, pick = reader::filter)
                    }
                }
            }
            if (uncertain && !page.loading && !page.partial && page.error.isBlank()) {
                TextButton(reader::reconciled, action) { Text("Я сверил данные") }
            }
            if (t != null) {
                if (narrow) TextButton({ panel = "tabs" }, Modifier.fillMaxWidth()) { Text(labels[tab] + " ▾") }
                else Row(Modifier.fillMaxWidth()) {
                    labels.forEachIndexed { i, label ->
                        TextButton({ tab = i }, Modifier.weight(if (i == 1) 1.5f else 1f).semantics { selected = i == tab },
                            contentPadding = PaddingValues(0.dp)) {
                            Text(label, fontWeight = if (i == tab) FontWeight.Bold else FontWeight.Normal,
                                color = if (i == tab) colors.primary else colors.onSurfaceVariant)
                        }
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    page.loading -> Column(inset.align(Alignment.Center).verticalScroll(rememberScrollState())) {
                        Notice(page.message)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(if (page.writing) "Сохраняем…" else "Обновляем…")
                    }
                    page.error.isNotEmpty() -> Column(inset.verticalScroll(rememberScrollState())) {
                        Notice(page.message); Notice(page.error)
                        Button(reader::refresh, action) { Text(page.outcome?.retry ?: "Повторить") }
                    }
                    t != null -> key(tab) { Detail(page, t, tab, acts) { command = it } }
                    else -> Queue(page, reader)
                }
            }
            if (tab == 0 && Action.START in acts) {
                Button({ command = Action.START }, inset.then(action)) { Text(Action.START.label) }
            }
            if (!searching && page.detailId == null && !page.writing) Surface {
                Column {
                    if (page.actor.canCreate && !uncertain) Button({ command = Action.NEW }, inset.padding(top = 8.dp).then(action),
                        shape = RoundedCornerShape(14.dp)) { Text("＋ Принять заявку") }
                    val icons = listOf(R.drawable.ic_list, R.drawable.ic_work, R.drawable.ic_check,
                        R.drawable.ic_inbox, R.drawable.ic_history)
                    if (!narrow) Row {
                        Board.entries.forEach { b ->
                            val on = page.board == b
                            Column(Modifier.weight(1f).clickable { reader.switch(b) }.semantics(mergeDescendants = true) {
                                selected = on
                            }.padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(painterResource(icons[b.ordinal]), null,
                                    Modifier.background(if (on) colors.primaryContainer else Color.Transparent,
                                        RoundedCornerShape(22.dp)).padding(horizontal = 14.dp, vertical = 4.dp),
                                    tint = if (on) colors.onPrimaryContainer else colors.onSurfaceVariant)
                                Text(b.short, fontSize = 11.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun Instant.local(pattern: String = "dd.MM.yyyy HH:mm") =
    DateTimeFormatter.ofPattern(pattern).withZone(ZoneId.systemDefault()).format(this)

@Composable
private fun Header(ticket: Ticket) {
    Column {
        val tint = when (ticket.urgency) {
            Urgency.URGENT -> colors.error
            Urgency.NORMAL -> colors.primary
            Urgency.MAINTENANCE -> if (isSystemInDarkTheme()) Color(0xFFA0CCFF) else Color(0xFF245B96)
        }
        Text("№${ticket.id}  ·  ${ticket.urgency.label}",
            Modifier.background(tint.copy(alpha = 0.08f), RoundedCornerShape(8.dp)).padding(5.dp),
            color = tint, style = type.labelLarge)
        Text(ticket.planned?.atOffset(ZoneOffset.UTC)?.format(DateTimeFormatter.ofPattern("dd.MM.yyyy")) ?: "Без срока",
            Modifier.padding(top = 4.dp), style = type.bodySmall)
    }
    Text(ticket.title, style = type.titleMedium, fontWeight = FontWeight.Bold)
}

@Composable
private fun Queue(page: Page, reader: Reader) {
    if (page.rows.isEmpty()) {
        Column(inset.verticalScroll(rememberScrollState()).padding(vertical = 16.dp)) {
            Notice(page.message)
            if (page.partial) Notice(page.readIssue.ifEmpty { "Продолжаем поиск в истории…" })
            else Text(if (page.filter != null) "У этого клиента здесь нет заявок" else "Список пуст")
        }
        return
    }
    val scroll = remember { androidx.compose.foundation.lazy.LazyListState(reader.restoredIndex, reader.restoredOffset) }
    LaunchedEffect(scroll, page.rows) {
        val target = page.rows.indexOfFirst { it.id == reader.focus }
        if (target >= 0) {
            snapshotFlow { scroll.layoutInfo.visibleItemsInfo }.first { it.isNotEmpty() }
            if (scroll.layoutInfo.visibleItemsInfo.none { it.index == target }) scroll.scrollToItem(target)
        }
        snapshotFlow { scroll.layoutInfo.visibleItemsInfo.map { it.index } }.collect { indices ->
            reader.visible(page.generation, indices.mapNotNull { page.rows.getOrNull(it)?.client })
        }
    }
    LaunchedEffect(scroll, page.rows) {
        if (page.partial) return@LaunchedEffect
        snapshotFlow { scroll.firstVisibleItemIndex to scroll.firstVisibleItemScrollOffset }
            .collect { (index, pixels) -> reader.position(page.rows[index].id, index, pixels) }
    }
    Column(inset) {
        if (page.partial) Notice(page.readIssue.ifEmpty { "Загружена часть истории. Продолжаем поиск…" })
        if (page.message.isNotEmpty()) Box(Modifier.weight(0.32f, false).verticalScroll(rememberScrollState())) {
            Notice(page.message)
        }
        LazyColumn(Modifier.weight(1f), state = scroll, contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(page.rows, key = { it.id }) { ticket ->
                val focus = remember { FocusRequester() }
                // A clickable alone may decline focus in Android's touch input mode.
                Box(Modifier.fillMaxWidth().focusRequester(focus)
                    .focusProperties { canFocus = true }
                    .onFocusChanged { if (it.isFocused && reader.focus == ticket.id) reader.focused() }
                    .testTag("ticket-${ticket.id}")
                    .clickable {
                        reader.position(page.rows[scroll.firstVisibleItemIndex].id,
                            scroll.firstVisibleItemIndex, scroll.firstVisibleItemScrollOffset)
                        reader.open(ticket.id)
                    }) {
                    Panel {
                        Header(ticket)
                        Text(page.companies[ticket.client]?.name ?: when {
                            !page.clientAccess -> "Нет доступа к организации"
                            ticket.client in page.missing -> "Организация недоступна"
                            else -> "Клиент №${ticket.client}…"
                        }, color = colors.onSurfaceVariant, style = type.bodyMedium)
                        if (page.board != Board.MINE) Text(ticket.state, color = colors.primary)
                    }
                }
                if (reader.focus == ticket.id) LaunchedEffect(ticket.id) {
                    snapshotFlow { scroll.layoutInfo.visibleItemsInfo.any { it.key == ticket.id } }.first { it }
                    withFrameNanos { }
                    if (reader.focus == ticket.id) focus.requestFocus()
                }
            }
        }
    }
}

@Composable
private fun Field(name: String, value: String) {
    Text(name, style = type.labelLarge, color = colors.primary)
    Text(value.ifBlank { "—" })
}

internal fun Page.person(id: Long) = staff.find { it.id == id }?.name?.takeIf { it.isNotBlank() }
    ?: if (id == 0L) "Не назначен" else "Сотрудник №$id"
internal fun Page.department(id: Long) = teams.find { it.id == id }?.name
    ?: if (id == 0L) "Не выбран" else "Отдел №$id"

@Composable
private fun Detail(p: Page, t: Ticket, tab: Int, acts: Set<Action>, onAction: (Action) -> Unit) {
    Column(inset.verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Notice(p.message)
        Notice(p.readIssue)
        if (tab == 0) {
            Panel {
                Header(t)
                Text(t.state, color = colors.primary, fontWeight = FontWeight.Bold)
            }
            val client = p.companies[t.client]
            Panel {
                Field("Клиент", client?.name ?: when {
                    !p.clientAccess -> "Нет доступа к организации"
                    p.resolving -> "Загружаем…"
                    else -> "Справочник недоступен"
                })
                Field("Адрес организации", client?.address.orEmpty())
                Field("Комментарий к назначению", t.instructions.ifBlank { "Комментарий не добавлен" })
                Field("Контакт", when {
                    t.contact == 0L -> "Не указан"
                    !p.contactAccess -> "Нет доступа к контакту"
                    else -> p.contact?.name ?: if (p.resolving) "Загружаем…" else "Контакт недоступен"
                })
                p.contact?.let { Field("Телефон", it.phone) }
            }
            Panel {
                Text(t.description)
                if (t.recommended) Text("Рекомендована удалённая работа")
                if (t.code == "ready_for_review" || t.closed) Field("Результат", t.result)
                Field("Учтено", "${t.seconds / 3600} ч ${t.seconds / 60 % 60} мин ${t.seconds % 60} с")
                Field("Отдел", p.department(t.department))
                Field("Исполнитель", p.person(if (t.closed) t.lastOwner else t.owner))
                Field("Создана", t.created.local())
                t.finished?.let { Field("Завершена", it.local()) }
            }
            for (act in acts - setOf(Action.NOTE, Action.REPLACE, Action.START)) {
                Button({ onAction(act) }, action) { Text(act.label) }
            }
        } else {
            if (tab == 1 && Action.NOTE in acts)
                Button({ onAction(Action.NOTE) }, action) { Text(Action.NOTE.label) }
            val entries = if (tab == 1) t.comments else t.events
            if (entries.isEmpty()) Text("Комментариев пока нет")
            for (e in entries.asReversed()) Panel {
                if (tab == 2) Text(statusName(e.code), style = type.titleMedium, color = colors.primary)
                Text(p.person(e.actor) + " · " + e.at.local(), style = type.bodyMedium)
                if (e.executor > 0) Text("Исполнитель — " + p.person(e.executor))
                if (e.code == "at_work") Text(if (e.remote) "Удалённо" else "Выезд")
                if (e.text.isNotBlank()) Text(e.text)
            }
        }
    }
}
