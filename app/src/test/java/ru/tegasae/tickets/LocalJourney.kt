package ru.tegasae.tickets

import java.io.File
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w360dp-h760dp-port")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class LocalJourney : Journey() {
    override fun photo(label: String) = Unit
    override fun report(route: String, taps: Int, scrolls: Int, time: Long) {
        val folder = File("build/a32").apply { mkdirs() }
        File(folder, "$route.csv").writeText("route,taps,scrolls,ms\n$route,$taps,$scrolls,$time\n")
    }
}
