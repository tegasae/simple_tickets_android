package ru.tegasae.tickets

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

private val spaces = Regex("\\s+")
private fun String.normal() = trim().lowercase().replace('ё', 'е').replace(spaces, " ")

internal fun suggestions(items: List<Choice>, query: String): List<Choice> {
    val term = query.normal()
    if (term.isEmpty()) return emptyList()
    val groups = List(3) { mutableListOf<Choice>() }
    for (item in items) {
        val name = item.name.normal()
        val number = item.id.toString()
        val rank = when {
            number == term || name == term -> 0
            number.startsWith(term) || name.startsWith(term) -> 1
            number.contains(term) || name.contains(term) -> 2
            else -> continue
        }
        if (groups[rank].size < 8) groups[rank] += item
        if (groups[0].size == 8) break
    }
    return groups.flatten().take(8)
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
    LaunchedEffect(term, retry) {
        if (term.isBlank()) return@LaunchedEffect
        delay(180)
        try {
            val clients = reader.choices(Catalog.CLIENTS, 0, registration)
            matches = withContext(Dispatchers.Default) { suggestions(clients, term) }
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
        OutlinedTextField(
            chosen?.let { it.name + " · №" + it.id } ?: query, { input.text = it },
            Modifier.fillMaxWidth().testTag("client-search").onFocusChanged {
                editing = it.isFocused
                focusChanged(it.isFocused)
            },
            readOnly = chosen != null, singleLine = true,
            leadingIcon = if (compact || chosen != null) null else ({
                Icon(androidx.compose.ui.res.painterResource(R.drawable.ic_search), null)
            }),
            label = { Text("Поиск по клиенту", maxLines = 1) },
            trailingIcon = if (chosen == null && query.isEmpty()) null else ({
                IconButton({ select(null) }) {
                    Text("×", Modifier.semantics {
                        contentDescription = when {
                            chosen == null -> "Очистить поиск"
                            registration -> "Сменить клиента"
                            else -> "Снять фильтр"
                        }
                    }, style = type.titleLarge)
                }
            }))
        if (term.isNotEmpty()) {
            Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                when {
                    error.isNotBlank() -> {
                        Notice(error)
                        TextButton({ reader.retrySearch(); retry++ }) { Text("Повторить поиск") }
                    }
                    matches == null -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Ищем клиента…")
                    }
                    matches.isNullOrEmpty() -> Notice("Совпадений нет")
                    else -> matches.orEmpty().forEach { item ->
                        OutlinedButton({ select(item) }, action) { Text(item.name + " · №" + item.id) }
                    }
                }
            }
        }
    }
}
