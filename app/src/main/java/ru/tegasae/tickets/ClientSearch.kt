package ru.tegasae.tickets

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

private val spaces = Regex("\\s+")
private fun String.normal() = trim().lowercase().replace('ё', 'е').replace(spaces, " ")

internal val Choice.caption get() = listOf(name, hint).filter { it.isNotBlank() }.joinToString(" · ")

internal fun suggestions(items: List<Choice>, query: String, limit: Int = 8): List<Choice> {
    val term = query.normal()
    if (term.isEmpty()) return emptyList()
    val groups = List(3) { mutableListOf<Choice>() }
    val counts = mutableMapOf<Pair<String, String>, Int>()
    for (item in items) {
        val name = item.name.normal()
        val rank = when {
            name == term -> 0
            name.startsWith(term) -> 1
            name.contains(term) -> 2
            else -> continue
        }
        val key = name to item.hint.normal()
        counts[key] = (counts[key] ?: 0) + 1
        if (groups[rank].size < limit) groups[rank] += item
    }
    return groups.flatten().take(limit).map {
        val count = counts[it.name.normal() to it.hint.normal()]
        if (count == 1) it else it.copy(ambiguous = true)
    }
}

@Composable
internal fun Suggestion(item: Choice, organization: Boolean, pick: (Choice) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
        .clickable(enabled = !item.ambiguous, role = Role.Button) { pick(item) }
        .padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(if (organization) R.drawable.ic_building else R.drawable.ic_person),
            null, Modifier.background(colors.primaryContainer, RoundedCornerShape(10.dp)).padding(7.dp).size(20.dp),
            tint = colors.primary)
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(item.name, style = type.bodyMedium, fontWeight = FontWeight.SemiBold)
            if (item.hint.isNotBlank()) Text(item.hint, color = colors.onSurfaceVariant, style = type.bodyMedium)
            if (item.ambiguous) Text("Записи неразличимы. Уточните данные в справочнике.",
                color = colors.error, style = type.bodyMedium)
        }
        if (!item.ambiguous) Icon(painterResource(R.drawable.ic_choose), null,
            Modifier.size(17.dp), tint = colors.onSurfaceVariant)
    }
}

internal class ClientInput { var text by mutableStateOf("") }

@Composable
internal fun ClientSearch(reader: Reader, page: Page, chosen: Choice?, input: ClientInput, registration: Boolean = false,
                          focusChanged: (Boolean) -> Unit = {}, pick: (Choice?) -> Unit) {
    if (CLIENT !in page.actor) {
        Notice("Нет права выбора клиента")
        return
    }
    val focus = LocalFocusManager.current
    val query = input.text
    var editing by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val term = query.trim()
    var matches by remember(term, retry) { mutableStateOf<List<Choice>?>(null) }
    var error by remember(term, retry) { mutableStateOf("") }
    var limit by remember(term) { mutableIntStateOf(8) }
    LaunchedEffect(term, retry, limit) {
        if (term.isBlank()) return@LaunchedEffect
        delay(180)
        try {
            val clients = reader.choices(Catalog.CLIENTS, 0, registration)
            matches = withContext(Dispatchers.Default) { suggestions(clients, term, limit + 1) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            error = if (e is Forbidden) "Нет доступа к справочнику" else "Ошибка справочника. " + errorText(e)
        }
    }
    fun select(value: Choice?) {
        input.text = ""
        if (value != null || chosen != null) {
            focus.clearFocus()
            pick(value)
        }
    }
    BackHandler(editing) { input.text = ""; focus.clearFocus() }
    Column(Modifier.fillMaxWidth()) {
        val band = if (registration) Modifier else Modifier.background(headerBrush)
            .padding(horizontal = 14.dp, vertical = 10.dp)
        Box(band.fillMaxWidth()) {
            Surface(color = colors.surface, shape = RoundedCornerShape(14.dp)) {
                if (chosen != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).heightIn(max = 108.dp).verticalScroll(rememberScrollState()).padding(start = 14.dp, top = 7.dp, bottom = 7.dp)) {
                        Text(chosen.name, fontWeight = FontWeight.SemiBold)
                        if (chosen.hint.isNotBlank()) Text(chosen.hint, style = type.bodyMedium, color = colors.onSurfaceVariant)
                    }
                    IconButton({ select(null) }) {
                        Text("×", Modifier.semantics {
                            contentDescription = if (registration) "Сменить клиента" else "Снять фильтр"
                        }, style = type.titleLarge)
                    }
                } else OutlinedTextField(query, { input.text = it },
                    Modifier.fillMaxWidth().testTag("client-search").onFocusChanged {
                        editing = it.isFocused
                        focusChanged(it.isFocused)
                    }, singleLine = true, shape = RoundedCornerShape(14.dp),
                    leadingIcon = { Icon(painterResource(R.drawable.ic_search), null, tint = colors.primary) },
                    placeholder = { Text("Поиск по клиенту") },
                    trailingIcon = if (query.isEmpty()) null else ({
                        IconButton({ select(null) }) {
                            Text("×", Modifier.semantics { contentDescription = "Очистить поиск" }, style = type.titleLarge)
                        }
                    }),
                    colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor =
                        if (registration) colors.outline else colors.surface))
            }
        }
        if (term.isNotEmpty()) {
            Surface(Modifier.fillMaxWidth().padding(if (registration) 0.dp else 12.dp), shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, colors.outlineVariant)) {
                Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                when {
                    error.isNotBlank() -> {
                        Notice(error)
                        CopyFailure(reader)
                        TextButton({ reader.retrySearch(); retry++ }) { Text("Повторить поиск") }
                    }
                    matches == null -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Ищем клиента…")
                    }
                    matches.isNullOrEmpty() -> Notice("Совпадений нет")
                    else -> {
                        matches.orEmpty().take(limit).forEachIndexed { index, item ->
                            if (index > 0) HorizontalDivider(Modifier.padding(start = 56.dp))
                            Suggestion(item, true) { select(it) }
                        }
                        if (matches.orEmpty().size > limit)
                            TextButton({ limit += 8 }, action) { Text("Показать ещё") }
                    }
                    }
                }
            }
        }
    }
}
