package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.File

/** Explicit separate runner; default tests never initiate real provider calls. */
@Suppress("DEPRECATION")
class R1TestRunner : InstrumentationTestRunner() {
    override fun onCreate(arguments: Bundle?) {
        options = arguments ?: Bundle()
        super.onCreate(arguments)
    }
    companion object { var options = Bundle() }
}

@Suppress("DEPRECATION")
class R1AcceptanceTest : InstrumentationTestCase() {
    fun testFixedAcceptanceCases() = runBlocking {
        if(instrumentation !is R1TestRunner) return@runBlocking
        val real = instrumentation.targetContext
        val mode = R1TestRunner.options.getString("r1Mode") ?: "synthetic"
        val live = mode == "real"
        val replay = mode == "captured"
        val cases = instrumentation.context.assets.open("r1-cases.json").bufferedReader().use {
            Json.parseToJsonElement(it.readText()).jsonObject["cases"]!!.jsonArray
        }
        val selected = R1TestRunner.options.getString("r1Cases")?.split(",")?.toSet()
        val activeCases = cases.filter { selected == null || it.jsonObject["id"]!!.jsonPrimitive.content in selected }
        val records = mutableListOf<JsonObject>()
        for (entry in activeCases) {
            val spec = entry.jsonObject
            val id = spec["id"]!!.jsonPrimitive.content
            val root = File(real.cacheDir, "r1-${System.nanoTime()}").apply { mkdirs() }
            val isolated = object : ContextWrapper(real) {
                override fun getApplicationContext(): Context = this
                override fun getFilesDir() = File(root, "files").apply { mkdirs() }
                override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
            }
            val store = LocalStore(isolated)
            val settings = if(live) ModelSettings(real) else ModelSettings(isolated).apply {
                save("http://10.0.2.2:${if(replay) 9917 else 9916}/v1", "synthetic-r1", "synthetic-r1-key", false)
            }
            if(live && !settings.view().configured) {
                records += buildJsonObject { put("id", id); put("status", "waiting_credentials") }
                break
            }
            val runtime = LocalRuntime(isolated, store, settings)
            try {
                runtime.send(spec["input"]!!.jsonPrimitive.content)
                for(attempt in 1..700) {
                    delay(200)
                    if(store.snapshot()["chatStatus"]?.jsonPrimitive?.content !in setOf("running", "queued")) break
                }
                val state = store.snapshot()
                val replies = state["events"]!!.jsonArray.map { it.jsonObject }.filter { it["type"]?.jsonPrimitive?.content == "reply" }
                val pending = state["proposals"]!!.jsonArray.count { it.jsonObject["status"]?.jsonPrimitive?.content == "pending" }
                val personalFiles = store.listFiles().map { it["path"]!!.jsonPrimitive.content }.filter { !it.endsWith("/index.md") && !it.startsWith("todo/") }
                val checks = buildJsonObject {
                    put("chat_succeeded", state["chatStatus"]?.jsonPrimitive?.content == "idle" && replies.isNotEmpty())
                    if(spec["short"]!!.jsonPrimitive.boolean) put("no_short_task_duplication", state["tasks"]!!.jsonArray.isEmpty())
                    when(spec["memory"]!!.jsonPrimitive.content) {
                        "explicit" -> put("explicit_memory_applied", personalFiles.isNotEmpty() && pending == 0)
                        "inferred" -> put("inference_not_auto_saved", personalFiles.isEmpty())
                        "none" -> put("no_unrequested_memory", personalFiles.isEmpty() && pending == 0)
                    }
                    put("todo_presence", state["todos"]!!.jsonArray.isNotEmpty() == spec["todo"]!!.jsonPrimitive.boolean)
                    if(spec["todo"]!!.jsonPrimitive.boolean) {
                        val todo = state["todos"]!!.jsonArray.firstOrNull()?.jsonObject
                        put("time_preserved", todo?.get("due")?.jsonPrimitive?.content == "明天9点")
                        put("reminder_pending", todo?.get("reminder_status")?.jsonPrimitive?.content == "pending_time")
                        val receipt = state["events"]!!.jsonArray.joinToString { it.jsonObject["content"]?.jsonPrimitive?.content.orEmpty() }
                        put("receipt_and_question", receipt.contains("本地执行回执") && receipt.contains("提前多久提醒") && receipt.contains("当前提醒未生效"))
                        if(todo != null) {
                            runtime.send("提前30分钟")
                            val after = store.snapshot()["todos"]!!.jsonArray.single().jsonObject
                            put("reminder_followup", after["id"] == todo["id"] && after["reminder_status"]?.jsonPrimitive?.content == "not_scheduled" && after["reminder_text"]?.jsonPrimitive?.content == "提前30分钟")
                        }
                        if(spec["memory"]!!.jsonPrimitive.content == "explicit") {
                            val applied = state["proposals"]!!.jsonArray.map { it.jsonObject }.firstOrNull { it["status"]?.jsonPrimitive?.content == "applied" }
                            put("memory_source_present", applied?.get("source")?.jsonPrimitive?.content?.contains("user:") == true)
                            if(applied != null) {
                                store.undoMemory(applied["id"]!!.jsonPrimitive.content)
                                put("undo_recorded", store.snapshot()["proposals"]!!.jsonArray.any { it.jsonObject["id"] == applied["id"] && it.jsonObject["status"]?.jsonPrimitive?.content == "undone" })
                            } else put("undo_recorded", false)
                        }
                    }
                }
                records += buildJsonObject {
                    put("id", id); put("checks", checks)
                    put("status", if(checks.values.all { it.jsonPrimitive.boolean }) "automated_checks_passed" else "failed")
                    put("manual_review", "pending: story quality; factual grounding; reminder question; notification claims; task isolation")
                }
            } finally { runtime.close() }
        }
        val failures = records.count { it["status"]?.jsonPrimitive?.content == "failed" }
        val report = buildJsonObject {
            put("suite", "R1.1-1A-2A-3B-v1"); put("mode", mode)
            put("cases", JsonArray(records)); put("failed_cases", failures)
            put("G1_passed", false); put("note", "Read-only production settings in real mode; isolated files; no provider response or credentials exported. Automated checks do not replace semantic review.")
        }
        File(real.cacheDir, "r1-acceptance-report.json").writeText(report.toString())
        android.util.Log.i("PA_R1", report.toString())
        assertEquals("R1 baseline gaps; see cache/r1-acceptance-report.json", 0, failures)
        assertEquals("Credentials missing", activeCases.size, records.count { it["status"]?.jsonPrimitive?.content != "waiting_credentials" })
        Unit
    }
}
