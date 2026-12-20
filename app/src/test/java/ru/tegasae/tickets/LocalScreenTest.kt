package ru.tegasae.tickets

import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import android.content.res.Configuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w360dp-h640dp-port")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class LocalScreenTest : ScreenCases() {
    @Config(sdk = [30, 31])
    @Test fun rootBack() {
        enter("service")
        waitFor("№26")
        ui.activityRule.scenario.onActivity {
            it.onBackPressedDispatcher.onBackPressed()
            org.junit.Assert.assertFalse(it.isFinishing)
        }
    }

    @Test fun launcherAndApplicationLabel() {
        ui.activityRule.scenario.onActivity { activity ->
            val pm = activity.packageManager
            val info = pm.getApplicationInfo(activity.packageName, 0)
            val launch = requireNotNull(pm.getLaunchIntentForPackage(activity.packageName))
            assertEquals("Простые заявки", pm.getApplicationLabel(info).toString())
            assertEquals("Простые заявки", launch.resolveActivityInfo(pm, 0).loadLabel(pm).toString())
        }
    }

    @Test fun clientInputAndSelection() {
        enter("7")
        waitFor("№42")
        val field = ui.onNodeWithTag("client-search")
        field.performClick()
        val north = "Садовая, 8"
        ui.onNodeWithText(north).assertDoesNotExist()
        field.performTextInput("Ю")
        field.performTextReplacement("   СеВ   ")
        waitFor(north)
        ui.onNodeWithText("Парковая, 2").assertDoesNotExist()
        field.performTextClearance()
        ui.onNodeWithText(north).assertDoesNotExist()
        field.performTextInput("1")
        waitFor("Совпадений нет")
        field.performTextReplacement("Север")
        waitFor(north)
        ui.onNodeWithText(north).performClick()
        waitFor("№42")
        ui.onNodeWithContentDescription("Снять фильтр").performClick()
        waitFor("№42")
        ui.onNodeWithContentDescription("Снять фильтр").assertDoesNotExist()
        ui.onNodeWithContentDescription("Принять заявку").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        field.performTextInput("Север")
        ui.onNodeWithTag("submit").performScrollTo().performClick()
        waitFor("Выберите клиента")
        waitFor(north)
        field.performScrollTo()
        ui.onNodeWithText(north).performScrollTo().assertIsDisplayed().performClick()
        ui.onNodeWithText("Тема").performTextInput("Старый текст")
        ui.onNodeWithText("Выбрать контакт").performScrollTo().performClick()
        ui.onNodeWithText("Контактное лицо").performTextInput("Дежур")
        val person = "Дежурный филиала"
        waitFor(person)
        ui.onNodeWithText(person).performScrollTo().performClick()
        ui.onNodeWithContentDescription("Сменить клиента").performScrollTo().performClick()
        ui.onNodeWithText("Сменить").performClick()
        ui.onNodeWithText("Старый текст").assertDoesNotExist()
        ui.onNodeWithText("Дежурный филиала").assertDoesNotExist()
    }

    @Config(qualifiers = "w320dp-h640dp-port-night")
    @Test fun smallPhoneNormalFont() = searchOnSmallPhone(1f)

    @Config(qualifiers = "w360dp-h760dp-port")
    @Test fun doubleFontAndSearch() = searchOnSmallPhone(2f)

    private fun searchOnSmallPhone(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        ui.activityRule.scenario.recreate()
        enter("7")
        waitFor("№42")
        ui.onNodeWithTag("register").assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        ui.onNodeWithTag("client-search").performClick().performTextInput("Сев")
        waitFor("Садовая, 8")
        ui.onNodeWithText("Садовая, 8").performScrollTo().assertIsDisplayed().performClick()
        waitFor("№42")
        ui.onNodeWithTag("ticket-42").assertIsDisplayed()
        ui.onNodeWithContentDescription("Снять фильтр").assertIsDisplayed()
    }

    @Test fun largeTextAndLandscape() {
        RuntimeEnvironment.setFontScale(1.8f)
        ui.activityRule.scenario.recreate()
        ui.activityRule.scenario.onActivity {
            assertEquals(1.8f, it.resources.configuration.fontScale, 0.01f)
            assertEquals(Configuration.ORIENTATION_PORTRAIT, it.resources.configuration.orientation)
        }
        enter("service")
        waitFor("№26")
        ui.onNodeWithTag("ticket-26").performClick()
        waitFor("Комментарий не добавлен")
        RuntimeEnvironment.setQualifiers("w640dp-h360dp-land")
        ui.activityRule.scenario.recreate()
        waitFor("Комментарий не добавлен")
        ui.activityRule.scenario.onActivity {
            assertEquals(Configuration.ORIENTATION_LANDSCAPE, it.resources.configuration.orientation)
        }
        ui.onNodeWithText("Комментарий не добавлен").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("К списку").assertIsDisplayed()
        ui.onNodeWithContentDescription("Обновить").assertIsDisplayed()
    }
    @Config(qualifiers = "w320dp-h640dp-port")
    @Test fun compactBoardAndTabs() {
        RuntimeEnvironment.setFontScale(2f)
        ui.activityRule.scenario.recreate()
        enter("7")
        waitFor("№42")
        ui.onNodeWithText("Списки").performClick()
        ui.onNodeWithText("Входящие").performScrollTo().performClick()
        waitFor("№42")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("ticket-46"))
        ui.onNodeWithTag("ticket-46").performClick()
        waitFor("Назначить исполнителя")
        ui.onNodeWithContentDescription("Ещё").assertDoesNotExist()
        ui.onNodeWithText("Назначить исполнителя").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Заявка ▾").performClick()
        ui.onNodeWithText("Комментарии").performScrollTo().performClick()
        ui.onNodeWithText("Добавить комментарий").performScrollTo().assertIsDisplayed()
    }
    @Config(qualifiers = "w400dp-h800dp-port-night")
    @Test fun initialAssignmentDarkTheme() {
        enter("7")
        waitFor("№42")
        ui.onNodeWithText("Входящие").performClick()
        waitFor("№42")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("ticket-46"))
        ui.onNodeWithTag("ticket-46").performClick()
        waitFor("Назначить исполнителя")
        ui.onNodeWithText("Назначить исполнителя").performScrollTo().performClick()
        ui.onNodeWithText("Отдел · Не выбран").performScrollTo().performClick()
        ui.onNodeWithText("Название отдела").performTextInput("Сер")
        waitFor("Сервис")
        ui.onNodeWithText("Сервис").performScrollTo().performClick()
        ui.onNodeWithText("Выбрать исполнителя").performScrollTo().performClick()
        ui.onNodeWithText("Имя сотрудника").performTextInput("а")
        waitFor("Анна Волкова")
        ui.onNodeWithText("Мария Шилова").assertDoesNotExist()
        ui.onNodeWithText("Анна Волкова").performScrollTo().performClick()
        ui.onNodeWithTag("submit").performScrollTo().performClick()
        ui.onNodeWithText("Назначить").performClick()
        waitFor("Анна Волкова")
        ui.onNodeWithText("Назначить исполнителя").assertDoesNotExist()
        ui.onNodeWithContentDescription("Ещё").assertIsDisplayed()
    }
}
