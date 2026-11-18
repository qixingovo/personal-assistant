package ai.pa.android.local

import android.test.InstrumentationTestCase
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@Suppress("DEPRECATION")
class CloudTransportDiagnosticsTest : InstrumentationTestCase() {
    fun testPaymentAndRateLimitHaveDifferentActions() {
        probe(402, "检查余额、额度和计费配置")
        probe(429, "检查频率限制和剩余额度")
    }

    fun testUnavailableRetainsStatusAndDoesNotRetry() = probe(503, "HTTP 503")

    fun testBodyReadTimeoutIsNotAFormatError() = probe(200, "模型请求超时", stall = true)

    private fun probe(status: Int, expected: String, stall: Boolean = false) {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val requests = AtomicInteger()
            val port = server.localPort
            server.soTimeout = 4000
            val worker = thread(isDaemon = true) {
                repeat(2) { i ->
                    try {
                        server.accept().use { socket ->
                            requests.incrementAndGet()
                            socket.soTimeout = 1500
                            val reader = socket.getInputStream().bufferedReader()
                            check(reader.readLine().startsWith("POST /v1/chat/completions"))
                            var contentLength = 0
                            while(true) {
                                val line = reader.readLine() ?: error("Missing headers")
                                if(line.isEmpty()) break
                                if(line.startsWith("Content-Length:", true)) contentLength = line.substringAfter(':').trim().toInt()
                            }
                            repeat(contentLength) { check(reader.read() != -1) } // fixed ASCII probe
                            val body = "provider-private-fixture"
                            val headers = "HTTP/1.1 $status Fixture\r\nConnection: close\r\nRetry-After: 0\r\nContent-Length: ${body.length}\r\n\r\n"
                            socket.getOutputStream().apply {
                                write((headers + if(stall) "{" else body).toByteArray()); flush()
                            }
                            if(stall) Thread.sleep(850)
                        }
                    } catch(_: SocketTimeoutException) { return@thread }
                    if(i == 0) server.soTimeout = 300
                }
            }
            val origin = "http://127.0.0.1:$port"
            val diagnostic = runBlocking {
                CloudModel(ModelSettings(instrumentation.targetContext), if(stall) 300 else 1500)
                    .diagnose(ModelConfig("$origin/v1", "fixture", "fixture-key", origin), false)
            }
            worker.join(4500)
            assertFalse(worker.isAlive)
            assertTrue(diagnostic, diagnostic.contains(expected))
            assertTrue(diagnostic, diagnostic.contains("耗时") && diagnostic.contains("费用以服务商账单为准"))
            assertFalse(diagnostic, diagnostic.contains("provider-private-fixture") || diagnostic.contains("fixture-key") || diagnostic.contains(origin))
            assertEquals(1, requests.get())
        }
    }
}
