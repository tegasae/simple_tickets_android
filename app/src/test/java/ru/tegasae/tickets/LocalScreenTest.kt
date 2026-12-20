package ru.tegasae.tickets

import androidx.compose.ui.test.*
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
    @Test fun launcherAndApplicationLabel() {
        ui.activityRule.scenario.onActivity { activity ->
            val pm = activity.packageManager
            val info = pm.getApplicationInfo(activity.packageName, 0)
            val launch = requireNotNull(pm.getLaunchIntentForPackage(activity.packageName))
            assertEquals("Простые заявки", pm.getApplicationLabel(info).toString())
            assertEquals("Простые заявки", launch.resolveActivityInfo(pm, 0).loadLabel(pm).toString())
        }
    }

    @Test fun largeTextAndLandscape() {
        RuntimeEnvironment.setFontScale(1.8f)
        ui.activityRule.scenario.recreate()
        ui.activityRule.scenario.onActivity {
            assertEquals(1.8f, it.resources.configuration.fontScale, 0.01f)
            assertEquals(Configuration.ORIENTATION_PORTRAIT, it.resources.configuration.orientation)
        }
        enter("service")
        waitFor("№26  ·  Обслуживание")
        ui.onNodeWithTag("ticket-26").performClick()
        waitFor("Комментарий не добавлен")
        RuntimeEnvironment.setQualifiers("w640dp-h360dp-land")
        ui.activityRule.scenario.recreate()
        waitFor("Комментарий не добавлен")
        ui.activityRule.scenario.onActivity {
            assertEquals(Configuration.ORIENTATION_LANDSCAPE, it.resources.configuration.orientation)
        }
        ui.onNodeWithText("Комментарий не добавлен").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Выйти").assertIsDisplayed()
        ui.onNodeWithText("Обновить").assertIsDisplayed()
    }
}
