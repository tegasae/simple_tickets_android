package ru.tegasae.tickets

import android.graphics.Bitmap
import android.view.WindowInsets
import android.view.WindowManager
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*

/** Overlay test for disposable CI emulator only, after synthetic sign-in. */
class PhoneJourney : Journey() {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun folder() = File(instrumentation.targetContext.filesDir, "review").apply { mkdirs() }
    private fun allowed() {
        check(InstrumentationRegistry.getArguments().getString("review") == "synthetic")
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk") ||
            android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
    }
    private val frames = java.util.concurrent.CopyOnWriteArrayList<Long>()
    private val listener = android.view.Window.OnFrameMetricsAvailableListener { _, frame, _ ->
        frames.add(frame.getMetric(android.view.FrameMetrics.TOTAL_DURATION) / 1000)
    }
    @org.junit.Before fun monitor() {
        allowed()
        ui.activityRule.scenario.onActivity {
            it.window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(it.mainLooper))
        }
    }
    @org.junit.After fun finish() {
        ui.activityRule.scenario.onActivity { it.window.removeOnFrameMetricsAvailableListener(listener) }
    }
    override fun report(route: String, taps: Int, scrolls: Int, time: Long) {
        allowed()
        val samples = frames.sorted()
        if (samples.isNotEmpty()) File(folder(), "$route-frames.txt").writeText(
            "frames=" + samples.size + " medianUs=" + samples[samples.size / 2] + " p95Us=" +
                samples[((samples.size * 95 + 99) / 100) - 1])
        File(folder(), "$route.csv").writeText("route,taps,scrolls,ms\n$route,$taps,$scrolls,$time\n")
    }
    override fun photo(label: String) {
        allowed()
        ui.waitForIdle()
        val window = ui.activity.window
        try {
            instrumentation.runOnMainSync {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                if (label == "search") window.insetsController?.show(WindowInsets.Type.ime())
            }
            Thread.sleep(800)
            ui.waitForIdle()
            var ime = false
            instrumentation.runOnMainSync {
                ime = window.decorView.rootWindowInsets.isVisible(WindowInsets.Type.ime())
            }
            if (label == "search" && !ime) {
                for (attempt in 1..10) {
                    instrumentation.runOnMainSync {
                        val current = window.currentFocus ?: return@runOnMainSync
                        current.context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                            .showSoftInput(current, 0)
                        window.insetsController?.show(WindowInsets.Type.ime())
                    }
                    Thread.sleep(500)
                    instrumentation.runOnMainSync {
                        ime = window.decorView.rootWindowInsets.isVisible(WindowInsets.Type.ime())
                    }
                    if (ime) break
                }
                ui.waitForIdle()
            }
            val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot()).copy(Bitmap.Config.ARGB_8888, false)
            val pixels = mutableSetOf<Int>()
            for (x in 0 until image.width step 7) for (y in 100 until image.height - 100 step 7)
                pixels += image.getPixel(x, y)
            check(pixels.size > 16)
            File(folder(), "$label.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            image.recycle()
            val config = ui.activity.resources.configuration
            val night = if (config.isNightModeActive) "yes" else "no"
            File(folder(), "$label.txt").writeText(
                "widthDp=${config.screenWidthDp} fontScale=${config.fontScale} ime=$ime theme=$night colors=${pixels.size}")
        } finally {
            instrumentation.runOnMainSync { window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
    }
}
