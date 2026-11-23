package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread

@Suppress("DEPRECATION")
class SchedulePlanTest : InstrumentationTestCase() {
    fun testCodecAcceptsOptionalSchedulesAndValidatesShape() {
        val legacy = """{"reply":"你好","tasks":[],"memory":[],"todos":[]}"""
        assertTrue(ChatPlanCodec.decode(legacy).schedules.isEmpty())

        val withSchedule = """{"reply":"已为你记下周期计划。","tasks":[],"memory":[],"todos":[],"schedules":[{"title":"每日复习","schedule":"每天上午 9:00","prompt":"整理今日 Python 复习要点","domain":"learning"}]}"""
        val decoded = ChatPlanCodec.decode(withSchedule)
        assertEquals(1, decoded.schedules.size)
        assertEquals("每日复习", decoded.schedules.single().title)
        assertEquals("每天上午 9:00", decoded.schedules.single().schedule)
        assertEquals("learning", decoded.schedules.single().domain)

        try {
            ChatPlanCodec.decode("""{"reply":"x","tasks":[],"memory":[],"todos":[],"schedules":"bad"}""")
            fail("Non-array schedules must fail MODEL_FORMAT")
        } catch (e: IllegalArgumentException) {
            assertEquals("MODEL_FORMAT", e.message)
        }
    }

    fun testMainChatCreatesScheduleDraftWithClockBadgeAndBackupRoundTrip() = runBlocking {
        val app = instrumentation.targetContext
        val root = File(app.cacheDir, "schedule-plan-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("${root.name}-$name", mode)
        }
        val responseJson = buildJsonObject {
            put("reply", "好的，我把这项每日复习要求整理成了定时任务草稿。")
            put("tasks", JsonArray(emptyList()))
            put("memory", JsonArray(emptyList()))
            put("todos", JsonArray(emptyList()))
            put("schedules", JsonArray(listOf(buildJsonObject {
                put("title", "每日 Python 复习")
                put("schedule", "每天上午 9:00")
                put("prompt", "整理昨天练习中的错题并生成今日 3 个小练习。")
                put("domain", "learning")
            })))
        }.toString()

        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 15000
            val worker = thread(isDaemon = true) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().buffered()
                    fun line(): String = buildString {
                        while (true) {
                            val b = input.read(); check(b >= 0)
                            if (b == 10) break
                            if (b != 13) append(b.toChar())
                        }
                    }
                    check(line().startsWith("POST /v1/chat/completions"))
                    var length = 0
                    while (true) {
                        val h = line()
                        if (h.isEmpty()) break
                        if (h.startsWith("Content-Length:", true)) length = h.substringAfter(':').trim().toInt()
                    }
                    repeat(length) { check(input.read() >= 0) }
                    val body = buildJsonObject {
                        put("choices", JsonArray(listOf(buildJsonObject {
                            put("finish_reason", "stop")
                            put("message", buildJsonObject { put("content", responseJson) })
                        })))
                    }.toString().encodeToByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n\r\n".encodeToByteArray())
                        write(body); flush()
                    }
                }
            }
            val store = LocalStore(context)
            val settings = ModelSettings(context).apply {
                save("http://127.0.0.1:${server.localPort}/v1", "fixture", "fixture-key", false)
            }
            val runtime = LocalRuntime(context, store, settings)
            try {
                runtime.send("请帮我建一个定时任务，每天上午 9:00 整理昨天 Python 练习中的错题。")
                withTimeout(10000) {
                    while (runtime.isChatBusy() || store.snapshot().str("chatStatus") == "running") delay(25)
                }
                val snap = store.snapshot()
                assertEquals("idle", snap.str("chatStatus"))
                val schedules = snap.rows("schedules")
                assertEquals(1, schedules.size)
                assertEquals("每日 Python 复习", schedules.single().str("title"))
                assertEquals("每天上午 9:00", schedules.single().str("schedule"))
                assertEquals("draft", schedules.single().str("status"))

                val items = projectChatDisplayItems(snap.rows("events"), snap.rows("tasks"))
                assertEquals(2, items.size)
                val replyItem = items[1]
                assertEquals(listOf(ChatBadgeCategory.SCHEDULE), replyItem.attachedGroups.map { it.category })
                val notice = replyItem.attachedGroups.single().operations.single().notice
                assertEquals("每日 Python 复习", notice.displayTitle)
                assertEquals("草稿 · 待开启", notice.statusBadge)
                assertTrue(notice.detail.contains("每天上午 9:00"))
                assertTrue(notice.detail.contains("工作 → 定时"))

                // Backup archive accepts state containing schedules cleanly.
                val zipBytes = ByteArrayOutputStream().also {
                    BackupArchive.write(it, store.exportFiles(), "0.5.24")
                }.toByteArray()
                val preview = BackupArchive.preview(zipBytes.inputStream())
                assertEquals(0, preview.planInspection?.blockedPending)

                // Delete removes schedule cleanly.
                store.deleteSchedule(schedules.single().str("id"))
                assertTrue(store.snapshot().rows("schedules").isEmpty())
                worker.join(1000)
            } finally {
                runtime.close()
                context.getSharedPreferences("local_model", Context.MODE_PRIVATE).edit().clear().commit()
                root.deleteRecursively()
            }
        }
    }
}
