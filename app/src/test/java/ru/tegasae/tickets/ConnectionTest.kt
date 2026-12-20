package ru.tegasae.tickets

import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.*
import kotlin.concurrent.thread
import okhttp3.*
import org.junit.Assert.*
import org.junit.Test

// Fixed synthetic payloads. Only intervals and counters leave this fixture.
class ConnectionTest {
    @Test fun idleCloseReuseAndReadPhases() {
        val fixture = SyntheticApi()
        val closed = CountDownLatch(1)
        val samples = File("build/a32").apply { mkdirs() }.resolve("wire.csv")
        samples.writeText("get,newSocket,connectUs,waitUs,bodyUs,decodeAndModelUs\n")
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
            val worker = thread(isDaemon = true) {
                runCatching {
                    var requests = 0
                    while (requests < 5) {
                        listener.accept().use { socket ->
                            socket.soTimeout = 8000
                            val input = socket.getInputStream().bufferedReader()
                            while (requests < 5) {
                                val parts = (input.readLine() ?: break).split(' ')
                                val headers = mutableMapOf<String, String>()
                                while (true) {
                                    val line = input.readLine()
                                    if (line.isEmpty()) break
                                    headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                                }
                                val body = CharArray(headers["content-length"]?.toIntOrNull() ?: 0)
                                for (i in body.indices) body[i] = input.read().toChar()
                                val reply = requireNotNull(fixture.respond(Query(parts[0], parts[1], headers, String(body))))
                                val bytes = reply.json.encodeToByteArray()
                                Thread.sleep(40)
                                val header = "HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: keep-alive\r\n\r\n"
                                socket.getOutputStream().apply {
                                    write(header.encodeToByteArray() + bytes)
                                    flush()
                                }
                                if (++requests == 4) break
                            }
                        }
                        closed.countDown()
                    }
                }
            }
            val client = Profile(name = "Проверка", address = "http://127.0.0.1:${listener.localPort}/").api()
            val original = Api::class.java.getDeclaredField("client").apply { isAccessible = true }
            val meter = object : EventListener() {
                var connects = 0
                var start = 0L
                var connect = 0L
                var sent = 0L
                var headers = 0L
                var end = 0L
                override fun callStart(call: Call) { start = System.nanoTime(); connect = 0 }
                override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
                    connect = System.nanoTime() - start
                    connects++
                }
                override fun requestHeadersEnd(call: Call, request: Request) { sent = System.nanoTime() }
                override fun responseHeadersStart(call: Call) { headers = System.nanoTime() }
                override fun responseHeadersEnd(call: Call, response: Response) { headers = System.nanoTime() }
                override fun responseBodyEnd(call: Call, byteCount: Long) { end = System.nanoTime() }
                fun sample(n: Int) {
                    val parsed = System.nanoTime()
                    samples.appendText("$n,${connect > 0},${connect/1000},${(headers-sent)/1000}," +
                        "${(end-headers)/1000},${(parsed-end)/1000}\n")
                }
            }
            // Test-only observer, same network options as Profile.api().
            original.set(client, (original.get(client) as OkHttpClient).newBuilder().eventListener(meter).build())
            val s = client.enter()
            repeat(2) {
                assertEquals(42L, s.ticket(42).id)
                meter.sample(it)
            }
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertEquals(1, meter.connects)
            Thread.sleep(50)
            assertEquals(42L, s.ticket(42).id)
            meter.sample(2)
            assertEquals(2, meter.connects)
            worker.join(3000)
        }
    }
}
