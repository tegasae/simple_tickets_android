package ru.tegasae.tickets

import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import java.util.UUID
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class ProfileTest {
    private val store = mutableMapOf<String, SecretKey>()
    private val keys = object : Keys {
        override fun get(id: String, create: Boolean): SecretKey {
            if (!create) return store.getValue(id)
            return store.getOrPut(id) { KeyGenerator.getInstance("AES").generateKey() }
        }
        override fun delete(id: String) { store.remove(id) }
    }
    private fun restart() = Profiles(RuntimeEnvironment.getApplication(), keys)

    @Test fun presetIsManualAndRemovableAndDoesNotReplaceSelection() {
        val book = restart()
        val preset = book.selected
        assertTrue(preset.http && !preset.mayAuto && preset.login.isEmpty() && preset.secret.isEmpty())
        assertEquals("/", java.net.URI(preset.address).path)
        book.choose("demo")
        assertTrue(restart().selected.local)
        book.delete(preset)
        assertFalse(restart().all.any { it.id == preset.id })
        val context: android.content.Context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("profiles", 0).edit().remove("presetSeen").remove("removedPreset").apply()
        val upgraded = restart()
        assertTrue(upgraded.selected.local)
        assertEquals(1, upgraded.all.count { it.id == preset.id })
    }

    @Test fun upgradePreservesSelectionCredentialsAndExplicitDeletion() {
        val book = restart()
        val original = book.selected
        assertEquals("сервер для проверки работы", original.name)
        val secret = UUID.randomUUID().toString()
        book.configure(original.copy(name = "Основной сервер"))
        val legacy = book.remember("7", secret, true, true, true)
        val updated = restart()
        assertEquals(legacy.copy(name = TestServer.name), updated.selected)
        assertEquals(secret, updated.password(updated.selected))
        val reader = Reader()
        reader.attach(updated)
        assertFalse(reader.page.value.loading || reader.page.value.signedIn)
        val own = updated.configure(updated.selected.copy(name = "Мой офис"))
        assertEquals(own, restart().selected)
        val moved = updated.configure(own.copy(address = "https://example.invalid/"))
        val ctx: android.content.Context = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("profiles", 0).edit().remove("removedPreset").apply()
        val migrated = restart()
        assertEquals(moved, migrated.selected)
        val fresh = migrated.all.single(TestServer::matches)
        assertNotEquals(moved.id, fresh.id)
        assertTrue(fresh.secret.isEmpty() && fresh.login.isEmpty())
        migrated.delete(fresh)
        assertTrue(restart().canRestore)
        val again = restart().restorePreset()
        assertEquals(again, restart().selected)
        assertTrue(again.secret.isBlank())
    }

    @Test fun personalProfileWithSameAddressHasOneVisibleAlias() {
        val book = restart()
        val preset = book.selected
        book.delete(preset)
        val own = book.configure(Profile(name = "Клиенты", address = preset.address))
        val updated = restart()
        assertEquals(own, updated.selected)
        assertEquals(own, updated.all.single(TestServer::matches))
        assertFalse(updated.canRestore)
    }

    @Test fun timedHealthIsAnonymous() {
        val checks = AtomicInteger()
        Loopback(false) { q ->
            if (q.path == "/health" && q.method == "GET" && "authorization" !in q.headers) checks.incrementAndGet()
            Thread.sleep(50)
            Reply(200, """{"status":"ok"}""")
        }.use { host ->
            val result = runBlocking { Reader().check(Profile(name = "Тест", address = host.address)) }
            assertEquals(1, checks.get())
            assertTrue(result, result.substringAfter("— ").substringBefore(" мс").toLong() >= 50)
        }
    }

    @Test fun encryptedManualAutoLogoutAndKeyLoss() {
        val pw = UUID.randomUUID().toString()
        val a = restart()
        assertFalse(a.selected.mayAuto)
        val manual = a.remember("7", pw, true, true, false)
        assertFalse(manual.mayAuto)
        assertFalse(manual.json().toString().contains(pw))
        val b = restart()
        assertEquals(pw, b.password(b.selected))
        b.remember("7", pw, true, true, true)
        assertTrue(restart().selected.mayAuto)
        b.block()
        val c = restart()
        assertFalse(c.selected.mayAuto)
        assertEquals(pw, c.password(c.selected))
        c.remember("7", pw, true, true, true)
        assertTrue(restart().selected.mayAuto)
        store.clear()
        assertThrows(LostKey::class.java) { c.password(c.selected) }
        assertFalse(restart().selected.mayAuto)
        assertTrue(restart().selected.secret.isEmpty())
    }

    @Test fun changeSelectDeleteForgetAndResetTrust() {
        val a = restart()
        val one = a.remember("7", UUID.randomUUID().toString(), true, true, true)
        val p = a.configure(Profile(name = "Другая сеть", address = "https://example.invalid/"))
        assertEquals(p, restart().selected)
        assertThrows(IllegalArgumentException::class.java) { a.password(one) }
        val b = a.remember("8", UUID.randomUUID().toString(), true, true, true)
        val edited = a.configure(b.copy(address = "http://example.invalid:8000/"))
        assertTrue(edited.secret.isEmpty() && !edited.mayAuto && !store.containsKey(p.id))
        val changed = a.remember("8", UUID.randomUUID().toString(), true, true, true)
        assertTrue(a.configure(changed.copy(address = p.address, trust = "different")).login.isEmpty())
        a.remember("8", UUID.randomUUID().toString(), true, true, true)
        a.delete(p)
        assertFalse(store.containsKey(p.id))
        assertEquals(one, restart().selected)
        a.forget()
        assertTrue(store.isEmpty())
        assertFalse(restart().selected.mayAuto)
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun sameEmployeeTwoServersLate401AndHttpConsent() {
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val old = SyntheticApi()
        val fresh = SyntheticApi()
        val renew = AtomicInteger()
        val sent = AtomicInteger()
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        try {
            Loopback(false) { q ->
                if (q.path == REFRESH) renew.incrementAndGet()
                if (q.path == CONTACT) {
                    waiting.countDown()
                    release.await(8, TimeUnit.SECONDS)
                    Reply(401)
                } else old.respond(q)
            }.use { first ->
                Loopback(false) { q ->
                    if (q.path == LOGIN) sent.incrementAndGet()
                    fresh.respond(q)
                }.use { second ->
                    val book = restart()
                    val one = book.configure(Profile(name = "1", address = first.address))
                    book.remember("7", UUID.randomUUID().toString(), true, true, true)
                    val reader = Reader()
                    fun step(block: Reader.() -> Unit) = runBlocking {
                        withContext(main) { reader.block() }
                        withTimeout(12000) { reader.page.first { !it.loading } }
                    }
                    assertFalse(step { attach(book); login("7", "", automatic = true) }.signedIn)
                    assertTrue(step { login("7", "", automatic = true, consent = one.address) }.signedIn)
                    runBlocking(main) { reader.open(42) }
                    assertTrue(waiting.await(6, TimeUnit.SECONDS))
                    step { logout() }
                    val two = book.configure(Profile(name = "2", address = second.address))
                    step { login("7", UUID.randomUUID().toString(), consent = one.address) }
                    assertEquals(0, sent.get())
                    val current = step { login("7", UUID.randomUUID().toString(), consent = two.address) }
                    assertTrue(current.rows.any { it.id == 42L })
                    release.countDown()
                    runBlocking { delay(400) }
                    assertEquals(0, renew.get())
                    assertSame(current, reader.page.value)
                    assertEquals(1, sent.get())
                    step { logout() }
                }
            }
        } finally {
            release.countDown()
            Dispatchers.resetMain()
            main.close()
        }
    }
}
