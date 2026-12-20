package ru.tegasae.tickets

import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test

class TransportTest {
    @Test fun addressFormatsAndInvalidInput() {
        assertEquals("https://tickets.example.org/api/", normalize("tickets.example.org/api"))
        assertEquals("http://tickets.local:8000/", normalize("http://tickets.local:8000"))
        assertEquals("https://192.168.1.100:8443/", normalize("https://192.168.1.100:8443"))
        for (s in listOf("https://", "ftp://bad", "https://x:0", "https://user:pass@host",
            "https://host?data", "host#tag", "https:///path", "bad host", "host:65536"))
            assertThrows(IllegalArgumentException::class.java) { normalize(s) }
    }

    private fun Loopback.profile() = Profile(name = "A", address = address + "api/v1/",
        trust = if (address.startsWith("http:")) "" else Base64.getEncoder().encodeToString(identity.certificate.encoded))

    @Test fun httpHttpsEveryRequestUsesPrefixAndHealthIsAnonymous() {
        for (secure in listOf(false, true)) {
            val server = SyntheticApi()
            val paths = mutableListOf<String>()
            Loopback(secure) { q ->
                paths.add(q.path)
                check(q.path.startsWith("/api/v1/"))
                val path = q.path.removePrefix("/api/v1")
                when (path) {
                    "/health" -> {
                        check(q.body.isEmpty() && "authorization" !in q.headers)
                        server.respond(Query(q.method, path, q.headers, q.body))
                    }
                    else -> server.respond(Query(q.method, path, q.headers, q.body))
                }
            }.use { host ->
                var warning = ""
                val api = host.profile().api { warning = it }
                api.check()
                val s = api.enter()
                s.mine()
                s.contact(s.ticket(42))
                s.organization(1)
                s.choices(Catalog.CONTACTS, 1)
                s.submit(Command(Action.NEW, client = 1, title = "Тест"), false)
                s.submit(Command(Action.START, s.ticket(42)), false)
                s.logout()
                assertTrue(paths.size > 10)
                assertEquals(secure, warning.contains("истекает"))
            }
        }
    }

    @Test fun untrustedWrongNameExpiredAndNoCrossProfileTrust() {
        val count = AtomicInteger()
        val now = System.currentTimeMillis()
        for (identity in listOf(
            HeldCertificate.Builder().commonName("bad").addSubjectAlternativeName("other.invalid").build(),
            HeldCertificate.Builder().commonName("old").addSubjectAlternativeName("127.0.0.1")
                .validityInterval(now - 120000, now - 60000).build())) {
            Loopback(certificate = identity) { count.incrementAndGet(); Reply(401) }.use {
                val failure = runCatching { it.profile().api().enter() }.exceptionOrNull()
                assertTrue(failure is SSLException || failure is java.security.cert.CertificateExpiredException)
            }
        }
        Loopback { count.incrementAndGet(); Reply(401) }.use { host ->
            val untrusted = host.profile().copy(id = UUID.randomUUID().toString(), trust = "")
            assertThrows(SSLException::class.java) { untrusted.api().enter() }
            Loopback { count.incrementAndGet(); Reply(401) }.use { other ->
                assertThrows(SSLException::class.java) { other.profile().copy(trust = host.profile().trust).api().enter() }
            }
        }
        assertEquals(0, count.get())
    }

    @Test fun importedAuthorityAndNoRedirect() {
        val authority = HeldCertificate.Builder().certificateAuthority(1).commonName("root").build()
        val leaf = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").signedBy(authority)
            .duration(1, TimeUnit.DAYS).build()
        val count = AtomicInteger()
        Loopback(certificate = leaf) { q ->
            count.incrementAndGet()
            if (q.path.endsWith("/health")) Reply(200, """{"status":"ok"}""") else Reply(307)
        }.use { host ->
            val api = host.profile().copy(trust = Base64.getEncoder().encodeToString(authority.certificate.encoded)).api()
            api.check()
            assertEquals(307, assertThrows(HttpFailure::class.java) { api.enter() }.status)
            assertEquals(2, count.get())
        }
    }
}
