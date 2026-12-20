package ru.tegasae.tickets

import java.util.concurrent.*
import java.util.concurrent.atomic.*
import org.junit.Assert.*
import org.junit.Test

class RightsRaceTest {
    @Test fun twoForbiddenReadersShareOneCheckWithoutPublishingEmptyGrants() {
        val api = SyntheticApi()
        val checks = AtomicInteger()
        val calls = AtomicInteger()
        val pair = CyclicBarrier(2)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        Loopback { q ->
            when {
                q.path == RIGHTS && checks.incrementAndGet() > 1 -> {
                    held.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    api.respond(q)
                }
                q.path.startsWith("/admin/clients/") -> {
                    calls.incrementAndGet()
                    pair.await(4, TimeUnit.SECONDS)
                    Reply(403)
                }
                else -> api.respond(q)
            }
        }.use { server ->
            val s = server.api.enter()
            val initial = s.grants
            val jobs = listOf(1L, 2L).map { id ->
                CompletableFuture.supplyAsync { runCatching { s.organization(id) }.exceptionOrNull() }
            }
            try {
                assertTrue(held.await(5, TimeUnit.SECONDS))
                assertEquals(initial, s.grants)
                // Keep both callbacks overlapping even on a single CPU.
                val began = System.nanoTime()
                val waiter = CompletableFuture.supplyAsync {
                    runCatching { s.ticket(42) }.getOrThrow().id
                }
                Thread.sleep(250)
                assertFalse(waiter.isDone)
                release.countDown()
                assertEquals(42L, waiter.get(8, TimeUnit.SECONDS))
                val elapsed = (System.nanoTime() - began) / 1000000
                java.io.File("build/a32").apply { mkdirs() }.resolve("wait.csv")
                    .writeText("heldMs,waitAndReadMs\n250,$elapsed\n")
            } finally {
                release.countDown()
                jobs.forEach { assertTrue(it.get(8, TimeUnit.SECONDS) is Forbidden) }
            }
            assertEquals(2, calls.get())
            assertEquals(2, checks.get())
        }
    }
}
