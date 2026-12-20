package ru.tegasae.tickets

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

// A disposable installation only. The same test is overlaid on both source trees.
abstract class Journey {
    private val fixture = SyntheticApi()
    private val fail = AtomicBoolean()
    private val registered = java.util.concurrent.atomic.AtomicLong()
    private val modern get() = ui.activity.packageManager.getPackageInfo(ui.activity.packageName, 0).longVersionCode >= 4
    private val posts = AtomicInteger()
    private lateinit var server: Loopback
    private lateinit var profile: Profile
    private lateinit var book: Profiles
    private lateinit var original: Profile
    private val longText = "Проверить оборудование в серверной и согласовать доступ. ".repeat(32)

    @get:Rule(order = 0) val endpoint = object : ExternalResource() {
        override fun before() {
            book = Profiles(InstrumentationRegistry.getInstrumentation().targetContext)
            original = book.selected
            server = Loopback(false) { q ->
                if (q.path.endsWith("permissions") && fail.compareAndSet(true, false)) return@Loopback Reply(503)
                if (q.path == "/admin/clients/2") return@Loopback Reply(200,
                    """{"client_id":2,"name":"Север","address":"Озёрная, 16","enabled":true}""")
                if (q.path == "/admin/clients/") return@Loopback Reply(200,
                    """[{"client_id":1,"name":"Север","address":"Садовая, 8","enabled":true},{"client_id":2,"name":"Север","address":"Озёрная, 16","enabled":true}]""")
                if (q.method == "POST" && q.path == "/admin/tickets/")
                    registered.set(kotlinx.serialization.json.Json.parseToJsonElement(q.body).let {
                        (it as kotlinx.serialization.json.JsonObject).number("client_id")
                    })
                val reply = fixture.respond(q)
                if (q.path.endsWith("comments")) { posts.incrementAndGet(); fail.set(true) }
                if (q.path == "/admin/tickets/42" && reply != null)
                    Reply(reply.code, reply.json.replace("Нет изображения у входа. Проверить питание камеры.", longText))
                else reply
            }
            profile = book.configure(Profile(name = "Стенд", address = server.address))
        }
        override fun after() {
            server.close()
            book.delete(profile)
            book.choose(original.id)
        }
    }
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private var taps = 0
    private var scrolls = 0
    private var began = 0L
    private var paused = 0L
    protected abstract fun photo(label: String)
    protected abstract fun report(route: String, taps: Int, scrolls: Int, time: Long)
    private fun start() { taps = 0; scrolls = 0; paused = 0; began = System.nanoTime() }
    private fun stop(route: String) = report(route, taps, scrolls, (System.nanoTime() - began - paused) / 1000000)
    private fun shot(label: String) {
        val before = System.nanoTime()
        photo(label)
        paused += System.nanoTime() - before
    }
    private fun exists(matcher: SemanticsMatcher) = ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
    private fun await(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        ui.waitUntil(40000) { exists(matcher) }
        return ui.onNode(matcher)
    }
    private fun text(value: String) = await(hasText(value))
    private fun SemanticsNodeInteraction.reveal(): SemanticsNodeInteraction {
        if (!isDisplayed()) { performScrollTo(); scrolls++ }
        return this
    }
    private fun SemanticsNodeInteraction.tap() { reveal().performClick(); taps++ }
    private fun SemanticsNodeInteraction.type(value: String) {
        tap()
        performTextInput(value)
    }
    private fun dismissKeyboard() {
        ui.activity.runOnUiThread {
            ui.activity.window.insetsController?.hide(android.view.WindowInsets.Type.ime())
        }
        ui.waitForIdle()
    }
    private fun signIn() {
        ui.onNodeWithTag("login").performTextInput("7")
        ui.onNodeWithTag("password").performTextInput(UUID.randomUUID().toString())
        dismissKeyboard()
        text("Войти").tap()
        text("Понимаю риск, войти").tap()
        await(hasTestTag("ticket-42"))
        ui.waitForIdle()
    }
    private fun choose(registration: Boolean) {
        ui.onNodeWithTag("client-search").type("Сев")
        val item = if (modern) text(if (registration) "Озёрная, 16" else "Садовая, 8")
            else text("Север · №${if (registration) 2 else 1}")
        if (!registration) shot("search")
        item.tap()
        dismissKeyboard()
    }

    @Test fun fieldEngineer() {
        signIn()
        val compact = ui.activity.resources.configuration.fontScale > 1.5f
        if (compact) {
            shot("compact-list")
            if (modern) choose(false)
            await(hasTestTag("ticket-42")).performClick()
            text("Садовая, 8")
            shot("compact-card")
            return
        }
        start()
        choose(false)
        await(hasTestTag("ticket-42")).tap()
        text("Садовая, 8")
        shot("card")
        text("Выезд в филиал, Лесная, 24. Вход со двора.").reveal()
        text("Садовая, 8").reveal()
        text("Взять в работу").tap()
        ui.onNodeWithTag("submit").tap()
        await(hasText("Приостановить"))
        stop("field")
    }

    @Test fun dutyEngineer() {
        signIn()
        shot("list")
        await(hasContentDescription("Профиль")).performClick()
        text("Диагностика последнего действия").performScrollTo().performClick()
        shot("profile")
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        start()
        await(hasContentDescription("Принять заявку") or hasText("＋ Принять заявку")).tap()
        choose(true)
        text("Тема").type("Проверить связь")
        dismissKeyboard()
        ui.onNodeWithTag("submit").tap()
        text("Комментарии").tap()
        text("Добавить комментарий").tap()
        text("Технический комментарий").type("Проверено")
        dismissKeyboard()
        ui.onNodeWithTag("submit").tap()
        await(hasText("Повторить") or hasText("Обновить карточку"))
        stop("duty")
        assertEquals(2L, registered.get())
        if (modern) text("Копировать сводку").performScrollTo().assertIsDisplayed()
        shot("confirmed-refresh-failed")
        assertEquals(1, posts.get())
        await(hasText("Повторить") or hasText("Обновить карточку")).tap()
        text("Комментарии")
        assertEquals(1, posts.get())
    }
}
