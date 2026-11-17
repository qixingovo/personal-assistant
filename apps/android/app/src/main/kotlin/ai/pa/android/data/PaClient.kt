package ai.pa.android.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 业务错误：信封 success=false 时抛出，带稳定错误码供 UI 映射文案。 */
class PaApiException(
    val code: String,
    override val message: String,
    val httpStatus: Int,
) : Exception(message)

/** 需要重新配对（401）。 */
class PaAuthException(message: String) : Exception(message)

/**
 * 与 pa serve 通信的客户端。
 *
 * 设计要点：
 *  - 所有业务接口走统一信封 {success, code, message, data}
 *  - 除 /api/auth/pair、/api/auth/verify 外都带 Bearer token
 *  - 401 直接抛 PaAuthException，由上层清 token 回配对屏
 *  - SSE 手写解析（按 \n\n 切帧），不引 okhttp-sse 依赖
 */
class PaClient(private val tokenStore: TokenStore) {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        // 聊天流式可能长时间不返回，读超时给足
        .readTimeout(300, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    // ---------------- 底层 ----------------

    private fun url(path: String): String = tokenStore.serverBaseUrl + path

    private fun authedRequest(path: String, body: JsonObject? = null): Request {
        val builder = Request.Builder().url(url(path))
        val token = tokenStore.token
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (body != null) {
            builder.post(body.toString().toRequestBody(jsonMedia))
        } else {
            builder.get()
        }
        return builder.build()
    }

    /** 解信封：取 data 字段的 JsonElement（对象或数组都原样保留），非 2xx 或 success=false 抛异常。 */
    private fun unwrapData(raw: String, httpStatus: Int): JsonElement {
        val root = try {
            Json.parseToJsonElement(raw).jsonObject
        } catch (e: Exception) {
            throw PaApiException("response.invalid_json", "响应不是合法 JSON", httpStatus)
        }
        val success = root["success"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
        val code = root["code"]?.jsonPrimitive?.content ?: "unknown"
        val message = root["message"]?.jsonPrimitive?.content ?: "请求失败"

        if (httpStatus == 401) {
            tokenStore.clear()
            throw PaAuthException(message)
        }
        if (!success) throw PaApiException(code, message, httpStatus)

        return root["data"] ?: JsonNull
    }

    private suspend fun <T> execute(
        request: Request,
        decode: (JsonElement) -> T,
    ): T = withContext(Dispatchers.IO) {
        http.newCall(request).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            decode(unwrapData(raw, resp.code))
        }
    }

    // ---------------- 配对 ----------------

    suspend fun pair(code: String): Pair<String, Long> = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("code", kotlinx.serialization.json.JsonPrimitive(code)) }
        val req = Request.Builder()
            .url(url("/api/auth/verify"))
            .post(body.toString().toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            val data = unwrapData(raw, resp.code).jsonObject
            val token = data["token"]?.jsonPrimitive?.content
                ?: throw PaApiException("pair.malformed", "配对结果不完整", resp.code)
            val expiresAt = data["expiresAt"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            token to expiresAt
        }
    }

    // ---------------- 今日 ----------------

    /**
     * 拉今日批次。server 的 /api/today-pages/v2/batches 返回 BriefBatch[]，
     * data 直接是数组（第一条即今日，历史随后）。
     */
    suspend fun fetchTodayBatches(): List<BriefBatch> {
        return execute(authedRequest("/api/today-pages/v2/batches")) { obj ->
            PaJson.decodeFromJsonElement(
                kotlinx.serialization.builtins.ListSerializer(BriefBatch.serializer()),
                obj,
            )
        }
    }

    // ---------------- 聊天 ----------------

    suspend fun sendMessage(text: String, conversationId: String? = null): SendMessageResponse {
        val payload = buildJsonObject {
            put("text", kotlinx.serialization.json.JsonPrimitive(text))
            if (conversationId != null) {
                put("conversationId", kotlinx.serialization.json.JsonPrimitive(conversationId))
            }
        }
        return execute(authedRequest("/api/chat/send", payload)) { obj ->
            PaJson.decodeFromJsonElement(SendMessageResponse.serializer(), obj)
        }
    }

    /**
     * 订阅聊天 SSE 流。
     * 帧格式：`event: <type>\ndata: <json>\n\n`
     * 未识别的 event 一律忽略（服务端加新事件不炸旧客户端）。
     */
    fun streamChat(conversationId: String, text: String): Flow<ChatStreamEvent> = callbackFlow {
        val payload = buildJsonObject {
            put("conversationId", kotlinx.serialization.json.JsonPrimitive(conversationId))
            put("text", kotlinx.serialization.json.JsonPrimitive(text))
        }
        val req = authedRequest("/api/chat/stream", payload)
            .newBuilder()
            .header("Accept", "text/event-stream")
            .build()

        val call: Call = http.newCall(req)

        val thread = Thread {
            try {
                call.execute().use { resp ->
                    if (resp.code == 401) {
                        tokenStore.clear()
                        trySend(ChatStreamEvent.StreamError("unauthorized", "登录已失效，请重新配对"))
                        close()
                        return@use
                    }
                    val source = resp.body?.source()
                    if (source == null) {
                        trySend(ChatStreamEvent.StreamError("stream.empty", "连接已中断"))
                        close()
                        return@use
                    }
                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        if (line.startsWith("data: ")) {
                            val payloadJson = line.removePrefix("data: ").trim()
                            val evt = parseStreamEvent(payloadJson)
                            if (evt != null) {
                                trySend(evt)
                                if (evt is ChatStreamEvent.Done) {
                                    close()
                                    return@use
                                }
                                if (evt is ChatStreamEvent.StreamError) {
                                    close()
                                    return@use
                                }
                            }
                        }
                    }
                    close()
                }
            } catch (e: IOException) {
                trySend(ChatStreamEvent.StreamError("stream.io", "连接已中断，请重试"))
                close()
            }
        }
        thread.isDaemon = true
        thread.start()

        awaitClose { call.cancel() }
    }

    private fun parseStreamEvent(raw: String): ChatStreamEvent? {
        return runCatching {
            val obj = Json.parseToJsonElement(raw).jsonObject
            val type = obj["type"]?.jsonPrimitive?.content ?: return@runCatching null
            when (type) {
                "textDelta" -> ChatStreamEvent.TextDelta(
                    obj["delta"]?.jsonPrimitive?.content ?: "",
                )
                "toolCall" -> ChatStreamEvent.ToolCallEvent(
                    callId = obj["callId"]?.jsonPrimitive?.content ?: "",
                    capabilityId = obj["capabilityId"]?.jsonPrimitive?.content ?: "",
                    status = obj["status"]?.jsonPrimitive?.content ?: "in_progress",
                    errorCode = obj["errorCode"]?.jsonPrimitive?.content,
                )
                "taskState" -> ChatStreamEvent.TaskStateEvent(
                    taskId = obj["taskId"]?.jsonPrimitive?.content ?: "",
                    state = obj["state"]?.jsonPrimitive?.content ?: "",
                )
                "done" -> ChatStreamEvent.Done
                "error" -> ChatStreamEvent.StreamError(
                    obj["code"]?.jsonPrimitive?.content ?: "error",
                    obj["message"]?.jsonPrimitive?.content ?: "出错了",
                )
                else -> null
            }
        }.getOrNull()
    }

    // ---------------- 记忆 ----------------

    suspend fun fetchMemoryTargets(): List<MemoryTargetSummary> {
        return execute(authedRequest("/api/memory/targets")) { obj ->
            PaJson.decodeFromJsonElement(
                kotlinx.serialization.builtins.ListSerializer(MemoryTargetSummary.serializer()),
                obj,
            )
        }
    }

    suspend fun searchMemory(query: String): List<MemorySearchHit> {
        val path = "/api/memory/search?q=${java.net.URLEncoder.encode(query, "UTF-8")}"
        return execute(authedRequest(path)) { obj ->
            PaJson.decodeFromJsonElement(
                kotlinx.serialization.builtins.ListSerializer(MemorySearchHit.serializer()),
                obj,
            )
        }
    }
}

@kotlinx.serialization.Serializable
data class ConnectorSummary(
    val id: String,
    val name: String,
    val connected: Boolean = false,
    val description: String = "",
)
