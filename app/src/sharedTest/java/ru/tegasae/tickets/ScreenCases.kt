package ru.tegasae.tickets

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import java.util.UUID

abstract class ScreenCases {
    @get:Rule(order = 0) val training = object : org.junit.rules.ExternalResource() {
        private lateinit var book: Profiles
        private lateinit var initial: Profile
        override fun before() {
            book = Profiles(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext)
            initial = book.selected
            check(book.choose("demo").local)
        }
        override fun after() { book.choose(initial.id) }
    }
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    protected fun waitFor(text: String) {
        ui.waitUntil(90000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    protected fun enter(name: String) {
        ui.onNodeWithTag("login").performTextInput(name)
        ui.onNodeWithTag("password").performTextInput(UUID.randomUUID().toString())
        ui.onNodeWithText("Войти").performScrollTo().performClick()
    }

    @Test fun maintenanceRoundTrip() {
        enter("service")
        waitFor("№26  ·  Обслуживание")
        ui.onNodeWithTag("ticket-26").performClick()
        waitFor("Комментарий не добавлен")
        ui.onNodeWithText("№26  ·  Обслуживание").assertExists()
        ui.onNodeWithText("Старое место выезда").assertDoesNotExist()
        ui.onNodeWithContentDescription("Обновить").performClick()
        waitFor("Комментарий не добавлен")
        ui.onNodeWithContentDescription("К списку").performClick()
        waitFor("№26  ·  Обслуживание")
        ui.onNodeWithContentDescription("Профиль").performClick()
        ui.onNodeWithText("Выйти").performScrollTo().performClick()
        waitFor("Войти")
        ui.onNodeWithTag("ticket-26").assertDoesNotExist()
    }

    @Test fun offlineRecoveryAndSwitch() {
        enter("offline")
        waitFor("Повторить")
        ui.onNodeWithText("Повторить").performClick()
        waitFor("№42  ·  Срочно")
        ui.activityRule.scenario.recreate()
        waitFor("№42  ·  Срочно")
        ui.onNodeWithContentDescription("Профиль").performClick()
        ui.onNodeWithText("Выйти").performScrollTo().performClick()
        waitFor("Войти")
        enter("8")
        waitFor("Настроить рабочее место")
        ui.onNodeWithTag("ticket-42").assertDoesNotExist()
    }

    @Test fun foregroundRefreshDetectsReassignment() {
        enter("move")
        waitFor("№42  ·  Срочно")
        ui.onNodeWithTag("ticket-42").performClick()
        waitFor("Садовая, 8")
        ui.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        ui.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        waitFor("№42 больше не назначена вам")
        waitFor("№26  ·  Обслуживание")
        ui.onNodeWithText("Садовая, 8").assertDoesNotExist()
    }

    @Test fun noContactPermission() {
        enter("limited")
        waitFor("№42  ·  Срочно")
        ui.onNodeWithTag("ticket-42").performClick()
        waitFor("Нет доступа к контакту")
        ui.onNodeWithText("Дежурный филиала", substring = true, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun reassignmentOnRefresh() {
        enter("move")
        waitFor("№42  ·  Срочно")
        ui.onNodeWithTag("ticket-42").performClick()
        waitFor("Садовая, 8")
        ui.onNodeWithText("Выезд в филиал, Лесная, 24. Вход со двора.").assertExists()
        ui.onNodeWithContentDescription("Обновить").performClick()
        waitFor("№42 больше не назначена вам")
        waitFor("№26  ·  Обслуживание")
        ui.onNodeWithTag("ticket-42").assertDoesNotExist()
        ui.onNodeWithText("Садовая, 8").assertDoesNotExist()
        ui.waitUntil(5000) {
            ui.onAllNodes(hasTestTag("ticket-26") and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("ticket-26").assertIsFocused()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("ticket-18"))
        waitFor("Проверить подключение")
    }
    @Test fun menuAndRetrospectiveReview() {
        enter("7")
        waitFor("№42  ·  Срочно")
        ui.onNodeWithTag("ticket-42").performClick()
        waitFor("Садовая, 8")
        ui.onNodeWithText("Назначить исполнителя").assertDoesNotExist()
        ui.onNodeWithContentDescription("Ещё").performClick()
        ui.onNodeWithText("Сменить исполнителя").performClick()
        ui.onNodeWithText("Отмена").performScrollTo().performClick()
        ui.onNodeWithText("Учесть работу задним числом").performScrollTo().performClick()
        ui.onNodeWithText("Длительность в минутах").performScrollTo().performTextInput("21")
        ui.onNodeWithText("Результат").performScrollTo().performTextInput("OK")
        ui.activityRule.scenario.recreate()
        waitFor("OK")
        ui.onNodeWithTag("submit").performScrollTo().performClick()
        waitFor("Ожидает подтверждения")
        ui.onNodeWithText("0 ч 21 мин 0 с").assertExists()
        ui.onNodeWithText("OK").assertExists()
        ui.onNodeWithText("Подтвердить выполнение").performScrollTo().performClick()
        ui.onNodeWithTag("submit").performScrollTo().performClick()
        waitFor("Исполнена")
        ui.onNodeWithContentDescription("Ещё").assertDoesNotExist()
    }
}
