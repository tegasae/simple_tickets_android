package ru.tegasae.tickets

import java.io.InterruptedIOException

// Only a fixed vocabulary enters the buffer. Never store Request, Throwable or response text.
internal class ActionTrace(val number: Long) {
    companion object {
        val current = ThreadLocal<ActionTrace?>()
        private val endpoints = setOf("/admin/admins/permissions", "/admin/tickets/open",
            "/admin/tickets/", "/auth/admin/refresh", "/auth/admin/login") +
            Catalog.entries.map { "/admin/${it.path}/" } +
            (Catalog.entries.map { it.path } + "tickets").map { "/admin/$it/{id}" } +
            Action.entries.filter { it.path.isNotEmpty() }.map { "/admin/tickets/{id}/${it.path}" } +
            setOf("/admin/tickets/by-client/{id}/page", "/admin/tickets/by-department/{id}",
                "/admin/tickets/by-executor/{id}", "/admin/users/client/{id}")

        private fun route(path: String): String {
            val template = path.substringBefore('?').split('/').joinToString("/") {
                if (it.toLongOrNull() != null) "{id}" else it
            }
            return template.takeIf { it in endpoints } ?: "/…"
        }
    }
    enum class Stage(val label: String) {
        LOAD("Чтение"), CHECK("Проверка"), WRITE("Запись"), SYNC("Обновление"), SEARCH("Поиск")
    }
    @Volatile var stage = Stage.LOAD
    private var attempts = 0
    private var confirmed = 0
    private var calls = 0
    private val events = ArrayDeque<String>()
    private val started = System.nanoTime()
    private var duration = 0L

    @Synchronized fun confirmed() { confirmed++ }

    @Synchronized fun add(method: String, path: String, nanos: Long, status: Int?, problem: Exception?) {
        val verb = when (method) { "POST", "PATCH", "GET" -> method; else -> "?" }
        val endpoint = route(path)
        val code = when (problem) {
            is InterruptedIOException -> "тайм-аут"
            is InvalidData -> "формат"
            is javax.net.ssl.SSLException -> "TLS"
            is HttpFailure, null -> status?.toString() ?: "—"
            is Obsolete -> "отмена"
            else -> "сеть"
        }
        calls++
        if (verb in listOf("POST", "PATCH") && endpoint.startsWith("/admin/tickets/")) attempts++
        if (events.size == 32) events.removeFirst()
        events.addLast("${stage.label} · $verb $endpoint · ${nanos / 1_000_000} мс · $code")
        duration = (System.nanoTime() - started) / 1_000_000
    }
    @Synchronized fun summary() = "Действие №$number · $duration мс · запросов $calls\n" +
        "Попыток записи $attempts · подтверждено $confirmed\n" + events.joinToString("\n")
}
