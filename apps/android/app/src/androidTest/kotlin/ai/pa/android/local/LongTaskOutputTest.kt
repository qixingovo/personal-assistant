package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

@Suppress("DEPRECATION")
class LongTaskOutputTest : InstrumentationTestCase() {
    fun testFourWeekTaskTruncationThenSameTaskRetryPublishesOnlyFullResult() = runBlocking {
        val app = instrumentation.targetContext
        val root = File(app.cacheDir, "long-task-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences("${root.name}-$name", mode)
        }
        val seed = "请创建一个独立任务，做一份零基础 Python 四周学习计划。列出每天的练习、每周的小项目和自查清单，做完后在聊天里告诉我。"
        val result = (1..4).joinToString("\n\n") { week ->
            "## 第 $week 周\n" + (1..7).joinToString("\n") { day -> "- 第 $day 天：编写练习脚本，记录输入输出。" } + "\n小项目：习题脚本\n自查：独立运行。"
        } + "\n交付结束"
        val requests = AtomicInteger()
        val workerError = AtomicReference<Throwable>()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 20000
            val worker = thread(isDaemon = true) {
                try {
                    repeat(2) { index ->
                        server.accept().use { socket ->
                            socket.soTimeout = 5000
                            requests.incrementAndGet()
                            val input = socket.getInputStream().buffered()
                            fun line(): String = buildString { while(true) { val b = input.read(); check(b >= 0); if(b == 10) break; if(b != 13) append(b.toChar()) } }
                            check(line().startsWith("POST /v1/chat/completions"))
                            val length = generateSequence { line().takeIf(String::isNotEmpty) }
                                .firstOrNull { it.startsWith("Content-Length:", true) }!!.substringAfter(':').trim().toInt()
                            while(line().isNotEmpty()) { /* finish headers */ }
                            val bytes = ByteArray(length) { input.read().also { check(it >= 0) }.toByte() }
                            val payload = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                            check(payload["max_tokens"]?.jsonPrimitive?.int == 16384)
                            check(!payload.containsKey("response_format"))
                            check(payload["messages"]!!.jsonArray.last().jsonObject.str("content").contains(seed))
                            val body = buildJsonObject {
                                put("choices", JsonArray(listOf(buildJsonObject {
                                    put("finish_reason", if(index == 0) "length" else "stop")
                                    put("message", buildJsonObject { put("content", if(index == 0) "INCOMPLETE_PART" else result) })
                                })))
                            }.toString().encodeToByteArray()
                            socket.getOutputStream().apply {
                                write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n\r\n".encodeToByteArray())
                                write(body); flush()
                            }
                        }
                    }
                } catch(e: Exception) { workerError.set(e) }
            }
            val store = LocalStore(context)
            val settings = ModelSettings(context).apply { save("http://127.0.0.1:${server.localPort}/v1", "fixture", "fixture-only", false) }
            val runtime = LocalRuntime(context, store, settings)
            try {
                val id = store.createTask("零基础 Python 四周学习计划", seed, "coding", "learning", "waiting_computer")
                fun saved() = store.snapshot().rows("tasks").single().also { assertEquals(id, it.str("id")) }
                suspend fun await(status: String): JsonObject = withTimeout(10000) {
                    while(runtime.isTaskBusy(id)) delay(25)
                    saved().also { assertEquals(workerError.get()?.toString(), status, it.str("status")) }
                }
                runtime.runTask(id)
                val failed = await("failed")
                assertTrue(failed.str("error").contains("16384"))
                assertTrue(failed.str("result").isBlank())
                assertFalse(store.snapshot().toString().contains("INCOMPLETE_PART"))
                assertEquals(1, requests.get())
                runtime.runTask(id)
                assertEquals(result, await("completed").str("result"))
                assertEquals(result, LocalStore(context).snapshot().rows("tasks").single().str("result"))
                assertEquals(2, requests.get())
                assertEquals(1, store.snapshot().rows("events").count { it.str("content").contains("已完成：") })
                worker.join(1000)
                assertNull(workerError.get())
            } finally {
                runtime.close()
                context.getSharedPreferences("local_model", Context.MODE_PRIVATE).edit().clear().commit()
                root.deleteRecursively()
            }
        }
    }

    fun testOnlyIndependentTextTaskGetsHigherBudget() {
        val config = ModelConfig()
        for(json in listOf(false, true)) for(task in listOf(false, true)) {
            val payload = cloudRequestPayload(config, emptyList(), json, task)
            assertEquals(if(task && !json) 8192 else 4096, payload["max_tokens"]!!.jsonPrimitive.int)
        }
    }

    fun testExtendedWorkTaskBudgetAndDeepSeekChatCeilingClamp() {
        val generic = ModelConfig(endpoint = "https://gateway.example.test/v1", model = "custom-long-model")
        val deepSeekChat = ModelConfig(endpoint = "https://api.deepseek.com/v1", model = "deepseek-chat")
        val deepSeekReasoner = ModelConfig(endpoint = "https://api.deepseek.com/v1", model = "deepseek-reasoner")

        assertEquals(4096, cloudRequestPayload(generic, emptyList(), jsonObject = true, taskOutput = true, extendedTaskBudget = true)["max_tokens"]!!.jsonPrimitive.int)
        assertEquals(16384, cloudRequestPayload(generic, emptyList(), jsonObject = false, taskOutput = true, extendedTaskBudget = true)["max_tokens"]!!.jsonPrimitive.int)
        assertEquals(8192, cloudRequestPayload(deepSeekChat, emptyList(), jsonObject = false, taskOutput = true, extendedTaskBudget = true)["max_tokens"]!!.jsonPrimitive.int)
        assertEquals(16384, cloudRequestPayload(deepSeekReasoner, emptyList(), jsonObject = false, taskOutput = true, extendedTaskBudget = true)["max_tokens"]!!.jsonPrimitive.int)
        assertTrue(TaskRouting.needsExtendedBudget("零基础 Python 四周学习计划", "请给出每周练习与自查清单"))
        assertFalse(TaskRouting.needsExtendedBudget("晚饭想法", "给三个快手菜名"))
    }
}
