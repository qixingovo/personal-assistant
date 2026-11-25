package ai.pa.android.local

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

internal enum class ToolPermission(val label: String) {
    WEB_SEARCH("联网检索"),
    WEB_FETCH("网页读取"),
}

internal enum class ToolExecutionStatus(val code: String, val label: String) {
    SUCCESS("success", "成功"),
    FAILED("failed", "失败"),
    TIMEOUT("timeout", "超时"),
    CANCELLED("cancelled", "已取消"),
    DENIED("denied", "已关闭"),
}

internal data class ToolDefinition(
    val id: String,
    val title: String,
    val description: String,
    val permission: ToolPermission,
    val defaultTimeoutMs: Long,
    val readOnly: Boolean = true,
)

internal data class ToolSource(
    val title: String,
    val url: String,
    val snippet: String = "",
)

internal data class ToolCallResult(
    val toolId: String,
    val toolTitle: String,
    val status: ToolExecutionStatus,
    val outputText: String,
    val sources: List<ToolSource>,
    val fetchedAt: String,
    val durationMs: Long,
    val error: String = "",
) {
    val ok: Boolean get() = status == ToolExecutionStatus.SUCCESS
}

internal data class ToolAuditRecord(
    val id: String,
    val toolId: String,
    val toolTitle: String,
    val inputSummary: String,
    val status: ToolExecutionStatus,
    val fetchedAt: String,
    val durationMs: Long,
    val sourcesCount: Int,
    val sampleUrls: List<String>,
    val error: String = "",
)

internal data class ToolPermissionsView(
    val webSearchEnabled: Boolean = true,
    val webFetchEnabled: Boolean = true,
)

/**
 * R5.6 declarative registry of phone-callable read-only tools.
 * Every external tool must be registered here with explicit permission and timeout bounds.
 */
internal object ToolRegistry {
    val DEEPSEEK_WEB_SEARCH = ToolDefinition(
        id = "deepseek_web_search",
        title = "DeepSeek 网页检索",
        description = "调用 DeepSeek 官方 /v1/tools/search 检索实时网页，保留来源与抓取时间（只读，复用当前模型 Key）。",
        permission = ToolPermission.WEB_SEARCH,
        defaultTimeoutMs = 20_000L,
        readOnly = true,
    )

    val DEEPSEEK_WEB_FETCH = ToolDefinition(
        id = "deepseek_web_fetch",
        title = "DeepSeek 网页读取",
        description = "调用 DeepSeek 官方 /v1/tools/fetch 读取指定公开网页正文为 Markdown（只读，拦截内网地址）。",
        permission = ToolPermission.WEB_FETCH,
        defaultTimeoutMs = 25_000L,
        readOnly = true,
    )

    fun allDefinitions(): List<ToolDefinition> = listOf(DEEPSEEK_WEB_SEARCH, DEEPSEEK_WEB_FETCH)
}

/** Persistent permission toggles and recent tool execution audit trail (R5.6). */
internal class ToolSettings(context: Context) {
    private val app = context.applicationContext ?: context
    private val prefs = app.getSharedPreferences("tool_registry_v1", Context.MODE_PRIVATE)
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    fun view(): ToolPermissionsView = synchronized(lock) {
        ToolPermissionsView(
            webSearchEnabled = prefs.getBoolean("perm_web_search", true),
            webFetchEnabled = prefs.getBoolean("perm_web_fetch", true),
        )
    }

    fun isAllowed(permission: ToolPermission): Boolean = synchronized(lock) {
        when (permission) {
            ToolPermission.WEB_SEARCH -> prefs.getBoolean("perm_web_search", true)
            ToolPermission.WEB_FETCH -> prefs.getBoolean("perm_web_fetch", true)
        }
    }

    fun setPermission(permission: ToolPermission, enabled: Boolean) = synchronized(lock) {
        val key = when (permission) {
            ToolPermission.WEB_SEARCH -> "perm_web_search"
            ToolPermission.WEB_FETCH -> "perm_web_fetch"
        }
        prefs.edit().putBoolean(key, enabled).commit()
    }

    fun appendRecord(record: ToolAuditRecord) = synchronized(lock) {
        val current = recentRecords(MAX_RECORDS)
        val updated = (listOf(record) + current).take(MAX_RECORDS)
        val arr = JsonArray(updated.map { r ->
            buildJsonObject {
                put("id", r.id)
                put("toolId", r.toolId)
                put("toolTitle", r.toolTitle)
                put("inputSummary", r.inputSummary.take(120))
                put("status", r.status.code)
                put("fetchedAt", r.fetchedAt)
                put("durationMs", r.durationMs)
                put("sourcesCount", r.sourcesCount)
                put("sampleUrls", JsonArray(r.sampleUrls.take(3).map(::JsonPrimitive)))
                put("error", r.error.take(200))
            }
        })
        prefs.edit().putString("audit_records", arr.toString()).commit()
    }

    fun recentRecords(limit: Int = 20): List<ToolAuditRecord> = synchronized(lock) {
        val raw = prefs.getString("audit_records", null).orEmpty()
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return emptyList()
        arr.take(limit).mapNotNull { elem ->
            runCatching {
                val o = elem.jsonObject
                val statusCode = o.str("status")
                val status = ToolExecutionStatus.entries.firstOrNull { it.code == statusCode } ?: ToolExecutionStatus.FAILED
                val urls = (o["sampleUrls"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
                ToolAuditRecord(
                    id = o.str("id"),
                    toolId = o.str("toolId"),
                    toolTitle = o.str("toolTitle"),
                    inputSummary = o.str("inputSummary"),
                    status = status,
                    fetchedAt = o.str("fetchedAt"),
                    durationMs = o["durationMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                    sourcesCount = o["sourcesCount"]?.jsonPrimitive?.intOrNull ?: 0,
                    sampleUrls = urls,
                    error = o.str("error"),
                )
            }.getOrNull()
        }
    }

    fun clearRecords() = synchronized(lock) {
        prefs.edit().remove("audit_records").commit()
    }

    companion object {
        private const val MAX_RECORDS = 20
    }
}

/**
 * Unified guarded tool executor (R5.6):
 * enforces permission toggles, per-tool timeout, coroutine cancellation propagation,
 * and persistent audit logging.
 */
internal class ToolExecutor(
    private val settings: ToolSettings,
    private val clock: () -> ZonedDateTime = { ZonedDateTime.now() },
) {
    private val timestampFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    suspend fun execute(
        definition: ToolDefinition,
        inputSummary: String,
        timeoutMs: Long = definition.defaultTimeoutMs,
        block: suspend () -> Pair<String, List<ToolSource>>,
    ): ToolCallResult {
        val fetchedAt = clock().format(timestampFmt)
        val cleanInput = inputSummary.replace(Regex("[\\r\\n]+"), " ").trim().take(120)
        if (!settings.isAllowed(definition.permission)) {
            val err = "「${definition.title}」已在设置中关闭；如需联网请前往「设置 → 工具与联网权限」开启。"
            record(definition, cleanInput, ToolExecutionStatus.DENIED, fetchedAt, 0L, emptyList(), err)
            return ToolCallResult(definition.id, definition.title, ToolExecutionStatus.DENIED, "", emptyList(), fetchedAt, 0L, err)
        }
        val started = System.nanoTime()
        return try {
            val (output, sources) = withTimeout(timeoutMs) { block() }
            val elapsed = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
            record(definition, cleanInput, ToolExecutionStatus.SUCCESS, fetchedAt, elapsed, sources, "")
            ToolCallResult(definition.id, definition.title, ToolExecutionStatus.SUCCESS, output, sources, fetchedAt, elapsed)
        } catch (e: TimeoutCancellationException) {
            val elapsed = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
            val err = "「${definition.title}」执行超时（>${timeoutMs / 1000}s），已中止请求，未编造联网结果。"
            record(definition, cleanInput, ToolExecutionStatus.TIMEOUT, fetchedAt, elapsed, emptyList(), err)
            ToolCallResult(definition.id, definition.title, ToolExecutionStatus.TIMEOUT, "", emptyList(), fetchedAt, elapsed, err)
        } catch (e: CancellationException) {
            val elapsed = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
            record(definition, cleanInput, ToolExecutionStatus.CANCELLED, fetchedAt, elapsed, emptyList(), "用户取消")
            throw e
        } catch (e: Exception) {
            val elapsed = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
            val err = e.message?.take(200).orEmpty().ifBlank { "工具执行失败" }
            record(definition, cleanInput, ToolExecutionStatus.FAILED, fetchedAt, elapsed, emptyList(), err)
            ToolCallResult(definition.id, definition.title, ToolExecutionStatus.FAILED, "", emptyList(), fetchedAt, elapsed, err)
        }
    }

    private fun record(
        definition: ToolDefinition,
        inputSummary: String,
        status: ToolExecutionStatus,
        fetchedAt: String,
        durationMs: Long,
        sources: List<ToolSource>,
        error: String,
    ) {
        settings.appendRecord(
            ToolAuditRecord(
                id = UUID.randomUUID().toString(),
                toolId = definition.id,
                toolTitle = definition.title,
                inputSummary = inputSummary,
                status = status,
                fetchedAt = fetchedAt,
                durationMs = durationMs,
                sourcesCount = sources.size,
                sampleUrls = sources.map { it.url }.distinct().take(3),
                error = error,
            )
        )
    }
}
