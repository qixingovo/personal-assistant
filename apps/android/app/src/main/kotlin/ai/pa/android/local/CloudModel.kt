package ai.pa.android.local

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun cloudOutputBudget(
    config: ModelConfig,
    jsonObject: Boolean,
    taskOutput: Boolean,
    extendedTaskBudget: Boolean = false,
): Int {
    if (!taskOutput || jsonObject) return 4096
    if (!extendedTaskBudget) return 8192
    val url = config.endpoint.toHttpUrlOrNull()
    val officialDeepSeek = url?.scheme == "https" && url.host == "api.deepseek.com" && url.port == 443
    // Official DeepSeek deepseek-chat enforces an 8192 output ceiling; avoid predictable HTTP 400.
    return if (officialDeepSeek && config.model == "deepseek-chat") 8192 else 16384
}

/** Pure request policy; vendor parameters stay limited to the verified official origin and models. */
internal fun cloudRequestPayload(
    config: ModelConfig,
    messages: List<CloudModel.Message>,
    jsonObject: Boolean,
    taskOutput: Boolean = false,
    extendedTaskBudget: Boolean = false,
): JsonObject {
    val url = config.endpoint.toHttpUrlOrNull()
    val disableThinking = url?.scheme == "https" && url.host == "api.deepseek.com" && url.port == 443 &&
        config.model in setOf("deepseek-flash", "deepseek-v4-pro")
    return buildJsonObject {
        put("model", config.model)
        put("messages", JsonArray(messages.map { message ->
            buildJsonObject {
                put("role", message.role)
                if(message.images.isEmpty()) {
                    put("content", message.content)
                } else {
                    put("content", JsonArray(
                        listOf(buildJsonObject { put("type", "text"); put("text", message.content) }) +
                            message.images.map { image ->
                                buildJsonObject {
                                    put("type", "image_url")
                                    put("image_url", buildJsonObject { put("url", image.dataUrl) })
                                }
                            }
                    ))
                }
            }
        }))
        put("temperature", 0.3)
        put("max_tokens", cloudOutputBudget(config, jsonObject, taskOutput, extendedTaskBudget))
        if (disableThinking) put("thinking", buildJsonObject { put("type", "disabled") })
        if (jsonObject) put("response_format", buildJsonObject { put("type", "json_object") })
    }
}

/** Metadata-only view: never interpolate untrusted text, identifiers or provider error bodies. */
internal fun cloudDiagnosticSummary(root: JsonObject, jsonObject: Boolean, elapsedMs: Long): String {
    val first = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
    val message = first?.get("message") as? JsonObject
    val content = (message?.get("content") as? JsonPrimitive)?.contentOrNull.orEmpty()
    val reasoning = (message?.get("reasoning_content") as? JsonPrimitive)?.contentOrNull.orEmpty()
    val finish = (first?.get("finish_reason") as? JsonPrimitive)?.contentOrNull
        ?.takeIf { it in setOf("stop", "length", "content_filter", "tool_calls", "aborted", "insufficient_system_resource") } ?: "other"
    val plan = runCatching { Json.parseToJsonElement(content) as? JsonObject }.getOrNull()
    val shape = plan != null && (plan["reply"] as? JsonPrimitive)?.isString == true &&
        listOf("tasks", "memory", "todos").all { key -> (plan[key] as? JsonArray)?.all { it is JsonObject } == true }
    val usage = root["usage"] as? JsonObject
    fun count(key: String): String = (usage?.get(key) as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        ?.takeIf { it in 0..1_000_000_000L }?.toString() ?: "unknown"
    return "模式=${if(jsonObject) "JSON" else "纯文本"}，HTTP=200，耗时=${elapsedMs.coerceAtLeast(0)}ms\n" +
        "finish_reason=$finish\ncontent_chars=${content.length}, nonblank_chars=${content.count { !it.isWhitespace() }}, reasoning_chars=${reasoning.length}\n" +
        "plan_shape=${if(shape) "valid" else "invalid"}\nprompt_tokens=${count("prompt_tokens")}, completion_tokens=${count("completion_tokens")}, total_tokens=${count("total_tokens")}\n" +
        "仅统计长度与结构，不显示回复、思考原文或服务标识；诊断不代表主助理全流程验收。"
}

/** OpenAI-compatible non-streaming transport; one explicit action produces one POST. */
class CloudModel internal constructor(private val settings: ModelSettings, private val readTimeoutMillis: Long) {
    constructor(settings: ModelSettings) : this(settings, 100_000)
    data class Image(val dataUrl: String)
    data class Message(val role: String, val content: String, val images: List<Image> = emptyList())
    class CloudException(message: String) : IOException(message)

    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        // OkHttp may otherwise follow a 503 Retry-After: 0 even with connection retries off.
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code == 503 || response.code == 421) {
                val code = response.code
                response.close()
                throw CloudException("模型服务暂时不可用（HTTP $code）；请显式重试")
            }
            response
        }
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(readTimeoutMillis, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    /** config is captured by the caller before launching work, never reloaded during a request. */
    suspend fun complete(
        config: ModelConfig,
        messages: List<Message>,
        jsonObject: Boolean = false,
        taskOutput: Boolean = false,
        extendedTaskBudget: Boolean = false,
        scene: String = "chat",
    ): String {
        val startNs = System.nanoTime()
        val budget = cloudOutputBudget(config, jsonObject, taskOutput, extendedTaskBudget)
        val root = try {
            exchange(config, messages, jsonObject, taskOutput, extendedTaskBudget)
        } catch (e: CloudException) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val code = Regex("HTTP\\s+(\\d{3})").find(e.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0
            runCatching { ApiUsageStore(settings.appContext).recordUsage(scene, config.model, null, elapsedMs, success = false, httpStatus = code) }
            throw e
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        val first = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val finish = (first?.get("finish_reason") as? JsonPrimitive)?.contentOrNull
        if (finish == "length") {
            runCatching { ApiUsageStore(settings.appContext).recordUsage(scene, config.model, root, elapsedMs, success = false, httpStatus = 200) }
            throw CloudException(if(taskOutput && !jsonObject) {
                "模型输出被长度上限截断（本次请求上限 $budget tokens，服务商实际限制可能更低）。本次正文未保存为结果；可在原任务里指定先写哪一部分，再手动重试。"
            } else "模型输出被长度上限截断，本轮操作未执行；请缩短要求后显式重试")
        }
        if (finish == "content_filter") {
            runCatching { ApiUsageStore(settings.appContext).recordUsage(scene, config.model, root, elapsedMs, success = false, httpStatus = 200) }
            throw CloudException("模型服务中止了输出（content_filter），本轮操作未执行；请检查服务端状态")
        }
        if (finish in setOf("aborted", "insufficient_system_resource", "tool_calls")) {
            runCatching { ApiUsageStore(settings.appContext).recordUsage(scene, config.model, root, elapsedMs, success = false, httpStatus = 200) }
            throw CloudException("模型服务未完成最终输出（$finish），本轮操作未执行；请显式重试")
        }
        val message = first?.get("message") as? JsonObject
        val content = (message?.get("content") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        if (content == null) {
            runCatching { ApiUsageStore(settings.appContext).recordUsage(scene, config.model, root, elapsedMs, success = false, httpStatus = 200) }
            throw CloudException(when {
                !(message?.get("reasoning_content") as? JsonPrimitive)?.contentOrNull.isNullOrBlank() ->
                    "模型仅返回思考内容，最终答案为空；本轮操作未执行"
                jsonObject -> "模型返回空白 JSON 正文，未生成可用答案；本轮操作未执行，未自动重发"
                else -> "模型服务响应缺少最终文本内容"
            } + "\n当前请求统计：\n" +
                "message_count=${messages.size}, system_chars=${messages.filter { it.role == "system" }.sumOf { it.content.length }}, assistant_turns=${messages.count { it.role == "assistant" }}\n" +
                cloudDiagnosticSummary(root, jsonObject, 0).substringAfter("\n"))
        }
        runCatching { ApiUsageStore(settings.appContext).recordUsage(scene, config.model, root, elapsedMs, success = true, httpStatus = 200) }
        return content
    }

    /**
     * Streams plain-text HTTPS completions over SSE when supported by the provider, falling back
     * seamlessly to non-streaming JSON or non-HTTPS synthetic fixtures.
     */
    suspend fun completeStreaming(
        config: ModelConfig,
        messages: List<Message>,
        scene: String = "chat",
        onDelta: (String) -> Unit,
    ): String {
        if (!config.endpoint.trim().startsWith("https://", ignoreCase = true)) {
            val result = complete(config, messages, jsonObject = false, taskOutput = false, scene = scene)
            if (result.isNotEmpty()) onDelta(result)
            return result
        }
        val startNs = System.nanoTime()
        return try {
            val streamed = exchangeStreaming(config, messages, onDelta)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val syntheticRoot = streamed.usage?.let { usage -> buildJsonObject { put("usage", usage) } }
            runCatching { ApiUsageStore(settings.appContext).recordUsage(scene, config.model, syntheticRoot, elapsedMs, success = true, httpStatus = 200) }
            streamed.content
        } catch (e: CloudException) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val code = Regex("HTTP\\s+(\\d{3})").find(e.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0
            runCatching { ApiUsageStore(settings.appContext).recordUsage(scene, config.model, null, elapsedMs, success = false, httpStatus = code) }
            throw e
        }
    }

    private data class StreamedResult(val content: String, val usage: JsonObject? = null)

    private suspend fun exchangeStreaming(
        config: ModelConfig,
        messages: List<Message>,
        onDelta: (String) -> Unit,
    ): StreamedResult {
        require(config.configured) { "请先配置模型服务与 API Key，再显式重试" }
        val base = settings.validate(config)
        val url = base.newBuilder().addPathSegments("chat/completions").build()
        check(url.host == base.host && url.scheme == base.scheme && url.port == base.port)
        val basePayload = cloudRequestPayload(config, messages, jsonObject = false)
        val streamPayload = buildJsonObject {
            basePayload.forEach { (k, v) -> put(k, v) }
            put("stream", true)
            if (base.host == "api.deepseek.com") {
                put("stream_options", buildJsonObject { put("include_usage", true) })
            }
        }
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Accept", "text/event-stream, application/json")
            .post(streamPayload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val call = client.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    continuation.resumeWithException(if (e is CloudException) e else transportFailure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { result ->
                        if (!continuation.isActive) return
                        try {
                            if (!result.isSuccessful) {
                                val message = when (result.code) {
                                    in 300..399 -> "模型服务返回重定向，已终止以保护密钥；请填写最终 API 基础地址"
                                    401, 403 -> "模型服务鉴权失败，请检查 API Key 与模型权限"
                                    402 -> "模型服务要求付费（HTTP 402）；请先检查余额、额度和计费配置"
                                    429 -> "模型服务返回请求限制（HTTP 429）；请检查频率限制和剩余额度，再决定是否重试"
                                    400, 422 -> "模型服务未接受请求（HTTP ${result.code}），请检查模型与接口兼容性"
                                    else -> "模型服务请求失败（HTTP ${result.code}），请显式重试"
                                }
                                throw CloudException(message)
                            }
                            val body = result.body ?: throw CloudException("模型服务返回空响应")
                            val contentType = result.header("Content-Type").orEmpty().lowercase()
                            val source = body.source()
                            if (!contentType.contains("event-stream")) {
                                val maxBytes = 2L * 1024 * 1024
                                if (source.request(maxBytes + 1) || source.buffer.size > maxBytes) {
                                    throw CloudException("模型响应过大，已停止读取")
                                }
                                val root = Json.parseToJsonElement(source.readUtf8()) as? JsonObject
                                    ?: throw CloudException("模型响应不是对象，请检查服务兼容性")
                                val first = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
                                val finish = (first?.get("finish_reason") as? JsonPrimitive)?.contentOrNull
                                validateFinishReason(finish)
                                val msg = first?.get("message") as? JsonObject
                                val text = (msg?.get("content") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                                    ?: throw missingContentException(msg, false, messages, root)
                                onDelta(text)
                                if (continuation.isActive) continuation.resume(StreamedResult(text, root["usage"] as? JsonObject))
                                return
                            }

                            val buffer = StringBuilder()
                            var finishReason: String? = null
                            var sawReasoning = false
                            var usageObj: JsonObject? = null
                            var totalReadBytes = 0L
                            val maxStreamBytes = 4L * 1024 * 1024
                            while (continuation.isActive) {
                                val line = source.readUtf8Line() ?: break
                                totalReadBytes += line.length + 1L
                                if (totalReadBytes > maxStreamBytes) {
                                    throw CloudException("模型流式响应过大，已停止读取")
                                }
                                val trimmed = line.trim()
                                if (trimmed.isEmpty() || trimmed.startsWith(':')) continue
                                if (!trimmed.startsWith("data:", ignoreCase = true)) continue
                                val data = trimmed.substring(5).trim()
                                if (data == "[DONE]") break
                                val chunk = runCatching { Json.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: continue
                                (chunk["usage"] as? JsonObject)?.let { usageObj = it }
                                val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
                                (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                                    finishReason = it
                                }
                                val delta = choice["delta"] as? JsonObject ?: continue
                                val piece = (delta["content"] as? JsonPrimitive)?.contentOrNull
                                if (!piece.isNullOrEmpty()) {
                                    buffer.append(piece)
                                    onDelta(piece)
                                }
                                val reasoningPiece = (delta["reasoning_content"] as? JsonPrimitive)?.contentOrNull
                                if (!reasoningPiece.isNullOrBlank()) sawReasoning = true
                            }
                            if (!continuation.isActive) return
                            validateFinishReason(finishReason)
                            val finalText = buffer.toString()
                            if (finalText.isBlank()) {
                                throw CloudException(
                                    if (sawReasoning) "模型仅返回思考内容，最终答案为空；本轮操作未执行"
                                    else "模型服务响应缺少最终文本内容",
                                )
                            }
                            continuation.resume(StreamedResult(finalText, usageObj))
                        } catch (e: Exception) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(
                                    when (e) {
                                        is CloudException -> e
                                        is IOException -> transportFailure(e)
                                        else -> CloudException("模型响应解析失败，请检查服务兼容性")
                                    },
                                )
                            }
                        }
                    }
                }
            })
        }
    }

    private fun validateFinishReason(finish: String?) {
        when (finish) {
            "length" -> throw CloudException("模型输出被长度上限截断，本轮操作未执行；请缩短要求后显式重试")
            "content_filter" -> throw CloudException("模型服务中止了输出（content_filter），本轮操作未执行；请检查服务端状态")
            in setOf("aborted", "insufficient_system_resource", "tool_calls") ->
                throw CloudException("模型服务未完成最终输出（$finish），本轮操作未执行；请显式重试")
        }
    }

    private fun missingContentException(
        message: JsonObject?,
        jsonObject: Boolean,
        messages: List<Message>,
        root: JsonObject,
    ): CloudException = CloudException(
        when {
            !(message?.get("reasoning_content") as? JsonPrimitive)?.contentOrNull.isNullOrBlank() ->
                "模型仅返回思考内容，最终答案为空；本轮操作未执行"
            jsonObject -> "模型返回空白 JSON 正文，未生成可用答案；本轮操作未执行，未自动重发"
            else -> "模型服务响应缺少最终文本内容"
        } + "\n当前请求统计：\n" +
            "message_count=${messages.size}, system_chars=${messages.filter { it.role == "system" }.sumOf { it.content.length }}, assistant_turns=${messages.count { it.role == "assistant" }}\n" +
            cloudDiagnosticSummary(root, jsonObject, 0).substringAfter("\n"),
    )

    /** Explicit probes use saved configuration, fixed inputs, no history and no local writes. */
    suspend fun diagnose(config: ModelConfig, jsonObject: Boolean): String {
        val messages = if (jsonObject) listOf(
            Message("system", "Return a JSON object only. Example: {\"reply\":\"OK\",\"tasks\":[],\"memory\":[],\"todos\":[]}. Use exactly these four fields. No actions are requested."),
            Message("user", "Return the example JSON object only.")
        ) else listOf(Message("system", "This is a connectivity test. Reply only with OK."), Message("user", "Reply with OK."))
        val start = System.nanoTime()
        return try {
            val root = exchange(config, messages, jsonObject)
            cloudDiagnosticSummary(root, jsonObject, (System.nanoTime() - start) / 1_000_000)
        } catch (e: CloudException) {
            "诊断未成功：${e.message}\n耗时 ${(System.nanoTime() - start) / 1_000_000} ms；费用以服务商账单为准。\n本次只发送固定测试问题，无聊天或资料；未自动重发。"
        }
    }

    private fun transportFailure(error: IOException) = CloudException(
        if (error is java.io.InterruptedIOException) "模型请求超时；本次未自动重发，可检查网络后显式重试"
        else "模型网络请求失败；请检查网络与服务配置后显式重试"
    )

    private suspend fun exchange(
        config: ModelConfig,
        messages: List<Message>,
        jsonObject: Boolean,
        taskOutput: Boolean = false,
        extendedTaskBudget: Boolean = false,
    ): JsonObject {
        require(config.configured) { "请先配置模型服务与 API Key，再显式重试" }
        val base = settings.validate(config)
        val url = base.newBuilder().addPathSegments("chat/completions").build()
        // addPathSegments appends to the configured /v1 base, never resolve an untrusted model URL.
        check(url.host == base.host && url.scheme == base.scheme && url.port == base.port)
        val payload = cloudRequestPayload(config, messages, jsonObject, taskOutput, extendedTaskBudget)
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val call = client.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    // Never forward provider bodies, URLs, headers, or transport exception strings.
                    continuation.resumeWithException(if(e is CloudException) e else transportFailure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { result ->
                        if (!continuation.isActive) return
                        try {
                            if (!result.isSuccessful) {
                                val message = when (result.code) {
                                    in 300..399 -> "模型服务返回重定向，已终止以保护密钥；请填写最终 API 基础地址"
                                    401, 403 -> "模型服务鉴权失败，请检查 API Key 与模型权限"
                                    402 -> "模型服务要求付费（HTTP 402）；请先检查余额、额度和计费配置"
                                    429 -> "模型服务返回请求限制（HTTP 429）；请检查频率限制和剩余额度，再决定是否重试"
                                    400, 422 -> if (jsonObject) "模型服务未接受 JSON 格式请求（HTTP ${result.code}）；请核对所选模型与接口的 JSON 模式支持，未自动降级或重发" else "模型服务未接受请求（HTTP ${result.code}），请检查模型与接口兼容性"
                                    else -> "模型服务请求失败（HTTP ${result.code}），请显式重试"
                                }
                                throw CloudException(message)
                            }
                            val body = result.body ?: throw CloudException("模型服务返回空响应")
                            val source = body.source()
                            val maxBytes = 2L * 1024 * 1024
                            if (source.request(maxBytes + 1) || source.buffer.size > maxBytes) {
                                throw CloudException("模型响应过大，已停止读取")
                            }
                            val root = Json.parseToJsonElement(source.readUtf8()) as? JsonObject
                            if (root == null) throw CloudException("模型响应不是对象，请检查服务兼容性")
                            if (continuation.isActive) continuation.resume(root)
                        } catch (e: Exception) {
                            if (continuation.isActive) continuation.resumeWithException(
                                when(e) {
                                    is CloudException -> e
                                    is IOException -> transportFailure(e)
                                    else -> CloudException("模型响应解析失败，请检查服务兼容性")
                                }
                            )
                        }
                    }
                }
            })
        }
    }
}
