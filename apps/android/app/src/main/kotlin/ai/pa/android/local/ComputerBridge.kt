package ai.pa.android.local

import android.content.Context
import ai.pa.android.cowork.CoworkApi
import ai.pa.android.cowork.normalizedServer
import kotlinx.serialization.json.*

internal data class CodingChangedFile(
    val path: String,
    val status: String,
    val size: Long,
)

internal data class CodingArtifacts(
    val workspace: String,
    val changedFiles: List<CodingChangedFile>,
    val testsPassed: Boolean?,
    val diff: String,
    val testLog: String,
)

internal data class ComputerHealth(
    val host: String,
    val codingRunner: String,
    val isolation: String,
)

/** Optional computer connection. Never required by local files, todos, chat or cloud workers. */
internal class ComputerBridge(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("cowork_connection", Context.MODE_PRIVATE)
    val address get() = prefs.getString("server", "").orEmpty()
    val hasToken get() = prefs.getString("token", "").orEmpty().isNotBlank()

    fun save(server: String, newToken: String, clear: Boolean) {
        val normalized = normalizedServer(server)
        require(newToken.none { it.isISOControl() }) { "连接令牌格式错误" }
        require(normalized == address || !hasToken || newToken.isNotBlank() || clear) { "更换电脑时请更新或清除旧令牌" }
        val key = if (clear) "" else newToken.ifBlank { prefs.getString("token", "").orEmpty() }
        // Store only computer token in Android private preferences, same as legacy v0.2; never export it.
        check(prefs.edit().putString("server", normalized).putString("token", key).commit()) { "保存电脑连接失败" }
    }

    suspend fun pairWithCode(server: String, code: String): ComputerHealth {
        val normalized = normalizedServer(server)
        val cleanCode = code.trim()
        require(cleanCode.matches(Regex("\\d{6}"))) { "请输入电脑端显示的 6 位数字配对码" }
        val res = CoworkApi(normalized, "").post("api", "pair", "claim", body = buildJsonObject {
            put("code", cleanCode)
        })
        val token = res.str("token").trim()
        require(token.length >= 16) { "电脑未返回有效连接令牌" }
        check(prefs.edit().putString("server", normalized).putString("token", token).commit()) { "保存配对令牌失败" }
        return ComputerHealth(
            host = res.str("host").ifBlank { normalized },
            codingRunner = res.str("coding_runner").ifBlank { "local" },
            isolation = "per-task git workspace",
        )
    }

    suspend fun healthCheck(): ComputerHealth {
        val res = client().get("api", "health")
        return ComputerHealth(
            host = res.str("host").ifBlank { address },
            codingRunner = res.str("coding_runner").ifBlank { res.str("execution").ifBlank { "unknown" } },
            isolation = res.str("isolation"),
        )
    }

    private fun client(): CoworkApi {
        require(address.isNotBlank()) { "先填写可选电脑地址" }
        return CoworkApi(address, prefs.getString("token", "").orEmpty())
    }

    /** Disconnect-safe idempotent dispatch: checks existing remote status before triggering /run. */
    suspend fun dispatch(task: JsonObject): String {
        val id = task.str("id")
        val api = client()
        var remote = prefs.getString("remote-$id", null)
        if (remote != null) {
            val existing = runCatching { api.get("api", "tasks", remote)["task"] as? JsonObject }.getOrNull()
            val status = existing?.str("status").orEmpty()
            if (status in setOf("queued", "running", "cancelling", "completed", "needs_review")) {
                return remote
            }
        } else {
            val created = api.post("api", "tasks", body = buildJsonObject {
                put("title", task.str("title"))
                put("prompt", task.str("prompt"))
                put("kind", task.str("kind"))
                put("domain", task.str("domain"))
                put("request_id", "phone-create-$id")
            })
            remote = created.str("id").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,100}")) }
                ?: error("电脑返回的任务编号格式错误")
            check(prefs.edit().putString("remote-$id", remote).commit()) { "保存电脑任务编号失败" }
        }
        api.post("api", "tasks", remote, "run", body = buildJsonObject { put("request_id", "phone-run-$id") })
        return remote
    }

    suspend fun read(id: String): JsonObject {
        val remote = prefs.getString("remote-$id", null) ?: error("此任务尚未发送到电脑")
        return client().get("api", "tasks", remote)
    }

    suspend fun cancel(id: String) {
        val remote = prefs.getString("remote-$id", null) ?: return
        client().post("api", "tasks", remote, "cancel")
    }

    fun mapped(id: String) = prefs.contains("remote-$id")

    companion object {
        fun parseArtifacts(detail: JsonObject): CodingArtifacts? {
            val obj = detail["artifacts"] as? JsonObject ?: return null
            val files = (obj["changed_files"] as? JsonArray)?.mapNotNull { el ->
                val item = el as? JsonObject ?: return@mapNotNull null
                val path = item.str("path")
                if (path.isBlank()) null else CodingChangedFile(
                    path = path,
                    status = item.str("status").ifBlank { "M" },
                    size = (item["size"] as? JsonPrimitive)?.longOrNull ?: 0L,
                )
            }.orEmpty()
            val passed = (obj["tests_passed"] as? JsonPrimitive)?.booleanOrNull
            return CodingArtifacts(
                workspace = obj.str("workspace"),
                changedFiles = files,
                testsPassed = passed,
                diff = obj.str("diff"),
                testLog = obj.str("test_log"),
            )
        }
    }
}
