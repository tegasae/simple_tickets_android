package ru.tegasae.tickets

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.buffer
import okio.source

internal class Query(val method: String, val path: String, val headers: Map<String, String>, val body: String)
internal class Reply(val code: Int, val json: String = "{}", val retryAfterZero: Boolean = false)

// Debug-only HTTP/1.1 fixture. No platform-wide trust changes or certificate files.
internal class Loopback(secure: Boolean = true, certificate: HeldCertificate? = null, private val answer: (Query) -> Reply?) : Closeable {
    constructor(handler: (Query) -> Reply?) : this(true, null, handler)
    private val host = "127.0.0.1"
    val identity = certificate ?: HeldCertificate.Builder().commonName("A3")
        .addSubjectAlternativeName(host).duration(1, TimeUnit.DAYS).build()
    private val listener = if (!secure) java.net.ServerSocket(0, 8, InetAddress.getByName(host)) else HandshakeCertificates.Builder().heldCertificate(identity).build()
        .sslContext().serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName(host))
    private val pool = Executors.newCachedThreadPool { task -> Thread(task, "A3-loopback").apply { isDaemon = true } }
    private val slots = Semaphore(8)
    val address = (if (secure) "https" else "http") + "://$host:${listener.localPort}/"
    val api: Api

    init {
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(identity.certificate).build()
        api = Api(address.toHttpUrl(), OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager))
        pool.execute {
            while (!listener.isClosed) {
                val socket = try { listener.accept() } catch (_: IOException) { break }
                if (!slots.tryAcquire()) {
                    socket.close()
                    continue
                }
                val connection = Runnable {
                    try {
                        socket.use { serve(it) }
                    } catch (_: IOException) {
                        // Aborted TLS connection or timed-out client.
                    } finally { slots.release() }
                }
                try {
                    pool.execute(connection)
                } catch (_: RejectedExecutionException) {
                    socket.close()
                    slots.release()
                }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.source().buffer()
        val parts = input.readUtf8LineStrict(1024).split(' ')
        if (parts.size != 3) return
        val headers = mutableMapOf<String, String>()
        var count = 0
        while (true) {
            val line = input.readUtf8LineStrict(4096)
            if (line.isEmpty()) break
            if (++count > 40) return
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        val length = headers["content-length"]?.toLongOrNull() ?: 0L
        if (length !in 0..65536L) return
        val reply = answer(Query(parts[0], parts[1], headers, input.readUtf8(length))) ?: return
        val payload = reply.json.encodeToByteArray()
        val extra = if (reply.retryAfterZero) "Retry-After: 0\r\n" else ""
        val header = "HTTP/1.1 ${reply.code} Fixture\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${payload.size}\r\n${extra}Connection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(header.encodeToByteArray())
            write(payload)
            flush()
        }
    }

    override fun close() {
        listener.close()
        pool.shutdown()
    }
}
