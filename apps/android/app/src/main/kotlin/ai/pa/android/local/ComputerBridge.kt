package ai.pa.android.local

import android.content.Context
import ai.pa.android.cowork.CoworkApi
import ai.pa.android.cowork.normalizedServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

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
    val role: String = "",
)

internal data class RemoteTaskEvent(
    val type: String,
    val tool: String = "",
    val status: String = "",
    val arguments: String = "",
    val content: String = "",
    val createdAt: String = "",
)

internal data class RemotePendingApproval(
    val tokenId: String,
    val tool: String,
    val argsSummary: String,
    val reason: String,
    val status: String,
    val expiresAt: String = "",
)

internal data class RemoteTaskProgress(
    val role: String = "implement",
    val pipeline: Boolean = false,
    val scopePaths: List<String> = emptyList(),
    val events: List<RemoteTaskEvent> = emptyList(),
    val pendingApprovals: List<RemotePendingApproval> = emptyList(),
)

internal data class RelayFileItem(
    val id: String,
    val name: String,
    val mime: String,
    val size: Long,
    val sha256: String,
    val sourceHost: String,
    val note: String,
    val createdAt: String,
)

internal data class WeixinMessageRecord(
    val id: String,
    val direction: String,
    val text: String,
    val createdAt: String,
)

internal data class WeixinStatusInfo(
    val cloudSignedIn: Boolean = false,
    val connected: Boolean = false,
    val online: Boolean = false,
    val botId: String = "",
    val ilinkUserId: String = "",
    val llmConfigured: Boolean = false,
    val llmModel: String = "",
    val connectedAt: String = "",
    val lastError: String = "",
    val recentMessages: List<WeixinMessageRecord> = emptyList(),
)

internal data class WeixinQrStartInfo(
    val sessionId: String,
    val qrcodeUrl: String,
    val qrMatrix: List<String>,
    val message: String,
)

internal data class WeixinQrPollInfo(
    val status: String,
    val connected: Boolean,
    val botId: String,
    val message: String,
)

internal data class DesktopConnectorResult(
    val ok: Boolean = false,
    val status: String = "",
    val action: String = "",
    val summary: String = "",
    val data: JsonObject? = null,
    val callId: String = "",
    val tokenId: String = "",
    val reason: String = "",
    val error: String = "",
) {
    val relayFileId: String get() = data?.str("relay_file_id").orEmpty()
}

internal data class RagSearchHit(
    val docId: String = "",
    val sourceType: String = "",
    val sourcePath: String = "",
    val title: String = "",
    val heading: String = "",
    val snippet: String = "",
    val score: Double = 0.0,
    val matchMode: String = "",
)

internal data class RagSearchResponse(
    val ok: Boolean = false,
    val status: String = "",
    val query: String = "",
    val mode: String = "",
    val docCount: Int = 0,
    val chunkCount: Int = 0,
    val hits: List<RagSearchHit> = emptyList(),
    val error: String = "",
)

internal data class OngoingComputerTask(
    val id: String = "",
    val title: String = "",
    val status: String = "",
    val role: String = "implement",
    val pipeline: Boolean = false,
    val eventsCount: Int = 0,
    val latestContent: String = "",
    val latestTool: String = "",
    val pendingApprovals: List<RemotePendingApproval> = emptyList(),
    val updatedAt: String = "",
)

internal data class RemoteTraceEntry(
    val id: String = "",
    val category: String = "",
    val source: String = "",
    val taskId: String = "",
    val taskTitle: String = "",
    val type: String = "",
    val tool: String = "",
    val status: String = "",
    val arguments: String = "",
    val summary: String = "",
    val at: String = "",
    val callId: String = "",
    val tokenId: String = "",
)

internal data class ComputerDebugSnapshot(
    val online: Boolean = false,
    val host: String = "",
    val viaCloud: Boolean = false,
    val ragDocCount: Int = 0,
    val ragChunkCount: Int = 0,
    val ragEmbedMode: String = "",
    val ongoingTasks: List<OngoingComputerTask> = emptyList(),
    val traces: List<RemoteTraceEntry> = emptyList(),
)

internal data class ComputerHealth(
    val host: String,
    val codingRunner: String,
    val isolation: String,
    val online: Boolean = true,
    val viaCloudAccount: Boolean = false,
    val accountUsername: String = "",
    val connectors: Map<String, String> = emptyMap(),
    val allowedRoots: List<String> = emptyList(),
    val ragDocCount: Int = 0,
    val ragChunkCount: Int = 0,
    val ragIndexing: Boolean = false,
    val ragEmbedMode: String = "local-hybrid",
    val ragLastIndexedAt: String = "",
)

/** Optional computer connection. Supports zero-config same-account cloud relay AND LAN fallback. */
internal class ComputerBridge(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("cowork_connection", Context.MODE_PRIVATE)
    private val cloudSettings = CloudBackupSettings(appContext)
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val relayClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    val address get() = prefs.getString("server", "").orEmpty()
    val hasToken get() = prefs.getString("token", "").orEmpty().isNotBlank()

    private fun activeCloudAccount(): CloudBackupConfig? {
        val cfg = runCatching { cloudSettings.load() }.getOrNull() ?: return null
        return cfg.takeIf { it.endpoint.isNotBlank() && it.token.isNotBlank() && it.username.isNotBlank() }
    }

    val isCloudRelayMode: Boolean get() = activeCloudAccount() != null
    val cloudUsername: String get() = runCatching { cloudSettings.view().username }.getOrDefault("")
    val isReady: Boolean get() = isCloudRelayMode || address.isNotBlank()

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
            codingRunner = res.str("coding_runner").ifBlank { "dsh" },
            isolation = "per-task git workspace",
            online = true,
            viaCloudAccount = false,
        )
    }

    private fun parseConnectorSummary(connObj: JsonObject?): Pair<Map<String, String>, List<String>> {
        if (connObj == null) return emptyMap<String, String>() to emptyList()
        val polObj = connObj["policies"] as? JsonObject
        val pol = polObj?.entries?.mapNotNull { (k, v) ->
            (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
        }?.toMap().orEmpty()
        val roots = (connObj["allowed_root_names"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        return pol to roots
    }

    suspend fun healthCheck(): ComputerHealth {
        val cloud = activeCloudAccount()
        if (cloud != null) {
            val res = relayRequest(cloud, "GET", "workbench/status")
            val online = (res["online"] as? JsonPrimitive)?.booleanOrNull ?: false
            val connObj = res["connectors"] as? JsonObject
            val (conns, roots) = parseConnectorSummary(connObj)
            val ragObj = (res["rag"] as? JsonObject) ?: (connObj?.get("rag") as? JsonObject)
            return ComputerHealth(
                host = res.str("host").ifBlank { "未检测到在线电脑" },
                codingRunner = res.str("coding_runner").ifBlank { "dsh" },
                isolation = "同账号云中继（支持 5G）",
                online = online,
                viaCloudAccount = true,
                accountUsername = res.str("username").ifBlank { cloud.username },
                connectors = conns,
                allowedRoots = roots,
                ragDocCount = (ragObj?.get("doc_count") as? JsonPrimitive)?.intOrNull ?: 0,
                ragChunkCount = (ragObj?.get("chunk_count") as? JsonPrimitive)?.intOrNull ?: 0,
                ragIndexing = (ragObj?.get("indexing") as? JsonPrimitive)?.booleanOrNull ?: false,
                ragEmbedMode = ragObj?.str("embed_mode")?.ifBlank { null } ?: "local-hybrid",
                ragLastIndexedAt = ragObj?.str("last_indexed_at").orEmpty(),
            )
        }
        val res = client().get("api", "health")
        val connSt = runCatching { client().get("api", "connectors", "status") }.getOrNull()
        val (conns, roots) = parseConnectorSummary(connSt)
        val ragObj = (connSt?.get("rag") as? JsonObject) ?: runCatching { client().get("api", "rag", "status") }.getOrNull()
        return ComputerHealth(
            host = res.str("host").ifBlank { address },
            codingRunner = res.str("coding_runner").ifBlank { res.str("execution").ifBlank { "unknown" } },
            isolation = res.str("isolation"),
            online = true,
            viaCloudAccount = false,
            connectors = conns,
            allowedRoots = roots,
            ragDocCount = (ragObj?.get("doc_count") as? JsonPrimitive)?.intOrNull ?: 0,
            ragChunkCount = (ragObj?.get("chunk_count") as? JsonPrimitive)?.intOrNull ?: 0,
            ragIndexing = (ragObj?.get("indexing") as? JsonPrimitive)?.booleanOrNull ?: false,
            ragEmbedMode = ragObj?.str("embed_mode")?.ifBlank { null } ?: "local-hybrid",
            ragLastIndexedAt = ragObj?.str("last_indexed_at").orEmpty(),
        )
    }

    suspend fun searchPcKnowledge(query: String, topK: Int = 6, sourceType: String = ""): RagSearchResponse {
        val clean = query.trim()
        require(clean.isNotEmpty()) { "请输入知识库检索问题或关键词" }
        val args = buildJsonObject {
            put("query", clean)
            put("top_k", topK.coerceIn(1, 15))
            if (sourceType.isNotBlank()) put("source_type", sourceType.trim())
        }
        val res = invokeConnector("rag.search", args, timeoutMs = 19_000L)
        if (!res.ok) {
            return RagSearchResponse(
                ok = false,
                status = res.status.ifBlank { "failed" },
                query = clean,
                error = res.error.ifBlank { res.summary }.ifBlank { "电脑知识库检索失败" },
            )
        }
        val data = res.data
        val hits = (data?.get("hits") as? JsonArray)?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            RagSearchHit(
                docId = o.str("doc_id"),
                sourceType = o.str("source_type"),
                sourcePath = o.str("source_path"),
                title = o.str("title").ifBlank { o.str("source_path") },
                heading = o.str("heading"),
                snippet = o.str("snippet"),
                score = (o["score"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
                matchMode = o.str("match_mode"),
            )
        }.orEmpty()
        return RagSearchResponse(
            ok = true,
            status = "completed",
            query = data?.str("query")?.ifBlank { null } ?: clean,
            mode = data?.str("mode")?.ifBlank { null } ?: "local-hybrid",
            docCount = (data?.get("doc_count") as? JsonPrimitive)?.intOrNull ?: 0,
            chunkCount = (data?.get("chunk_count") as? JsonPrimitive)?.intOrNull ?: 0,
            hits = hits,
        )
    }

    suspend fun fetchOngoingAndTraces(): ComputerDebugSnapshot {
        val cloud = activeCloudAccount()
        if (cloud != null) {
            val res = relayRequest(cloud, "GET", "workbench/ongoing")
            val ragObj = res["rag"] as? JsonObject
            val ongoingList = mutableListOf<OngoingComputerTask>()
            val seenIds = mutableSetOf<String>()
            (res["cloud_tasks"] as? JsonArray)?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                val id = o.str("id")
                if (id.isBlank() || !seenIds.add(id)) return@forEach
                val le = o["latestEvent"] as? JsonObject
                val aprs = (o["pendingApprovals"] as? JsonArray)?.mapNotNull { ael ->
                    val ao = ael as? JsonObject ?: return@mapNotNull null
                    val tid = ao.str("tokenId").ifBlank { ao.str("token_id") }
                    if (tid.isBlank()) null else RemotePendingApproval(
                        tokenId = tid,
                        tool = ao.str("tool"),
                        argsSummary = ao.str("argsSummary").ifBlank { ao.str("args_summary") },
                        reason = ao.str("reason"),
                        status = ao.str("status").ifBlank { "pending" },
                        expiresAt = ao.str("expiresAt"),
                    )
                }.orEmpty()
                ongoingList += OngoingComputerTask(
                    id = id,
                    title = o.str("title").ifBlank { id },
                    status = o.str("status"),
                    role = o.str("role").ifBlank { "implement" },
                    pipeline = (o["pipeline"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    eventsCount = (o["eventsCount"] as? JsonPrimitive)?.intOrNull ?: 0,
                    latestContent = le?.str("content").orEmpty(),
                    latestTool = le?.str("tool").orEmpty(),
                    pendingApprovals = aprs,
                    updatedAt = o.str("updatedAt"),
                )
            }
            (res["desktop_ongoing"] as? JsonArray)?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                val id = o.str("id")
                if (id.isBlank() || !seenIds.add(id)) return@forEach
                ongoingList += OngoingComputerTask(
                    id = id,
                    title = o.str("title").ifBlank { id },
                    status = o.str("status"),
                    role = o.str("role").ifBlank { "implement" },
                    pipeline = (o["pipeline"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    updatedAt = o.str("updated_at"),
                )
            }
            val traces = mutableListOf<RemoteTraceEntry>()
            (res["desktop_traces"] as? JsonArray)?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                traces += RemoteTraceEntry(
                    id = o.str("id"),
                    category = o.str("category").ifBlank { "agent_tool" },
                    source = o.str("source"),
                    taskId = o.str("task_id"),
                    taskTitle = o.str("task_title"),
                    type = o.str("type"),
                    tool = o.str("tool"),
                    status = o.str("status"),
                    arguments = o.str("arguments"),
                    summary = o.str("summary"),
                    at = o.str("at"),
                )
            }
            (res["rpc_calls"] as? JsonArray)?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                val apr = o["approval"] as? JsonObject
                val tokenId = apr?.str("tokenId").orEmpty()
                val status = o.str("status")
                traces += RemoteTraceEntry(
                    id = "rpc_${o.str("id")}",
                    category = if (status == "waiting_approval") "approval" else "connector",
                    source = "5G RPC",
                    taskId = "__connectors__",
                    taskTitle = "5G 连接器调用",
                    type = "rpc",
                    tool = o.str("action"),
                    status = status,
                    summary = o.str("summary").ifBlank { o.str("error") }.ifBlank { apr?.str("reason").orEmpty() },
                    at = o.str("updatedAt"),
                    callId = o.str("id"),
                    tokenId = tokenId,
                )
            }
            return ComputerDebugSnapshot(
                online = (res["online"] as? JsonPrimitive)?.booleanOrNull ?: false,
                host = res.str("host"),
                viaCloud = true,
                ragDocCount = (ragObj?.get("doc_count") as? JsonPrimitive)?.intOrNull ?: 0,
                ragChunkCount = (ragObj?.get("chunk_count") as? JsonPrimitive)?.intOrNull ?: 0,
                ragEmbedMode = ragObj?.str("embed_mode")?.ifBlank { null } ?: "local-hybrid",
                ongoingTasks = ongoingList,
                traces = traces.distinctBy { it.id }.sortedByDescending { it.at }.take(60),
            )
        }
        val res = client().get("api", "debug", "stream")
        val ragObj = res["rag"] as? JsonObject
        val approvals = (res["pending_approvals"] as? JsonArray)?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val tid = o.str("token_id")
            if (tid.isBlank()) null else o.str("task_id") to RemotePendingApproval(
                tokenId = tid,
                tool = o.str("tool"),
                argsSummary = o.str("args_summary"),
                reason = o.str("reason"),
                status = "pending",
                expiresAt = o.str("expires_at"),
            )
        }.orEmpty().groupBy({ it.first }, { it.second })
        val ongoingList = (res["ongoing_tasks"] as? JsonArray)?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.str("id")
            if (id.isBlank()) null else OngoingComputerTask(
                id = id,
                title = o.str("title").ifBlank { id },
                status = o.str("status"),
                role = o.str("role").ifBlank { "implement" },
                pipeline = (o["pipeline"] as? JsonPrimitive)?.booleanOrNull ?: false,
                eventsCount = (o["event_count"] as? JsonPrimitive)?.intOrNull ?: 0,
                latestContent = o.str("latest_event"),
                pendingApprovals = approvals[id].orEmpty(),
                updatedAt = o.str("updated_at"),
            )
        }.orEmpty()
        val traces = (res["traces"] as? JsonArray)?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            RemoteTraceEntry(
                id = o.str("id"),
                category = o.str("category"),
                source = o.str("source"),
                taskId = o.str("task_id"),
                taskTitle = o.str("task_title"),
                type = o.str("type"),
                tool = o.str("tool"),
                status = o.str("status"),
                arguments = o.str("arguments"),
                summary = o.str("summary"),
                at = o.str("at"),
            )
        }.orEmpty()
        return ComputerDebugSnapshot(
            online = true,
            host = address,
            viaCloud = false,
            ragDocCount = (ragObj?.get("doc_count") as? JsonPrimitive)?.intOrNull ?: 0,
            ragChunkCount = (ragObj?.get("chunk_count") as? JsonPrimitive)?.intOrNull ?: 0,
            ragEmbedMode = ragObj?.str("embed_mode")?.ifBlank { null } ?: "local-hybrid",
            ongoingTasks = ongoingList,
            traces = traces,
        )
    }

    private fun parseConnectorResult(fallbackAction: String, obj: JsonObject): DesktopConnectorResult {
        val approval = obj["approval"] as? JsonObject
        return DesktopConnectorResult(
            ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull ?: false,
            status = obj.str("status"),
            action = obj.str("action").ifBlank { fallbackAction },
            summary = obj.str("summary"),
            data = obj["data"] as? JsonObject,
            callId = obj.str("id"),
            tokenId = approval?.str("tokenId")?.ifBlank { null } ?: obj.str("token_id"),
            reason = approval?.str("reason")?.ifBlank { null } ?: obj.str("reason"),
            error = obj.str("error"),
        )
    }

    suspend fun invokeConnector(
        action: String,
        args: JsonObject = buildJsonObject {},
        timeoutMs: Long = 18_000L,
    ): DesktopConnectorResult {
        val cloud = activeCloudAccount()
        if (cloud != null) {
            val res = relayRequest(cloud, "POST", "workbench/connectors/invoke", buildJsonObject {
                put("action", action)
                put("args", args)
                put("source", "android")
                put("waitMs", timeoutMs.coerceIn(2_000L, 19_000L))
            })
            val call = res["call"] as? JsonObject ?: error("云中继未返回连接器调用详情")
            return parseConnectorResult(action, call)
        }
        val res = client().post("api", "connectors", "invoke", body = buildJsonObject {
            put("action", action)
            put("args", args)
            put("source", "lan")
            put("non_blocking", true)
        })
        return parseConnectorResult(action, res)
    }

    suspend fun pollConnectorCall(
        callId: String,
        afterApproval: Boolean = false,
        waitMs: Long = 12_000L,
    ): DesktopConnectorResult {
        val cloud = activeCloudAccount() ?: error("尚未登录云账号")
        val suffix = "workbench/connectors/calls/$callId?waitMs=${waitMs.coerceIn(500L, 18_000L)}" +
            if (afterApproval) "&afterApproval=1" else ""
        val res = relayRequest(cloud, "GET", suffix)
        val call = res["call"] as? JsonObject ?: error("未找到连接器调用记录")
        return parseConnectorResult("", call)
    }

    suspend fun resolveConnectorApproval(
        callId: String,
        tokenId: String,
        approve: Boolean,
    ): DesktopConnectorResult {
        val decision = if (approve) "approve" else "deny"
        val cloud = activeCloudAccount()
        if (cloud != null && callId.isNotBlank()) {
            val res = relayRequest(cloud, "POST", "workbench/connectors/calls/$callId/approve", buildJsonObject {
                put("tokenId", tokenId)
                put("decision", decision)
            })
            if (!approve) {
                return DesktopConnectorResult(
                    ok = false,
                    status = "denied",
                    callId = callId,
                    tokenId = tokenId,
                    error = "已在手机拒绝本次连接器请求",
                )
            }
            return pollConnectorCall(callId, afterApproval = true, waitMs = 15_000L)
        }
        val res = client().post("api", "connectors", "approvals", tokenId, body = buildJsonObject {
            put("decision", decision)
        })
        return DesktopConnectorResult(
            ok = approve,
            status = res.str("status"),
            tokenId = tokenId,
            summary = if (approve) "已批准，请重新触发刚才的连接器操作" else "已拒绝",
        )
    }

    suspend fun listCloudCards(): List<InteractiveCard> {
        val cloud = activeCloudAccount()
        val res = if (cloud != null) {
            relayRequest(cloud, "GET", "workbench/cards")
        } else {
            client().get("api", "cards")
        }
        val arr = res["cards"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.str("id")
            val title = o.str("title")
            if (id.isBlank() || title.isBlank()) null
            else InteractiveCard(
                id = id,
                title = title,
                kind = o.str("kind").ifBlank { "a2ui" },
                specJson = (o["spec"] as? JsonObject)?.toString() ?: "{}",
                html = o.str("html"),
                stateJson = (o["state"] as? JsonObject)?.toString() ?: "{}",
                source = o.str("source").ifBlank { "cloud" },
                pinned = (o["pinned"] as? JsonPrimitive)?.booleanOrNull ?: true,
                updatedAt = o.str("updatedAt").ifBlank { o.str("updated_at") },
            )
        }
    }

    suspend fun upsertCloudCard(card: InteractiveCard) {
        val specObj = runCatching { json.parseToJsonElement(card.specJson) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val stateObj = runCatching { json.parseToJsonElement(card.stateJson) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val body = buildJsonObject {
            put("id", card.id)
            put("title", card.title)
            put("kind", card.kind)
            put("spec", specObj)
            put("html", card.html)
            put("state", stateObj)
            put("source", card.source.ifBlank { "android" })
            put("pinned", card.pinned)
            if (card.updatedAt.isNotBlank()) put("updatedAt", card.updatedAt)
        }
        val cloud = activeCloudAccount()
        if (cloud != null) {
            relayRequest(cloud, "POST", "workbench/cards", body)
        } else {
            client().post("api", "cards", body = body)
        }
    }

    suspend fun pushCardEvent(cardId: String, stateJson: String, eventName: String, payloadJson: String = "{}") {
        val stateObj = runCatching { json.parseToJsonElement(stateJson) as? JsonObject }.getOrNull()
        val payloadObj = runCatching { json.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val cloud = activeCloudAccount()
        if (cloud != null) {
            relayRequest(cloud, "POST", "workbench/cards/$cardId/event", buildJsonObject {
                put("eventName", eventName)
                put("payload", payloadObj)
                if (stateObj != null) put("state", stateObj)
                put("source", "android")
            })
        } else {
            client().post("api", "cards", cardId, "event", body = buildJsonObject {
                put("type", if (stateObj != null && eventName == "save_state") "save_state" else "emit")
                put("payload", buildJsonObject {
                    put("event_name", eventName)
                    if (stateObj != null) put("state", stateObj)
                })
                put("source", "android")
            })
        }
    }

    suspend fun deleteCloudCard(cardId: String) {
        val cloud = activeCloudAccount()
        runCatching {
            if (cloud != null) {
                relayRequest(cloud, "POST", "workbench/cards/$cardId/delete", buildJsonObject {})
            } else {
                client().post("api", "cards", cardId, "delete", body = buildJsonObject {})
            }
        }
    }

    private fun client(): CoworkApi {
        require(address.isNotBlank()) { "请先在「设置 → 账号云备份」登录账号，或在底部配置电脑局域网地址" }
        return CoworkApi(address, prefs.getString("token", "").orEmpty())
    }

    private suspend fun relayRequest(cfg: CloudBackupConfig, method: String, relPath: String, body: JsonObject? = null): JsonObject =
        withContext(Dispatchers.IO) {
            val url = cfg.endpoint.trimEnd('/') + "/" + relPath.trimStart('/')
            val builder = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer ${cfg.token}")
            if (method == "POST") {
                builder.post((body ?: buildJsonObject {}).toString().toRequestBody(jsonMedia))
            } else {
                builder.get()
            }
            relayClient.newCall(builder.build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                if (!resp.isSuccessful) {
                    val msg = obj?.str("message")?.ifBlank { null } ?: "云中继请求失败（HTTP ${resp.code}）"
                    error(msg)
                }
                obj ?: error("云中继未返回有效 JSON")
            }
        }

    /** Disconnect-safe idempotent dispatch: uses same-account cloud relay automatically when signed in. */
    suspend fun dispatch(task: JsonObject): String {
        val id = task.str("id")
        val role = task.str("role").ifBlank { "implement" }
        val pipeline = (task["pipeline"] as? JsonPrimitive)?.booleanOrNull ?: false
        val scopes = (task["scope_paths"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val cloud = activeCloudAccount()
        if (cloud != null) {
            val existingRemote = prefs.getString("remote-cloud-$id", null)
            if (existingRemote != null) {
                val cur = runCatching { relayRequest(cloud, "GET", "workbench/tasks/$existingRemote")["task"] as? JsonObject }.getOrNull()
                val status = cur?.str("status").orEmpty()
                if (status in setOf("queued", "running", "cancelling", "completed")) {
                    return existingRemote
                }
            }
            val created = relayRequest(cloud, "POST", "workbench/tasks", buildJsonObject {
                put("title", task.str("title"))
                put("prompt", task.str("prompt"))
                put("kind", task.str("kind"))
                put("domain", task.str("domain"))
                put("role", role)
                put("pipeline", pipeline)
                put("scopePaths", JsonArray(scopes.map(::JsonPrimitive)))
                put("request_id", "phone-cloud-$id")
            })
            val remote = created.str("id").takeIf { it.matches(Regex("[A-Za-z0-9_-]{4,100}")) }
                ?: error("云中继返回的任务编号格式错误")
            check(prefs.edit().putString("remote-cloud-$id", remote).commit()) { "保存云中继任务编号失败" }
            return remote
        }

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
                put("role", role)
                put("pipeline", pipeline)
                put("scope_paths", JsonArray(scopes.map(::JsonPrimitive)))
                put("request_id", "phone-create-$id")
            })
            remote = created.str("id").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,100}")) }
                ?: error("电脑返回的任务编号格式错误")
            check(prefs.edit().putString("remote-$id", remote).commit()) { "保存电脑任务编号失败" }
        }
        api.post("api", "tasks", remote, "run", body = buildJsonObject { put("request_id", "phone-run-$id") })
        return remote
    }

    suspend fun steer(id: String, message: String, mode: String = "queue") {
        val clean = message.trim()
        require(clean.isNotEmpty()) { "纠偏指令不能为空" }
        val cleanMode = if (mode == "interrupt") "interrupt" else "queue"
        val cloudRemote = prefs.getString("remote-cloud-$id", null)
        val cloud = activeCloudAccount()
        if (cloudRemote != null && cloud != null) {
            relayRequest(cloud, "POST", "workbench/tasks/$cloudRemote/steer", buildJsonObject {
                put("message", clean)
                put("mode", cleanMode)
            })
            return
        }
        val remote = prefs.getString("remote-$id", null) ?: error("此任务尚未发送到电脑")
        client().post("api", "tasks", remote, "steer", body = buildJsonObject {
            put("message", clean)
            put("mode", cleanMode)
        })
    }

    suspend fun resolveApproval(id: String, tokenId: String, approve: Boolean) {
        val decision = if (approve) "approve" else "deny"
        val cloudRemote = prefs.getString("remote-cloud-$id", null)
        val cloud = activeCloudAccount()
        if (cloudRemote != null && cloud != null) {
            relayRequest(cloud, "POST", "workbench/tasks/$cloudRemote/approvals/$tokenId", buildJsonObject {
                put("decision", decision)
            })
            return
        }
        val remote = prefs.getString("remote-$id", null) ?: error("此任务尚未发送到电脑")
        client().post("api", "tasks", remote, "approvals", tokenId, body = buildJsonObject {
            put("decision", decision)
        })
    }

    suspend fun read(id: String): JsonObject {
        val cloudRemote = prefs.getString("remote-cloud-$id", null)
        val cloud = activeCloudAccount()
        if (cloudRemote != null && cloud != null) {
            return relayRequest(cloud, "GET", "workbench/tasks/$cloudRemote")
        }
        val remote = prefs.getString("remote-$id", null) ?: error("此任务尚未发送到电脑")
        return client().get("api", "tasks", remote)
    }

    suspend fun cancel(id: String) {
        val cloudRemote = prefs.getString("remote-cloud-$id", null)
        val cloud = activeCloudAccount()
        if (cloudRemote != null && cloud != null) {
            relayRequest(cloud, "POST", "workbench/tasks/$cloudRemote/cancel")
            return
        }
        val remote = prefs.getString("remote-$id", null) ?: return
        client().post("api", "tasks", remote, "cancel")
    }

    fun mapped(id: String) = prefs.contains("remote-cloud-$id") || prefs.contains("remote-$id")

    suspend fun listRelayFiles(): List<RelayFileItem> {
        val cloud = activeCloudAccount() ?: return emptyList()
        val res = relayRequest(cloud, "GET", "workbench/files")
        val arr = res["files"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id")
            val name = obj.str("name")
            if (id.isBlank() || name.isBlank()) null else RelayFileItem(
                id = id,
                name = name,
                mime = obj.str("mime").ifBlank { "application/octet-stream" },
                size = (obj["size"] as? JsonPrimitive)?.longOrNull ?: 0L,
                sha256 = obj.str("sha256"),
                sourceHost = obj.str("sourceHost"),
                note = obj.str("note"),
                createdAt = obj.str("createdAt"),
            )
        }
    }

    suspend fun downloadRelayFile(fileId: String): ByteArray = withContext(Dispatchers.IO) {
        val cloud = activeCloudAccount() ?: error("尚未登录云账号，无法拉取电脑传送的文件")
        val url = cloud.endpoint.trimEnd('/') + "/workbench/files/$fileId"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${cloud.token}")
            .get()
            .build()
        relayClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("下载电脑文件失败（HTTP ${resp.code}）")
            resp.body?.bytes() ?: error("下载的文件内容为空")
        }
    }

    suspend fun deleteRelayFile(fileId: String) = withContext(Dispatchers.IO) {
        val cloud = activeCloudAccount() ?: return@withContext
        val url = cloud.endpoint.trimEnd('/') + "/workbench/files/$fileId"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${cloud.token}")
            .delete()
            .build()
        runCatching { relayClient.newCall(req).execute().close() }
    }

    suspend fun weixinStatus(): WeixinStatusInfo {
        val cloud = activeCloudAccount() ?: return WeixinStatusInfo(cloudSignedIn = false)
        val res = relayRequest(cloud, "GET", "weixin/status")
        val msgs = (res["recentMessages"] as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val text = obj.str("text")
            if (text.isBlank()) null else WeixinMessageRecord(
                id = obj.str("id"),
                direction = obj.str("direction").ifBlank { "in" },
                text = text,
                createdAt = obj.str("createdAt"),
            )
        }.orEmpty()
        return WeixinStatusInfo(
            cloudSignedIn = true,
            connected = (res["connected"] as? JsonPrimitive)?.booleanOrNull ?: false,
            online = (res["online"] as? JsonPrimitive)?.booleanOrNull ?: false,
            botId = res.str("botId"),
            ilinkUserId = res.str("ilinkUserId"),
            llmConfigured = (res["llmConfigured"] as? JsonPrimitive)?.booleanOrNull ?: false,
            llmModel = res.str("llmModel"),
            connectedAt = res.str("connectedAt"),
            lastError = res.str("lastError"),
            recentMessages = msgs,
        )
    }

    suspend fun weixinLoginStart(): WeixinQrStartInfo {
        val cloud = activeCloudAccount() ?: error("请先在「设置 → 账号云备份」登录云账号，再扫码绑定微信 ClawBot")
        val res = relayRequest(cloud, "POST", "weixin/login/start")
        val matrix = (res["qrMatrix"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty()
        val sessionId = res.str("sessionId")
        require(sessionId.isNotBlank() && matrix.isNotEmpty()) { "云端未返回有效的微信绑定二维码" }
        return WeixinQrStartInfo(
            sessionId = sessionId,
            qrcodeUrl = res.str("qrcodeUrl"),
            qrMatrix = matrix,
            message = res.str("message").ifBlank { "请使用微信扫描二维码并确认绑定" },
        )
    }

    suspend fun weixinLoginPoll(sessionId: String, verifyCode: String = ""): WeixinQrPollInfo {
        val cloud = activeCloudAccount() ?: error("尚未登录云账号")
        val res = relayRequest(cloud, "POST", "weixin/login/poll", buildJsonObject {
            put("sessionId", sessionId)
            if (verifyCode.isNotBlank()) put("verifyCode", verifyCode.trim())
        })
        return WeixinQrPollInfo(
            status = res.str("status").ifBlank { "wait" },
            connected = (res["connected"] as? JsonPrimitive)?.booleanOrNull ?: false,
            botId = res.str("botId"),
            message = res.str("message").ifBlank { "等待微信扫码…" },
        )
    }

    suspend fun weixinSyncLlm(endpoint: String, model: String, apiKey: String) {
        val cloud = activeCloudAccount() ?: error("请先登录云账号")
        relayRequest(cloud, "POST", "weixin/llm", buildJsonObject {
            put("endpoint", endpoint.trim())
            put("model", model.trim())
            put("apiKey", apiKey.trim())
        })
    }

    suspend fun weixinDisconnect() {
        val cloud = activeCloudAccount() ?: return
        relayRequest(cloud, "POST", "weixin/disconnect")
    }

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
                role = obj.str("role"),
            )
        }

        fun parseProgress(detail: JsonObject): RemoteTaskProgress {
            val taskObj = detail["task"] as? JsonObject
            val role = taskObj?.str("role")?.ifBlank { null } ?: "implement"
            val pipeline = (taskObj?.get("pipeline") as? JsonPrimitive)?.booleanOrNull ?: false
            val rawScopes = (taskObj?.get("scopePaths") as? JsonArray) ?: (taskObj?.get("scope_paths") as? JsonArray)
            val scopePaths = rawScopes?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

            val rawEvents = (detail["events"] as? JsonArray) ?: (taskObj?.get("events") as? JsonArray)
            val events = rawEvents?.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                RemoteTaskEvent(
                    type = o.str("type").ifBlank { "state" },
                    tool = o.str("tool"),
                    status = o.str("status"),
                    arguments = o.str("arguments"),
                    content = o.str("content"),
                    createdAt = o.str("created_at").ifBlank { o.str("createdAt") },
                )
            }.orEmpty()

            val rawApprovals = (detail["pending_approvals"] as? JsonArray) ?: (taskObj?.get("approvals") as? JsonArray)
            val approvals = rawApprovals?.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val tokenId = o.str("token_id").ifBlank { o.str("tokenId") }
                if (tokenId.isBlank()) return@mapNotNull null
                RemotePendingApproval(
                    tokenId = tokenId,
                    tool = o.str("tool"),
                    argsSummary = o.str("args_summary").ifBlank { o.str("argsSummary") },
                    reason = o.str("reason"),
                    status = o.str("status").ifBlank { "pending" },
                    expiresAt = o.str("expires_at").ifBlank { o.str("expiresAt") },
                )
            }.orEmpty()

            return RemoteTaskProgress(
                role = role,
                pipeline = pipeline,
                scopePaths = scopePaths,
                events = events,
                pendingApprovals = approvals,
            )
        }
    }
}
