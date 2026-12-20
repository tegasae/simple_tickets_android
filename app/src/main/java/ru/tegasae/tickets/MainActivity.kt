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
            BlueTheme {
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
        if (returning) reader.resume()
        returning = false
    }
}

internal val inset = Modifier.padding(horizontal = 12.dp)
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
    Surface(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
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
internal fun CopyFailure(reader: Reader) {
    if (reader.diagnostic && reader.lastError.isNotBlank()) CopySummary(reader.lastError)
}

@Composable
private fun CopySummary(summary: String) {
    val clipboard = androidx.compose.ui.platform.LocalContext.current
        .getSystemService(android.content.ClipboardManager::class.java)
    var copied by remember(summary) { mutableStateOf(false) }
    OutlinedButton({
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Диагностика", summary))
        copied = true
    }, action) { Text(if (copied) "Сводка скопирована" else "Копировать сводку") }
}

@OptIn(ExperimentalMaterial3Api::class)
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
        panel == "user" -> Sheet("Профиль", back) {
            Text("Простые заявки · " + BuildConfig.VERSION_NAME)
            Text(reader.book.selected.name)
            if (reader.book.selected.local) Notice("Учебные данные. Изменения хранятся до остановки процесса.")
            var id by remember { mutableStateOf("") }
            Input("Номер заявки", id) { id = it.filter(Char::isDigit) }
            OutlinedButton({ reader.open(id.toLong(), true) }, action, enabled = (id.toLongOrNull() ?: 0) > 0) {
                Text("Открыть по номеру")
            }
            var enabled by remember { mutableStateOf(reader.diagnostic) }
            Toggle("Диагностика последнего действия", enabled) {
                reader.diagnostics(it)
                enabled = it
            }
            if (enabled) {
                Text("Только в памяти до выхода. Ничего не отправляется автоматически.")
                if (reader.lastError.isNotEmpty()) {
                    Text("Последняя ошибка", style = type.titleMedium)
                    Text(reader.lastError, style = type.bodySmall)
                    CopyFailure(reader)
                }
                val summary = reader.summary()
                if (summary.isNotEmpty() && summary != reader.lastError) {
                    Text("Текущее действие", style = type.titleMedium)
                    Text(summary, style = type.bodySmall)
                    CopySummary(summary)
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
            if (!searching) CompositionLocalProvider(LocalContentColor provides Color.White) {
                Column(Modifier.fillMaxWidth().background(headerBrush).padding(horizontal = 6.dp)) {
                    val title = page.detailId?.let { "Заявка №$it" } ?: if (narrow) page.board.short else page.board.title
                    if (narrow) Text(title, Modifier.padding(start = 10.dp, top = 6.dp).semantics { heading() },
                        style = type.titleMedium, fontWeight = FontWeight.Bold)
                    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (page.detailId != null) IconButton(reader::back, enabled = !page.writing) {
                            Icon(painterResource(R.drawable.ic_back), "К списку")
                        } else if (narrow) TextButton({ panel = "lists" }) { Text("Списки", color = Color.White) }
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            if (!narrow) Text(title, Modifier.padding(start = 9.dp).weight(1f, false).semantics { heading() },
                            style = type.titleLarge, fontWeight = FontWeight.Bold)
                        if (page.detailId == null && !page.loading && page.error.isEmpty()) {
                            Text((if (page.partial) "≥" else "") + page.rows.size,
                                Modifier.padding(start = 6.dp).background(Color.White.copy(alpha = 0.18f),
                                    RoundedCornerShape(20.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
                                style = type.labelLarge)
                        }
                        }
                        if (page.detailId == null && page.actor.canCreate && !uncertain) {
                            TooltipBox(positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                                tooltip = { PlainTooltip { Text(Action.NEW.label) } }, state = rememberTooltipState()) {
                                IconButton({ command = Action.NEW }, Modifier.size(48.dp).testTag("register")) {
                                    Icon(painterResource(R.drawable.ic_register), Action.NEW.label, Modifier.size(24.dp))
                                }
                            }
                        }
                        IconButton(reader::refresh, enabled = !page.writing) {
                            Icon(painterResource(R.drawable.ic_refresh), "Обновить")
                        }
                        if (page.detailId == null || reader.diagnostic) IconButton({ panel = "user" }, enabled = !page.writing) {
                            Icon(painterResource(R.drawable.ic_person), "Профиль",
                                Modifier.background(Color(0xFFE6F0FF), RoundedCornerShape(20.dp)).padding(6.dp).size(20.dp),
                                tint = Color(0xFF1049A8))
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
            }
            if (page.detailId == null && !page.loading && page.error.isEmpty()) {
                ClientSearch(reader, page, page.filter, input, focusChanged = { hasSearchFocus = it }, pick = reader::filter)
            }
            if (uncertain && !page.loading && !page.partial && page.error.isBlank()) {
                TextButton(reader::reconciled, action) { Text("Я сверил данные") }
            }
            if (t != null) {
                if (narrow) TextButton({ panel = "tabs" }, Modifier.fillMaxWidth()) { Text(labels[tab] + " ▾") }
                else Row(Modifier.fillMaxWidth().background(headerBrush)) {
                    labels.forEachIndexed { i, label ->
                        TextButton({ tab = i }, Modifier.weight(if (i == 1) 1.5f else 1f).semantics { selected = i == tab },
                            contentPadding = PaddingValues(0.dp)) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(label, fontWeight = if (i == tab) FontWeight.Bold else FontWeight.Normal,
                                    color = Color.White)
                                Spacer(Modifier.padding(top = 5.dp).fillMaxWidth(0.8f).height(3.dp)
                                    .background(if (i == tab) Color.White else Color.Transparent))
                            }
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
                        CopyFailure(reader)
                    }
                    t != null -> key(tab) { Detail(page, t, tab, acts, reader) { command = it } }
                    input.text.isNotBlank() -> Unit
                    else -> Queue(page, reader)
                }
            }
            if (tab == 0 && Action.START in acts) {
                Surface { Button({ command = Action.START }, inset.padding(vertical = 8.dp).then(action),
                    shape = RoundedCornerShape(14.dp)) { Text(Action.START.label) } }
            }
            if (!searching && !narrow && input.text.isBlank() && page.detailId == null && !page.writing) Surface {
                Column {
                    val icons = listOf(R.drawable.ic_list, R.drawable.ic_work, R.drawable.ic_check,
                        R.drawable.ic_inbox, R.drawable.ic_history)
                    Row {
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
private fun Header(ticket: Ticket, list: Boolean = false) {
    val urgent = ticket.urgency == Urgency.URGENT
    val tint = if (urgent) colors.error else colors.onPrimaryContainer
    val date = ticket.planned?.atOffset(ZoneOffset.UTC)?.format(DateTimeFormatter.ofPattern("dd.MM.yyyy")) ?: "Без срока"
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (list) Text("№${ticket.id}", Modifier.padding(end = 12.dp), color = colors.primary, fontWeight = FontWeight.Bold)
        Box(Modifier.weight(1f)) {
            Text(ticket.urgency.label,
            Modifier.background(if (urgent) colors.errorContainer else colors.primaryContainer,
                RoundedCornerShape(7.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
            color = tint, style = type.labelMedium, fontWeight = FontWeight.SemiBold)
        }
        if (!compact) {
            if (ticket.planned != null) Icon(painterResource(R.drawable.ic_calendar), null, Modifier.size(15.dp),
                tint = colors.onSurfaceVariant)
            Text(date, Modifier.padding(start = 6.dp), color = colors.onSurfaceVariant, style = type.bodySmall)
        }
    }
    if (compact) Text(date, style = type.bodySmall, color = colors.onSurfaceVariant)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(ticket.title, Modifier.weight(1f), style = if (list) type.titleMedium else type.titleLarge, fontWeight = FontWeight.Bold)
        if (list) Icon(painterResource(R.drawable.ic_next), null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
    }
}

@Composable
private fun Queue(page: Page, reader: Reader) {
    if (page.rows.isEmpty()) {
        Column(inset.verticalScroll(rememberScrollState()).padding(vertical = 16.dp)) {
            Notice(page.message)
            if (page.readIssue.isNotEmpty() || page.outcome != null) CopyFailure(reader)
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
        if (page.readIssue.isNotEmpty() || page.missing.isNotEmpty() || page.outcome != null) CopyFailure(reader)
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
                        Header(ticket, list = true)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(painterResource(R.drawable.ic_building), null,
                                Modifier.padding(end = 6.dp).size(16.dp), tint = colors.onSurfaceVariant)
                            Text(page.companies[ticket.client]?.name ?: when {
                            !page.clientAccess -> "Нет доступа к организации"
                            ticket.client in page.missing -> "Организация недоступна"
                                else -> "Загружаем…"
                            }, color = colors.onSurfaceVariant, style = type.bodyMedium)
                        }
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

internal fun Page.person(id: Long) = when {
    id == 0L -> "Не назначен"
    ADMIN !in actor -> "Нет доступа"
    else -> staff.find { it.id == id }?.name?.takeIf { it.isNotBlank() }
        ?: if (resolving) "Загружаем…" else "Имя недоступно"
}
internal fun Page.department(id: Long) = when {
    id == 0L -> "Не выбран"
    DEPT !in actor -> "Нет доступа"
    else -> teams.find { it.id == id }?.name ?: if (resolving) "Загружаем…" else "Название недоступно"
}

@Composable
private fun Info(icon: Int, label: String, content: String, emphasis: Boolean = false) {
    val band = if (emphasis) Modifier.background(colors.primaryContainer, RoundedCornerShape(10.dp)).padding(9.dp)
        else Modifier.padding(vertical = 2.dp)
    Row(Modifier.fillMaxWidth().then(band)) {
        Icon(painterResource(icon), null, Modifier.padding(end = 9.dp).size(18.dp), tint = colors.primary)
        Column {
            Text(label, style = type.labelMedium, color = if (emphasis) colors.primary else colors.onSurfaceVariant,
                fontWeight = if (emphasis) FontWeight.Bold else FontWeight.Normal)
            Text(content.ifBlank { "—" }, style = type.bodyMedium)
        }
    }
}

@Composable
private fun Detail(p: Page, t: Ticket, tab: Int, acts: Set<Action>, reader: Reader, onAction: (Action) -> Unit) {
    Column(inset.verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Notice(p.message)
        Notice(p.readIssue)
        if (p.readIssue.isNotEmpty() || p.outcome in setOf(Outcome.UNKNOWN, Outcome.PARTIAL, Outcome.REJECTED)) CopyFailure(reader)
        if (tab == 0) {
            Panel {
                Header(t)
                Text(t.state, color = colors.primary, fontWeight = FontWeight.Bold)
            }
            val client = p.companies[t.client]
            Panel {
                Info(R.drawable.ic_building, "Клиент", client?.name ?: when {
                    !p.clientAccess -> "Нет доступа к организации"
                    p.resolving -> "Загружаем…"
                    else -> "Справочник недоступен"
                })
                Info(R.drawable.ic_pin, "Адрес организации", client?.address.orEmpty())
                Info(R.drawable.ic_comment, "Комментарий к назначению", t.instructions.ifBlank { "Комментарий не добавлен" }, true)
                Info(R.drawable.ic_person, "Контакт", when {
                    t.contact == 0L -> "Не указан"
                    !p.contactAccess -> "Нет доступа к контакту"
                    else -> p.contact?.name ?: if (p.resolving) "Загружаем…" else "Контакт недоступен"
                })
                p.contact?.let { Field("Телефон", it.phone) }
            }
            Panel {
                Field("Отдел", p.department(t.department))
                HorizontalDivider()
                Field("Исполнитель", p.person(if (t.closed) t.lastOwner else t.owner))
            }
            Panel {
                Text(t.description)
                if (t.recommended) Text("Рекомендована удалённая работа")
                if (t.code == "ready_for_review" || t.closed) Field("Результат", t.result)
                Field("Учтено", "${t.seconds / 3600} ч ${t.seconds / 60 % 60} мин ${t.seconds % 60} с")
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
                Text((if (e.actor == 0L) "Клиент" else p.person(e.actor)) + " · " + e.at.local(), style = type.bodyMedium)
                if (e.executor > 0) Text("Исполнитель — " + p.person(e.executor))
                if (e.code == "at_work") Text(if (e.remote) "Удалённо" else "Выезд")
                if (e.text.isNotBlank()) Text(e.text)
            }
        }
    }
}
