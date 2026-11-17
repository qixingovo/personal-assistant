package ai.pa.android.cowork

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val DEFAULT_SERVER = "http://10.0.2.2:9900"
internal fun normalizedServer(input: String): String {
    val url = input.trim().toHttpUrlOrNull() ?: error("请输入有效的 HTTP 或 HTTPS 地址")
    require(url.scheme == "http" || url.scheme == "https") { "仅支持 HTTP / HTTPS" }
    require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
        "服务器地址请勿包含用户名、密码、查询参数或片段"
    }
    require(url.encodedPath == "/") { "请填写服务器根地址，不含 API 路径" }
    return url.toString().trimEnd('/')
}

internal fun JsonObject.text(key: String, fallback: String = ""): String =
    (get(key) as? JsonPrimitive)?.contentOrNull ?: fallback
internal fun JsonObject.obj(key: String): JsonObject = get(key) as? JsonObject ?: JsonObject(emptyMap())
internal fun JsonObject.objects(key: String): List<JsonObject> =
    (get(key) as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
internal fun payload(vararg pairs: Pair<String, String>): JsonObject = buildJsonObject {
    pairs.forEach { (key, value) -> put(key, value) }
}
internal val EMPTY_JSON = JsonObject(emptyMap())
internal val busyStatuses = setOf("queued", "running", "cancelling")
internal fun statusLabel(status: String): String = when (status) {
    "draft" -> "草稿"; "queued" -> "排队中"; "running" -> "进行中"; "cancelling" -> "正在停止"
    "completed" -> "已完成"; "failed" -> "失败"; "cancelled" -> "已停止"; "needs_review" -> "待核查"
    else -> status.ifBlank { "尚未开始" }
}

/** All URLs are assembled from validated origin and encoded path segments, never server-provided URLs. */
internal class CoworkApi(server: String, private val token: String) {
    private val origin = normalizedServer(server).toHttpUrlOrNull()!!
    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build()

    fun clean(message: String): String = if (token.isBlank()) message.take(1200)
        else message.replace(token, "[已隐藏]").take(1200)

    private fun redact(value: JsonElement): JsonElement = when {
        token.isBlank() -> value
        value is JsonObject -> JsonObject(value.mapValues { redact(it.value) })
        value is JsonArray -> JsonArray(value.map(::redact))
        value is JsonPrimitive && value.isString -> JsonPrimitive(value.content.replace(token, "[已隐藏]"))
        else -> value
    }

    suspend fun get(vararg path: String, query: Pair<String, String>? = null): JsonObject {
        repeat(2) { attempt ->
            try { return request("GET", path.toList(), null, query) }
            catch (e: CancellationException) { throw e }
            catch (e: IOException) { if (attempt == 1) throw e; delay(450) }
        }
        error("读取失败")
    }
    suspend fun post(vararg path: String, body: JsonObject = EMPTY_JSON): JsonObject =
        request("POST", path.toList(), body, null)

    private suspend fun request(method: String, segments: List<String>, body: JsonObject?, query: Pair<String, String>?): JsonObject =
        withContext(Dispatchers.IO) {
            val url = origin.newBuilder().apply {
                segments.forEach { addPathSegment(it) }
                query?.let { addQueryParameter(it.first, it.second) }
            }.build()
            val request = Request.Builder().url(url).header("Accept", "application/json").apply {
                if (token.isNotBlank()) header("Authorization", "Bearer $token")
                if (method == "POST") post((body ?: EMPTY_JSON).toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            }.build()
            val response = suspendCancellableCoroutine<Response> { continuation ->
                val call = client.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(IOException(clean(e.message ?: "连接失败")))
                    }
                    override fun onResponse(call: Call, response: Response) {
                        continuation.resume(response) { _, value, _ -> value.close() }
                    }
                })
            }
            response.use {
                val raw = it.body?.string().orEmpty()
                val result = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                if (!it.isSuccessful) {
                    val detail = result?.get("detail")?.let { value ->
                        (value as? JsonPrimitive)?.contentOrNull ?: value.toString()
                    }
                    error(clean(result?.text("error")?.takeIf(String::isNotBlank) ?: detail ?: "HTTP ${it.code}"))
                }
                redact(result ?: error("服务器未返回 JSON 对象")) as JsonObject
            }
        }
}
