package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@Suppress("DEPRECATION")
class WebToolsAndRegistryTest : InstrumentationTestCase() {
    fun testUrlValidationSsrfGuardAndIntentDetection() {
        // Ordinary chat and local personal-data search stay offline-first (no unsolicited web search)
        assertNull(DeepSeekWebTools.detectPlan("你好，帮我写一首关于春天的短诗"))
        assertNull(DeepSeekWebTools.detectPlan("记住我喜欢吃抹茶蛋糕"))
        assertNull(DeepSeekWebTools.detectPlan("搜索我的资料里关于奖学金的记录"))
        assertNull(DeepSeekWebTools.detectPlan("帮我查一下本地待办"))

        // Explicit cues, natural "搜索..." phrasing, & forceWebSearch trigger Search
        val p1 = DeepSeekWebTools.detectPlan("帮我上网查一下今天的天气")
        assertTrue(p1 is WebToolPlan.Search)
        val p1b = DeepSeekWebTools.detectPlan("搜索deepseek的官方文档给我总结重点")
        assertTrue(p1b is WebToolPlan.Search)
        assertEquals("deepseek的官方文档给我总结重点", (p1b as WebToolPlan.Search).query)
        val p2 = DeepSeekWebTools.detectPlan("DeepSeek API 定价", forceWebSearch = true)
        assertTrue(p2 is WebToolPlan.Search)
        assertEquals("DeepSeek API 定价", (p2 as WebToolPlan.Search).query)

        // Base URL normalization without /v1 still targets /v1/tools/search
        val noV1 = okhttp3.HttpUrl.Companion.run { "https://api.deepseek.com".toHttpUrl() }
        assertEquals("https://api.deepseek.com/v1/tools/search", DeepSeekWebTools.resolveToolUrl(noV1, "tools/search").toString())
        val withV1 = okhttp3.HttpUrl.Companion.run { "https://api.deepseek.com/v1".toHttpUrl() }
        assertEquals("https://api.deepseek.com/v1/tools/search", DeepSeekWebTools.resolveToolUrl(withV1, "tools/search").toString())

        // Minimal web_search / web_fetch tool-call JSON without reply/tasks/memory/todos must decode cleanly
        val minSearch = ChatPlanCodec.decode("""{"web_search":"Codeforces upcoming contests"}""")
        assertEquals("Codeforces upcoming contests", minSearch.webSearch)
        val minFetch = ChatPlanCodec.decode("""{"reply":"","web_fetch":"https://codeforces.com/contests"}""")
        assertEquals("https://codeforces.com/contests", minFetch.webFetch)

        // Sources footer deduplicates fragment/query mirrors, caps at 4, and splits cleanly for collapsible UI
        val footer = DeepSeekWebTools.formatSourcesFooter(
            "2026-11-25 14:12",
            listOf(
                ToolSource("CF Mirror", "https://codeforces.com/topic/159805/en6?locale=en"),
                ToolSource("CF Mirror Dup", "https://codeforces.com/topic/159805/en6#comments"),
                ToolSource("CF Contests", "https://codeforces.com/contests"),
            ),
        )
        val parsed = DeepSeekWebTools.splitSourcesFooter("近期有 1 场比赛。$footer")
        assertTrue(parsed.hasFooter)
        assertEquals("近期有 1 场比赛。", parsed.body)
        assertEquals("2026-11-25 14:12", parsed.fetchedAt)
        assertEquals(2, parsed.sources.size)

        // Non-write summary answers must never be stripped into empty/fallback text
        val summaryReply = "已为你整理 DeepSeek 官方文档重点如下：\n1. 支持联网工具。"
        assertEquals(summaryReply, ExecutionPolicy.replyContent(summaryReply))

        // Chinese reminder lead-time ("提前半个小时" / "提前半小时" / "提前一小时") normalizes to schedulable format
        assertEquals("提前30分钟", ExecutionPolicy.reminderText("记为待办：你按照官方比赛时间提前半个小时提醒我"))
        assertEquals("提前30分钟", ExecutionPolicy.reminderText("提前半小时提醒我"))
        assertEquals("提前1小时", ExecutionPolicy.reminderText("提前一小时提醒"))
        assertTrue(ExecutionPolicy.isTodoFollowupReference("记为待办：给我做最近cf比赛的提醒"))

        // Public URL triggers Fetch
        val p3 = DeepSeekWebTools.detectPlan("请总结这篇文章 https://docs.deepseek.com/api/tools")
        assertTrue(p3 is WebToolPlan.Fetch)
        assertEquals(listOf("https://docs.deepseek.com/api/tools"), (p3 as WebToolPlan.Fetch).urls)

        // Private/local SSRF & credentialed URLs must be rejected
        for (bad in listOf(
            "http://127.0.0.1:8080/secret",
            "http://localhost/admin",
            "http://192.168.1.1/router",
            "http://10.0.0.1/internal",
            "https://user:pass@example.com/private",
            "file:///etc/passwd",
        )) {
            try {
                DeepSeekWebTools.validatePublicWebUrl(bad)
                fail("Expected SSRF/invalid URL rejection: $bad")
            } catch (_: DeepSeekWebTools.WebToolException) {
            }
        }
        assertTrue(DeepSeekWebTools.extractPublicUrls("检查 http://127.0.0.1:9999/test").isEmpty())
    }

    fun testToolExecutorPermissionTimeoutCancellationAndAuditLogs() = runBlocking {
        val real = instrumentation.targetContext
        val prefix = "tool-exec-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val settings = ToolSettings(isolated)
            val executor = ToolExecutor(settings)

            // 1. Permission OFF -> DENIED without invoking block
            settings.setPermission(ToolPermission.WEB_SEARCH, false)
            var called = false
            val denied = executor.execute(ToolRegistry.DEEPSEEK_WEB_SEARCH, "test query") {
                called = true
                "should not run" to emptyList()
            }
            assertFalse(called)
            assertEquals(ToolExecutionStatus.DENIED, denied.status)

            // 2. Permission ON + Timeout -> TIMEOUT
            settings.setPermission(ToolPermission.WEB_SEARCH, true)
            val timedOut = executor.execute(ToolRegistry.DEEPSEEK_WEB_SEARCH, "slow query", timeoutMs = 80L) {
                delay(500L)
                "late" to emptyList()
            }
            assertEquals(ToolExecutionStatus.TIMEOUT, timedOut.status)

            // 3. Cancellation -> CANCELLED recorded and propagated
            val deferred = async {
                executor.execute(ToolRegistry.DEEPSEEK_WEB_FETCH, "https://example.com") {
                    delay(2_000L)
                    "never" to emptyList()
                }
            }
            delay(50L)
            deferred.cancel()
            try {
                deferred.await()
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
            }

            // 4. Success -> SUCCESS recorded with source count
            val ok = executor.execute(ToolRegistry.DEEPSEEK_WEB_SEARCH, "kotlin") {
                "result body" to listOf(ToolSource("Kotlin Docs", "https://kotlinlang.org"))
            }
            assertTrue(ok.ok)
            assertEquals(1, ok.sources.size)

            val logs = settings.recentRecords(10)
            assertEquals(4, logs.size)
            assertEquals(ToolExecutionStatus.SUCCESS, logs[0].status)
            assertEquals(1, logs[0].sourcesCount)
            assertEquals(ToolExecutionStatus.CANCELLED, logs[1].status)
            assertEquals(ToolExecutionStatus.TIMEOUT, logs[2].status)
            assertEquals(ToolExecutionStatus.DENIED, logs[3].status)
        } finally {
            real.deleteSharedPreferences("$prefix-tool_registry_v1")
        }
    }

    fun testEndToEndDeepSeekWebSearchAndFetchThroughLocalRuntime() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "r55-web-${UUID.randomUUID()}").apply { mkdirs() }
        val prefix = root.name
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        val searchHits = AtomicInteger(0)
        val fetchHits = AtomicInteger(0)
        val server = ServerSocket(0)
        val port = server.localPort
        val running = AtomicBoolean(true)
        val worker = thread(isDaemon = true) {
            while (running.get()) {
                val sock = try { server.accept() } catch (_: Exception) { break }
                try {
                    sock.use { s ->
                        val input = s.getInputStream()
                        val headerBuf = ByteArrayOutputStream()
                        var match = 0
                        while (true) {
                            val b = input.read()
                            if (b < 0) break
                            headerBuf.write(b)
                            match = when {
                                match == 0 && b == '\r'.code -> 1
                                match == 1 && b == '\n'.code -> 2
                                match == 2 && b == '\r'.code -> 3
                                match == 3 && b == '\n'.code -> 4
                                else -> 0
                            }
                            if (match == 4) break
                        }
                        val lines = headerBuf.toString("UTF-8").split("\r\n")
                        val path = lines.firstOrNull().orEmpty().split(' ').getOrNull(1).orEmpty()
                        val headers = lines.drop(1).mapNotNull { l ->
                            val idx = l.indexOf(':')
                            if (idx > 0) l.substring(0, idx).trim().lowercase() to l.substring(idx + 1).trim() else null
                        }.toMap()
                        val len = headers["content-length"]?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(len)
                        var off = 0
                        while (off < len) {
                            val r = input.read(bodyBytes, off, len - off)
                            if (r < 0) break
                            off += r
                        }
                        val out = s.getOutputStream()
                        fun sendJson(json: String) {
                            val bytes = json.toByteArray(Charsets.UTF_8)
                            val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                            out.write(head.toByteArray(Charsets.US_ASCII))
                            out.write(bytes)
                            out.flush()
                        }
                        when (path) {
                            "/v1/tools/search" -> {
                                searchHits.incrementAndGet()
                                sendJson("""{"results":[{"rerank_score":2.4,"title":"DeepSeek 官方文档","url":"https://api-docs.deepseek.com/","snippet":"DeepSeek API 支持官方网页搜索与抓取工具。","summary":"DeepSeek 官方提供 /v1/tools/search 与 /v1/tools/fetch 接口。","content":""}]}""")
                            }
                            "/v1/tools/fetch" -> {
                                fetchHits.incrementAndGet()
                                sendJson("""{"title":"DeepSeek Fetch 示例页","content":"# 示例正文\n这是从网页提取的只读 Markdown 内容。"}""")
                            }
                            "/v1/chat/completions" -> {
                                val reqBody = bodyBytes.toString(Charsets.UTF_8)
                                if (reqBody.contains("codeforces") && !reqBody.contains("实时联网抓取资料")) {
                                    sendJson("""{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"reply\":\"\",\"tasks\":[],\"memory\":[],\"todos\":[],\"web_search\":\"Codeforces upcoming contests\"}"}}]}""")
                                } else {
                                    sendJson("""{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"根据刚刚联网检索的结果，已获取最新公开网页信息。"}}]}""")
                                }
                            }
                            else -> sendJson("""{"error":"not_found"}""")
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        val modelSettings = ModelSettings(isolated)
        modelSettings.save("http://127.0.0.1:$port/v1", "deepseek-chat", "sk-test-key-1234567890", clearKey = false)
        val store = LocalStore(isolated)
        val runtime = LocalRuntime(isolated, store, modelSettings)
        try {
            // 1. Forced web search via ComposerMode.WEB_SEARCH
            runtime.send("联网搜索：DeepSeek 工具接口", forceWebSearch = true)
            val deadline1 = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < deadline1 && runtime.isChatBusy()) Thread.sleep(40)
            val reply1 = store.snapshot().rows("events").last { it.str("type") == "reply" }.str("content")
            assertEquals(1, searchHits.get())
            assertTrue(reply1.contains("实时联网来源"))
            assertTrue(reply1.contains("https://api-docs.deepseek.com/"))
            assertTrue(reply1.contains("抓取时间："))
            // Read-only guarantee: web search must not auto-write todos or proposals
            assertEquals(0, store.snapshot().rows("todos").size)

            // 2. Direct URL fetch
            runtime.send("帮我总结 https://example.com/article")
            val deadline2 = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < deadline2 && runtime.isChatBusy()) Thread.sleep(40)
            assertEquals(1, fetchHits.get())
            val reply2 = store.snapshot().rows("events").last { it.str("type") == "reply" }.str("content")
            assertTrue(reply2.contains("https://example.com/article"))

            // 3. Model-initiated web_search for natural real-time queries (no regex hit required)
            runtime.send("最近有什么codeforces的比赛吗")
            val deadline2b = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < deadline2b && runtime.isChatBusy()) Thread.sleep(40)
            assertEquals(2, searchHits.get())
            val reply2b = store.snapshot().rows("events").last { it.str("type") == "reply" }.str("content")
            assertTrue(reply2b.contains("实时联网来源"))
            assertTrue(reply2b.contains("https://api-docs.deepseek.com/"))

            // 4. Disabling WEB_SEARCH permission blocks new search calls cleanly
            runtime.toolSettings.setPermission(ToolPermission.WEB_SEARCH, false)
            runtime.send("上网查一下今天新闻", forceWebSearch = true)
            val deadline3 = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline3 && runtime.isChatBusy()) Thread.sleep(40)
            assertEquals(2, searchHits.get())
            assertEquals("failed", store.snapshot().str("chatStatus"))
            assertEquals(ToolExecutionStatus.DENIED, runtime.toolSettings.recentRecords(1).single().status)
        } finally {
            runtime.close()
            running.set(false)
            runCatching { server.close() }
            worker.join(1000)
            real.deleteSharedPreferences("$prefix-local_model")
            real.deleteSharedPreferences("$prefix-tool_registry_v1")
            root.deleteRecursively()
        }
    }
}
