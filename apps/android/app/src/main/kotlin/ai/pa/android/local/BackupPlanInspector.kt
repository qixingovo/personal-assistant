package ai.pa.android.local

import kotlinx.serialization.json.*
import java.security.MessageDigest

internal data class BackupPlanIssue(val operation: String, val pending: Boolean, val problems: List<String>)
internal data class BackupPlanInspection(val pending: Int, val inspected: Int, val issues: List<BackupPlanIssue>) {
    val blockedPending: Int get() = issues.count { it.pending && it.problems.isNotEmpty() }
}

/** Diagnostic only: never commit a plan, read settings or schedule a task. */
internal object BackupPlanInspector {
    fun inspect(state: JsonObject, checkpoint: () -> Unit = {}): BackupPlanInspection {
        val plans = state["chatPlans"]!!.jsonArray.map { it.jsonObject }
        val users = state["events"]!!.jsonArray.map { it.jsonObject }.filter { it["type"] == JsonPrimitive("user") }
        val issues = mutableListOf<BackupPlanIssue>()
        for(plan in plans) {
            checkpoint()
            val operation = plan["operation_id"]!!.jsonPrimitive.content
            val pending = plan["status"] == JsonPrimitive("pending")
            val problems = mutableListOf<String>()
            val user = users.singleOrNull { it["id"] == JsonPrimitive(operation) }
            if(user == null) problems += "原用户消息引用缺失；当前运行时按用户消息编号寻找计划。"
            if(pending && user != null && users.lastOrNull() != user) problems += "待处理计划不属于最新用户消息；当前重试入口不会选择它。"
            val payload = plan["payload"]!!.jsonObject
            val response = (payload["response"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if(response == null) problems += "缺少字符串 response。" else {
                if(response.toByteArray(Charsets.UTF_8).size > 1024 * 1024) problems += "response 超出预检预算。" else try {
                    BackupArchive.checkJsonBudget(response)
                    val decoded = ChatPlanCodec.decode(response)
                    if(decoded.issues.isNotEmpty()) problems += "运行时解析会跳过部分操作：${decoded.issues.distinct().joinToString(" ")}"
                } catch(e: java.util.concurrent.CancellationException) { throw e }
                catch(e: BackupArchive.Invalid) {
                    problems += if(e.reason == "limit") "response 超出预检预算，未完成解码检查。" else "response 未通过当前运行时完整计划格式解析。"
                }
                catch(_: Exception) { problems += "response 未通过当前运行时完整计划格式解析。" }
            }
            val documents = payload["documents"] as? JsonObject
            if(documents == null) problems += "缺少 documents 快照对象。" else {
                var badDocuments = 0
                for((path, element) in documents) {
                    checkpoint()
                    val doc = element as? JsonObject
                    val content = (doc?.get("content") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    val revision = (doc?.get("revision") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    val bytes = content?.toByteArray(Charsets.UTF_8)
                    if(!ChatPlanCodec.validMemoryPath(path) || doc?.get("path") != JsonPrimitive(path) || bytes == null ||
                        bytes.size > 256 * 1024 || String(bytes, Charsets.UTF_8) != content || revision != "sha256-${hash(bytes)}") badDocuments++
                }
                if(badDocuments > 0) problems += "${badDocuments} 份文档快照的路径、内容或修订哈希不一致。"
            }
            if(problems.isNotEmpty()) issues += BackupPlanIssue(operation, pending, problems)
        }
        return BackupPlanInspection(plans.count { it["status"] == JsonPrimitive("pending") }, plans.size, issues)
    }
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
