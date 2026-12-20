package ru.tegasae.tickets

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class DeviceStorageTest {
    @Test fun deviceKeyAndRestart() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val book = Profiles(context)
        val before = book.selected
        val sample = book.configure(Profile(name = "Проверка", address = "https://local.invalid/"))
        try {
            val pw = UUID.randomUUID().toString()
            book.remember("7", pw, true, true, true)
            val reopened = Profiles(context)
            assertTrue(reopened.selected.mayAuto)
            assertEquals(pw, reopened.password(reopened.selected))
            reopened.block()
            assertFalse(Profiles(context).selected.mayAuto)
            DeviceKeys.delete(sample.id)
            assertThrows(LostKey::class.java) { reopened.password(reopened.selected) }
            assertTrue(Profiles(context).selected.secret.isEmpty())
        } finally {
            val clean = Profiles(context)
            clean.delete(sample)
            clean.choose(before.id)
        }
    }
}
