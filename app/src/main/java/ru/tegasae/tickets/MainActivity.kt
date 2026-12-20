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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val reader by viewModels<Reader>()
    private var returning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xFF70DACE))
                else lightColorScheme(primary = Color(0xFF00685F), background = Color(0xFFF2F6F6),
                    surface = Color.White, onSurface = Color(0xFF122D31))) {
                Tickets(reader)
            }
        }
    }

    override fun onStop() {
        if (!isChangingConfigurations) returning = true
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        if (returning) reader.refresh()
        returning = false
    }
}

private val inset = Modifier.padding(horizontal = 18.dp)
private val action = Modifier.fillMaxWidth().heightIn(min = 52.dp)
private val colors @Composable get() = MaterialTheme.colorScheme
private val type @Composable get() = MaterialTheme.typography

@Composable
internal fun Tickets(reader: Reader) {
    val page by reader.page.collectAsStateWithLifecycle()
    BackHandler(enabled = page.detailId != null) { reader.back() }
    Scaffold(
        modifier = Modifier.imePadding(),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            if (page.signedIn) Row(
                inset.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (page.detailId == null) {
                    Text(stringResource(R.string.app_name), Modifier.weight(1f),
                        style = type.titleMedium, color = colors.primary)
                } else {
                    TextButton(onClick = reader::back, modifier = Modifier.weight(1f)) {
                        Text("‹  Мои заявки")
                    }
                }
                TextButton(onClick = { reader.logout() }) { Text("Выйти") }
            }
        }
    ) { padding ->
        if (!page.signedIn) Login(page, reader, Modifier.padding(padding))
        else Column(Modifier.padding(padding).fillMaxSize()) {
            if (page.detailId == null) {
                Text("Мои заявки", inset.semantics { heading() }, style = type.headlineMedium,
                    fontWeight = FontWeight.Bold)
            }
            if (page.message.isNotBlank()) Notice(page.message)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    page.loading -> {
                        var hint by remember { mutableStateOf("Проверяем доступ…") }
                        LaunchedEffect(page) {
                            delay(750)
                            hint = "Загружаем данные…"
                            delay(3500)
                            hint = "Это занимает больше времени…"
                        }
                        Center(hint, true)
                    }
                    page.error.isNotBlank() -> Center(page.error)
                    page.rows.isEmpty() -> Center("Сейчас вам ничего не назначено")
                    page.detailId != null -> Detail(page)
                    else -> Queue(page, reader)
                }
            }
            Box(inset.padding(vertical = 10.dp)) {
                Button(onClick = reader::refresh, modifier = action) {
                    Text(if (page.error.isEmpty()) "Обновить" else "Повторить")
                }
            }
        }
    }
}

@Composable
private fun Login(page: Page, reader: Reader, modifier: Modifier) {
    var login by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    val ready = login.isNotBlank() && password.isNotBlank() && !page.loading
    val submit = {
        if (ready) {
            reader.login(login.trim(), password)
            password = ""
            shown = false
        }
    }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
        Image(painterResource(R.drawable.ic_ticket), null, Modifier.size(56.dp))
        Text(stringResource(R.string.app_name), style = type.headlineLarge, fontWeight = FontWeight.Bold)
        Text("Вход сотрудника", style = type.titleLarge)
        Text("Учебный режим · Введите логин 7 или 8 и любой вымышленный пароль. Не вводите рабочие данные.",
            color = colors.onSurfaceVariant)
        OutlinedTextField(login, { login = it }, Modifier.fillMaxWidth().testTag("login"),
            enabled = !page.loading, label = { Text("Логин") }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
        OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth().testTag("password"),
            enabled = !page.loading, label = { Text("Пароль") }, singleLine = true,
            visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }))
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(shown, role = Role.Checkbox) { shown = it },
            verticalAlignment = Alignment.CenterVertically) {
            Checkbox(shown, onCheckedChange = null, modifier = Modifier.padding(end = 10.dp))
            Text("Показать пароль")
        }
        if (page.error.isNotBlank()) Notice(page.error)
        if (page.message.isNotBlank()) Notice(page.message)
        Button(onClick = submit, enabled = ready, modifier = action) {
            Text(if (page.loading) "Входим…" else "Войти")
        }
    }
}

@Composable
private fun Notice(text: String) {
    Text(text, inset.semantics { liveRegion = LiveRegionMode.Polite }, color = colors.primary,
        fontWeight = FontWeight.SemiBold)
}

@Composable
private fun Center(text: String, busy: Boolean = false) {
    Column(inset.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        if (busy) CircularProgressIndicator(Modifier.padding(16.dp))
        Notice(text)
    }
}

private fun Instant.local(pattern: String): String =
    atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern(pattern, Locale.forLanguageTag("ru")))

@Composable
private fun Header(ticket: Ticket) {
    val urgent = ticket.urgency == Urgency.URGENT
    Text("№${ticket.id}  ·  ${ticket.urgency.label}", color = if (urgent) colors.error else colors.primary,
        style = type.labelLarge, fontWeight = FontWeight.Bold)
    Text(ticket.title, style = type.titleLarge, fontWeight = FontWeight.SemiBold)
    Text(ticket.state, style = type.titleMedium)
    Text(ticket.planned?.local("d MMM yyyy, HH:mm 'UTC'xxx") ?: "Без срока",
        color = colors.onSurfaceVariant)
}

@Composable
private fun Queue(page: Page, reader: Reader) {
    val scroll = rememberLazyListState(reader.restoredIndex, reader.restoredOffset)
    LaunchedEffect(scroll, page) {
        val target = page.rows.indexOfFirst { it.id == reader.focus }
        if (target >= 0) {
            snapshotFlow { scroll.layoutInfo.visibleItemsInfo }.first { it.isNotEmpty() }
            if (scroll.layoutInfo.visibleItemsInfo.none { it.index == target }) {
                scroll.scrollToItem(target)
            }
        }
        snapshotFlow { scroll.firstVisibleItemIndex to scroll.firstVisibleItemScrollOffset }
            .collect { (index, pixels) -> reader.position(page.rows[index].id, index, pixels) }
    }
    Column(inset) {
        Text("Обновлено в ${page.updated.local("HH:mm:ss")}", Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = type.bodyMedium,
            color = colors.onSurfaceVariant)
        LazyColumn(state = scroll, contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(page.rows, key = { it.id }) { ticket ->
                val focus = remember { FocusRequester() }
                Card(onClick = {
                    reader.position(page.rows[scroll.firstVisibleItemIndex].id,
                        scroll.firstVisibleItemIndex, scroll.firstVisibleItemScrollOffset)
                    reader.open(ticket.id)
                }, modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("ticket-${ticket.id}"),
                    colors = CardDefaults.cardColors(containerColor = colors.surface),
                    shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Header(ticket)
                        HorizontalDivider()
                        Text(page.companies[ticket.client]?.name ?: if (page.clientAccess)
                            "Организация недоступна" else "Нет доступа к организации")
                    }
                }
                if (reader.focus == ticket.id) LaunchedEffect(ticket.id) { focus.requestFocus(); reader.focused() }
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String) {
    Text(label, style = type.labelLarge, color = colors.primary)
    Text(value, style = type.bodyLarge)
}

@Composable
private fun Detail(page: Page) {
    val row = page.rows.single()
    val company = page.companies[row.client]
    Column(inset.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Header(row)
        Surface(shape = RoundedCornerShape(18.dp), color = colors.surface) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(company?.name ?: if (page.clientAccess) "Организация недоступна"
                    else "Нет доступа к организации", style = type.titleMedium)
                Field("Адрес организации", company?.address?.ifBlank { "Адрес не указан" } ?: "Недоступен")
                HorizontalDivider()
                Field("Комментарий к назначению", row.instructions.ifBlank { "Комментарий не добавлен" })
                if (row.instructions.isBlank() && company?.address.isNullOrBlank()) {
                    Text("Место выезда не подтверждено. Уточните перед поездкой.", color = colors.error)
                }
            }
        }
        Field("Контакт", when {
            row.contact == 0L -> "Контакт не указан"
            !page.contactAccess -> "Нет доступа к контакту"
            page.contact == null -> "Контакт недоступен"
            else -> listOf(page.contact.name, page.contact.phone).filter { it.isNotBlank() }
                .joinToString("\n").ifBlank { "Контакт не указан" }
        })
        Field("Описание", row.description.ifBlank { "Описание не указано" })
        Text("Обновлено в ${page.updated.local("HH:mm:ss")}", Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = type.bodyMedium)
    }
}
