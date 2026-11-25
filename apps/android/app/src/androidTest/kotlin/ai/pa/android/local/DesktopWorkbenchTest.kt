package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@Suppress("DEPRECATION")
class DesktopWorkbenchTest : InstrumentationTestCase() {
    fun testCompletionCardIsCompactAndHidesDesktopFooter() {
        val raw = "任务「列出 D 盘根目录文件夹」已完成：\n```\n01_Workspaces\n02_Academics\n03_DevTools\n04_Software\n05_Games\n06_Office\n07_Archive\n08_AppData\n```\n\n— 可在电脑 DeepSeek Harness 桌面端打开目录「C:\\Users\\Lenovo\\Desktop\\personal agent\\cowork-data\\dsh-inbox」直接接手继续聊（会话：session-d62b7bb2）—\n完整结果与代码差异可在工作页查看。"
        val tasks = listOf(
            buildJsonObject { put("id", "t1"); put("title", "列出 D 盘根目录文件夹") },
            buildJsonObject { put("id", "t2"); put("title", "列出 D 盘根目录文件夹") },
        )
        val notice = chatNotice(raw, tasks)
        assertEquals("已完成", notice.statusBadge)
        assertFalse(notice.detail.contains("DeepSeek Harness"))
        assertFalse(notice.detail.contains("session-"))
        assertFalse(notice.detail.contains("```"))
        assertFalse(notice.detail.contains("完整结果与代码差异"))
        assertTrue(notice.detail.contains("01_Workspaces"))
        assertTrue(notice.detail.lines().size <= 8)
        // Ambiguous duplicate titles still link to the newest matching task instead of dumping raw text.
        assertEquals("t2", notice.taskId)
    }

    fun testTaskArchiveAndCompactSubtitle() {
        val real = instrumentation.targetContext
        val root = java.io.File(real.cacheDir, "work-archive-${UUID.randomUUID()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): java.io.File = root
        }
        val store = LocalStore(isolated)
        try {
            val tid = store.createTask("列出 D 盘根目录文件夹", "在 Windows 上列出 D 盘一级文件夹", "coding", "projects", "queued")
            // Running/queued task cannot be archived.
            val blocked = try { store.setTaskArchived(tid, true); false } catch (_: IllegalArgumentException) { true }
            assertTrue(blocked)
            store.updateTask(tid, "completed", result = "```\n01_Workspaces\n02_Academics\n```\n— 可在电脑 DeepSeek Harness 打开")
            val tObj = store.snapshot().rows("tasks").first { it.str("id") == tid }
            val sub = compactTaskListSubtitle(tObj)
            assertEquals("01_Workspaces", sub)
            assertFalse(sub.contains("DeepSeek Harness"))
            assertFalse(tObj.isTaskArchived())
            // Archive & unarchive persist cleanly and pass StateValidator.
            store.setTaskArchived(tid, true)
            assertTrue(store.snapshot().rows("tasks").first { it.str("id") == tid }.isTaskArchived())
            store.setTaskArchived(tid, false)
            assertFalse(store.snapshot().rows("tasks").first { it.str("id") == tid }.isTaskArchived())
        } finally {
            root.deleteRecursively()
        }
    }

    fun testMainChatCanReadCompletedTaskResultsForR67() {
        val real = instrumentation.targetContext
        val root = java.io.File(real.cacheDir, "r67-task-read-${UUID.randomUUID()}").apply { mkdirs() }
        val prefix = root.name
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): java.io.File = root
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        val store = LocalStore(isolated)
        val runtime = LocalRuntime(isolated, store, ModelSettings(isolated))
        try {
            val taskResult = "任务完成，D 盘存在且可正常访问。\nD:\\ 根目录一级文件夹（共 24 个）\n1. .pnpm-store\n2. 01_Workspaces\n3. 02_Academics\n4. 03_DevTools"
            val tid = store.createTask("列出 D 盘根目录一级文件夹", "列出 D 盘目录", "coding", "projects", "queued")
            store.updateTask(tid, "completed", result = taskResult)
            // Even if 6 failed/queued tasks follow, the completed task result must still be visible.
            repeat(6) { idx ->
                val fid = store.createTask("后续失败任务$idx", "测试", "coding", "projects", "queued")
                store.updateTask(fid, "failed", error = "timeout")
            }
            val userMsg = "把D 盘内容记到记忆资料里"
            assertTrue(MemoryIntent.requested(userMsg))
            val ctx = runtime.recentTasksContextLocked(userMsg)
            assertTrue(ctx.contains("列出 D 盘根目录一级文件夹"))
            assertTrue(ctx.contains("01_Workspaces"))
            assertTrue(ctx.contains("[completed]"))
            assertTrue(ctx.contains("结果摘录："))
            // Grounding allows saving real formatted task output, while blocking hallucinated folders.
            val realSummary = "D 盘根目录一级文件夹：.pnpm-store、01_Workspaces、02_Academics、03_DevTools"
            val fakeSummary = "D 盘根目录一级文件夹：SecretNuclearCodes、FakeFolder999、MadeUpDir"
            assertTrue(MemoryIntent.groundedInTaskResult(userMsg, taskResult, realSummary))
            assertFalse(MemoryIntent.groundedInTaskResult(userMsg, taskResult, fakeSummary))
            // Short explicit confirmation ("写入" or "好的" after assistant offered to write) must save directly without re-asking.
            val offerReply = "你之前说要把 D 盘内容记到记忆资料里，需要我现在把这份列表写进去吗？"
            assertTrue(MemoryIntent.requested("写入"))
            assertTrue(MemoryIntent.groundedInTaskResult("写入", taskResult, realSummary, offerReply))
            assertTrue(MemoryIntent.groundedInTaskResult("好的", taskResult, realSummary, offerReply))
            assertFalse(MemoryIntent.groundedInTaskResult("好的", taskResult, realSummary, "今天天气不错"))
            assertFalse(MemoryIntent.groundedInTaskResult("不要写入", taskResult, realSummary, offerReply))
        } finally {
            runtime.close()
            real.deleteSharedPreferences("$prefix-local_model")
            real.deleteSharedPreferences("$prefix-tool_registry_v1")
            root.deleteRecursively()
        }
    }

    fun testPairingHealthDisconnectSafeDispatchAndArtifactsParsing() = runBlocking {
        val real = instrumentation.targetContext
        val prefix = "r6-pc-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        val runHits = AtomicInteger(0)
        val createHits = AtomicInteger(0)
        val pairUsed = AtomicBoolean(false)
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
                        val reqLine = lines.firstOrNull().orEmpty().split(' ')
                        val method = reqLine.getOrNull(0).orEmpty()
                        val path = reqLine.getOrNull(1).orEmpty()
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
                        fun send(status: String, json: String) {
                            val bytes = json.toByteArray(Charsets.UTF_8)
                            val head = "HTTP/1.1 $status\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                            out.write(head.toByteArray(Charsets.US_ASCII))
                            out.write(bytes)
                            out.flush()
                        }
                        when {
                            method == "POST" && path == "/api/pair/claim" -> {
                                if (pairUsed.compareAndSet(false, true)) {
                                    send("200 OK", """{"token":"tok_r6_secret_1234567890abcdef","host":"LENOVO-WIN","coding_runner":"local"}""")
                                } else {
                                    send("401 Unauthorized", """{"error":"配对码已失效"}""")
                                }
                            }
                            headers["authorization"] != "Bearer tok_r6_secret_1234567890abcdef" -> {
                                send("401 Unauthorized", """{"error":"令牌无效"}""")
                            }
                            method == "GET" && path == "/api/health" -> {
                                send("200 OK", """{"status":"ok","host":"LENOVO-WIN","coding_runner":"local","isolation":"per-task git workspace"}""")
                            }
                            method == "POST" && path == "/api/tasks" -> {
                                createHits.incrementAndGet()
                                send("200 OK", """{"id":"task-pc-001","status":"draft"}""")
                            }
                            method == "POST" && path == "/api/tasks/task-pc-001/run" -> {
                                runHits.incrementAndGet()
                                send("200 OK", """{"id":"task-pc-001","status":"running"}""")
                            }
                            method == "GET" && path == "/api/tasks/task-pc-001" -> {
                                send(
                                    "200 OK",
                                    """{"task":{"id":"task-pc-001","status":"completed","final":"已完成 alpha.py 并通过测试。","error":""},"artifacts":{"workspace":"workers/task-pc-001/workspace","tests_passed":true,"changed_files":[{"path":"alpha.py","status":"A","size":36}],"diff":"diff --git a/alpha.py b/alpha.py\n+def compute(): return 42","test_log":"$ python test_alpha.py\n(exit=0, 0.12s)\nPASS_alpha_42"}}""",
                                )
                            }
                            else -> send("404 Not Found", """{"error":"not_found"}""")
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        try {
            val bridge = ComputerBridge(isolated)
            val base = "http://127.0.0.1:$port"

            // 1. Pair with 6-digit code
            val paired = bridge.pairWithCode(base, "654321")
            assertEquals("LENOVO-WIN", paired.host)
            assertEquals("local", paired.codingRunner)
            assertTrue(bridge.hasToken)

            // 2. Health check uses saved Bearer token
            val health = bridge.healthCheck()
            assertEquals("LENOVO-WIN", health.host)
            assertEquals("local", health.codingRunner)

            // 3. First dispatch creates and runs task
            val task = buildJsonObject {
                put("id", "local-t1")
                put("title", "写个计算模块")
                put("prompt", "写 alpha.py 并跑测试")
                put("kind", "coding")
                put("domain", "projects")
            }
            val remote1 = bridge.dispatch(task)
            assertEquals("task-pc-001", remote1)
            assertEquals(1, createHits.get())
            assertEquals(1, runHits.get())

            // 4. Second dispatch after disconnect checks remote status first -> does NOT double-run!
            val remote2 = bridge.dispatch(task)
            assertEquals("task-pc-001", remote2)
            assertEquals(1, createHits.get())
            assertEquals(1, runHits.get())

            // 5. Read parses structured coding artifacts (diff + testLog + changedFiles)
            val detail = bridge.read("local-t1")
            val art = ComputerBridge.parseArtifacts(detail)
            assertNotNull(art)
            assertEquals(true, art!!.testsPassed)
            assertEquals(1, art.changedFiles.size)
            assertEquals("alpha.py", art.changedFiles[0].path)
            assertTrue(art.diff.contains("def compute()"))
            assertTrue(art.testLog.contains("PASS_alpha_42"))
        } finally {
            running.set(false)
            runCatching { server.close() }
            worker.join(1000)
            real.deleteSharedPreferences("$prefix-cowork_connection")
        }
    }
}
