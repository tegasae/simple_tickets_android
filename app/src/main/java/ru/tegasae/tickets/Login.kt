package ru.tegasae.tickets

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.*
import kotlinx.coroutines.launch
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val WARNING = "HTTP не шифрует соединение. Наблюдатели сети могут прочитать пароль, токены и заявки."

@Composable
internal fun Login(page: Page, reader: Reader) {
    val book = reader.book
    var p by remember(page.generation) { mutableStateOf(book.selected) }
    var attempted by remember(p) { mutableStateOf(p.login) }
    var servers by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<Profile?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val item = edit
    if (page.loading) {
        Sheet("Выполняется вход…", { reader.logout() }) {
            LinearProgressIndicator()
            Button({ reader.logout() }, action) { Text("Отменить вход") }
        }
    } else if (item != null) {
        Editor(item, reader, { edit = null }) {
            reader.diagnostics(false)
            p = it; edit = null; servers = false
        }
    } else if (servers) {
        Sheet("Серверы", { servers = false }) {
            Button({ edit = Profile(name = "", address = "https://") }, action) { Text("Добавить сервер") }
            if (book.canRestore) OutlinedButton({
                reader.diagnostics(false)
                p = book.restorePreset()
                servers = false
            }, action) { Text("Добавить «${TestServer.name}»") }
            book.all.forEach { server ->
                Panel {
                    Text(server.name, style = type.titleMedium)
                    if (TestServer.matches(server) && server.name != TestServer.name) Text(TestServer.name, color = colors.primary)
                    Text(server.address)
                    if (server.http) Notice(WARNING)
                    TextButton({ reader.diagnostics(false); p = book.choose(server.id); servers = false }, action) { Text("Выбрать") }
                    if (!server.local) TextButton({ edit = server }, action) { Text("Изменить или удалить") }
                }
            }
        }
    } else key(p) {
        var login by remember { mutableStateOf(attempted) }
        var password by remember { mutableStateOf("") }
        var saved by remember { mutableStateOf(p.secret.isNotEmpty() && p.login == login && page.error.isBlank()) }
        var reveal by remember { mutableStateOf(false) }
        var keep by remember { mutableStateOf(p.login.isNotEmpty()) }
        var store by remember { mutableStateOf(saved) }
        var auto by remember { mutableStateOf(p.auto) }
        var consent by remember { mutableStateOf(p.mayAuto && p.http && page.error.isBlank()) }
        val submit = {
            attempted = login
            reveal = false
            reader.login(login.trim(), password, keep, store, auto, consent = if (consent) p.address else null)
            consent = false
            password = ""
        }
        val activity = androidx.activity.compose.LocalActivity.current
        Sheet("Простые заявки", { activity?.moveTaskToBack(true) }) {
            Text("Версия " + BuildConfig.VERSION_NAME, style = type.bodySmall)
            Notice(page.message)
            Notice(page.error)
            Panel {
                Text(p.name, style = type.titleMedium)
                Text(if (p.local) "Учебные данные · логин 7, любой вымышленный пароль" else p.address)
                if (p.http) Notice(WARNING)
                OutlinedButton({ servers = true }, action) { Text("Настроить серверы") }
            }
            OutlinedTextField(login, {
                if (login != it) { saved = false; password = "" }
                login = it
            }, Modifier.fillMaxWidth().testTag("login"), singleLine = true, label = { Text("Логин") })
            OutlinedTextField(password, { password = it; saved = false },
                Modifier.fillMaxWidth().testTag("password"), label = { Text(if (saved) "Пароль сохранён" else "Пароль") },
                singleLine = true, keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation())
            Toggle("Показать пароль", reveal) { reveal = it }
            Button({ if (p.http) consent = true else submit() }, action,
                enabled = login.isNotBlank() && (saved || password.isNotEmpty())) { Text("Войти") }
            Toggle("Запомнить логин", keep) {
                keep = it
                if (!it) { store = false; auto = false }
            }
            Toggle("Запомнить пароль", store) {
                store = it
                if (it) keep = true else auto = false
            }
            Toggle("Входить автоматически", auto) {
                auto = it
                if (it) { keep = true; store = true }
            }
            if (p.login.isNotEmpty()) TextButton({ confirm = true }, action) { Text("Забыть данные для входа") }
            var diagnostic by remember { mutableStateOf(reader.diagnostic) }
            Toggle("Диагностика последнего действия", diagnostic) {
                reader.diagnostics(it)
                diagnostic = it
            }
            CheckButton(p, reader)
        }
        if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Забыть данные для входа?") },
            confirmButton = { TextButton({ p = book.forget(); confirm = false }) { Text("Забыть") } },
            dismissButton = { TextButton({ confirm = false }) { Text("Отмена") } })
        if (consent) AlertDialog(onDismissRequest = { consent = false }, title = { Text("Незащищённый вход") },
            text = { Text(WARNING + "\n" + p.address) },
            confirmButton = { TextButton({ submit() }) { Text("Понимаю риск, войти") } },
            dismissButton = { TextButton({ consent = false }) { Text("Отмена") } })
    }
}

@Composable
private fun CheckButton(p: Profile, reader: Reader, checked: () -> Unit = {}) {
    val scope = rememberCoroutineScope()
    var progress by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    OutlinedButton({
        progress = true
        scope.launch {
            result = try { reader.check(p).also { checked() } } catch (e: Exception) { errorText(e) }
            progress = false
        }
    }, action, enabled = !progress) { Text(if (progress) "Проверяем…" else "Проверить соединение") }
    Notice(result)
}

@Composable
private fun Editor(original: Profile, reader: Reader, back: () -> Unit, saved: (Profile) -> Unit) {
    val book = reader.book
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(original.name) }
    var address by remember { mutableStateOf(original.address) }
    var trust by remember { mutableStateOf(original.trust) }
    var error by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf(false) }
    var checked by remember(address, trust) { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                val cert = withContext(Dispatchers.IO) {
                    val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            require(output.size() + n <= 65536)
                            output.write(buf, 0, n)
                        }
                        output.toByteArray()
                    }
                    certificate(bytes)
                }
                trust = Base64.getEncoder().encodeToString(cert.encoded)
                error = ""
            } catch (_: Exception) { error = "Нужен действующий сертификат X.509 в формате PEM или DER" }
        }
    }
    Sheet("Настройки сервера", back) {
        Input("Имя", name) { name = it }
        Input("Адрес с портом и путём", address) { address = it }
        val url = runCatching { normalize(address) }.getOrNull()
        if (url == null) Notice("Пример — https://tickets.example.org/api")
        else Text(url)
        val http = url?.startsWith("http://") == true
        if (http) Notice(WARNING)
        if (!http) {
            if (trust.isEmpty()) Text("Доверие системным сертификатам")
            else {
                val info = remember(trust) {
                    runCatching {
                        val cert = certificate(Base64.getDecoder().decode(trust))
                        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                        cert.subjectX500Principal.name + "\n" + expires(cert) + "\nSHA-256 " +
                            hash.joinToString("") { "%02x".format(it) }
                    }.getOrDefault("Срок истёк или сертификат повреждён")
                }
                Notice(info)
                TextButton({ trust = "" }) { Text("Вернуть системное доверие") }
            }
            OutlinedButton({ picker.launch(arrayOf("*/*")) }, action) { Text("Импортировать сертификат") }
        }
        Notice(error)
        if (url != null) {
            val p = original.copy(name = name.trim(), address = url, trust = if (http) "" else trust)
            val needsCheck = p.trust != original.trust || p.trust.isNotEmpty() && p.address != original.address
            if (needsCheck && !checked) Notice("После изменения доверия проверьте соединение.")
            if (original.login.isNotEmpty() && (p.address != original.address || needsCheck))
                Notice("Сохранённые данные входа будут удалены.")
            key(url, trust) { CheckButton(p, reader) { checked = true } }
            Button({ saved(book.configure(p)) }, action, enabled = name.isNotBlank() && (!needsCheck || checked)) {
                Text("Сохранить и выбрать")
            }
        }
        if (book.all.any { it.id == original.id }) TextButton({ deleting = true }, action) { Text("Удалить сервер") }
        if (deleting) AlertDialog(onDismissRequest = { deleting = false },
            title = { Text("Удалить профиль и данные входа?") },
            confirmButton = { TextButton({ saved(book.delete(original)) }) { Text("Удалить") } },
            dismissButton = { TextButton({ deleting = false }) { Text("Отмена") } })
    }
}
