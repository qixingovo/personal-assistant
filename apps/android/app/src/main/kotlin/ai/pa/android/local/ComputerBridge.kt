package ai.pa.android.local

import android.content.Context
import ai.pa.android.cowork.CoworkApi
import ai.pa.android.cowork.normalizedServer
import kotlinx.serialization.json.*

/** Optional computer connection. Never required by local files, todos, chat or cloud workers. */
internal class ComputerBridge(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("cowork_connection", Context.MODE_PRIVATE)
    val address get() = prefs.getString("server", "").orEmpty()
    val hasToken get() = prefs.getString("token", "").orEmpty().isNotBlank()
    fun save(server: String, newToken: String, clear: Boolean) {
        val normalized = normalizedServer(server)
        require(newToken.none { it.isISOControl() }) { "连接令牌格式错误" }
        require(normalized == address || !hasToken || newToken.isNotBlank() || clear) { "更换电脑时请更新或清除旧令牌" }
        val key = if(clear) "" else newToken.ifBlank { prefs.getString("token", "").orEmpty() }
        // Store only computer token in Android private preferences, same as legacy v0.2; never export it.
        check(prefs.edit().putString("server", normalized).putString("token", key).commit()) { "保存电脑连接失败" }
    }
    private fun client(): CoworkApi {
        require(address.isNotBlank()) { "先填写可选电脑地址" }
        return CoworkApi(address, prefs.getString("token", "").orEmpty())
    }
    suspend fun dispatch(task: JsonObject): String {
        val id = task.str("id"); val api = client()
        var remote = prefs.getString("remote-$id", null)
        if(remote == null) {
            val created = api.post("api", "tasks", body = buildJsonObject {
                put("title", task.str("title")); put("prompt", task.str("prompt")); put("kind", task.str("kind")); put("domain", task.str("domain")); put("request_id", "phone-create-$id")
            })
            remote = created.str("id").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,100}")) } ?: error("电脑返回的任务编号格式错误")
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
}
