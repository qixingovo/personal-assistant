package ai.pa.android.local

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class ParsedWebReply(
    val body: String,
    val hasFooter: Boolean = false,
    val fetchedAt: String = "",
    val sources: List<ToolSource> = emptyList(),
)

internal sealed interface WebToolPlan {
    data class Search(val query: String, val originalQuestion: String) : WebToolPlan
    data class Fetch(val urls: List<String>, val originalQuestion: String) : WebToolPlan
}

/**
 * R5.5 DeepSeek official web search & fetch client (/v1/tools/search, /v1/tools/fetch).
 * Reuses the user's configured DeepSeek API key from ModelSettings, preserves real source URLs
 * and fetch timestamps, and blocks private/loopback SSRF URLs.
 */
internal class DeepSeekWebTools(
    private val settings: ModelSettings,
    readTimeoutMs: Long = 25_000L,
) {
    class WebToolException(message: String, cause: Throwable? = null) : IOException(message, cause)

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun search(query: String, originalQuestion: String = query, count: Int = 6): Pair<String, List<ToolSource>> {
        val cleanQuery = query.replace(Regex("[\\r\\n]+"), " ").trim().take(128)
        if (cleanQuery.isEmpty()) throw WebToolException("搜索关键词不能为空")
        val config = settings.load()
        if (!config.hasKey) throw WebToolException("请先在「设置 → 模型服务」中配置 DeepSeek API Key，再使用联网搜索。")
        val baseUrl = settings.validate(config)
        val searchUrl = resolveToolUrl(baseUrl, "tools/search")
        val payload = buildJsonObject {
            put("query", cleanQuery)
            put("count", count.coerceIn(1, 10))
            put("ori_question", originalQuestion.replace(Regex("[\\r\\n]+"), " ").trim().take(128))
            put("need_content", false)
        }.toString()

        val root = postJson(searchUrl.toString(), config.apiKey, payload, "DeepSeek 网页检索")
        val results = (root["results"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        if (results.isEmpty()) {
            return "未检索到与「$cleanQuery」相关的公开网页结果。" to emptyList()
        }
        val sources = mutableListOf<ToolSource>()
        val summaryText = buildString {
            append("检索关键词：").append(cleanQuery).append('\n')
            results.take(count).forEachIndexed { idx, item ->
                val title = item.str("title").ifBlank { "无标题网页" }
                val url = item.str("url")
                val snippet = item.str("snippet").ifBlank { item.str("summary").take(220) }
                val llmSummary = item.str("summary").ifBlank { snippet }.take(700)
                if (url.isNotBlank()) {
                    sources += ToolSource(title = title.take(120), url = url, snippet = snippet.take(200))
                }
                append("\n[").append(idx + 1).append("] ").append(title).append('\n')
                if (url.isNotBlank()) append("URL: ").append(url).append('\n')
                if (llmSummary.isNotBlank()) append("摘要: ").append(llmSummary).append('\n')
            }
        }.trim()
        return summaryText.take(10_000) to sources
    }

    suspend fun fetch(url: String): Pair<String, List<ToolSource>> {
        val cleanUrl = validatePublicWebUrl(url)
        val config = settings.load()
        if (!config.hasKey) throw WebToolException("请先在「设置 → 模型服务」中配置 DeepSeek API Key，再使用网页读取。")
        val baseUrl = settings.validate(config)
        val fetchUrl = resolveToolUrl(baseUrl, "tools/fetch")
        val payload = buildJsonObject {
            put("url", cleanUrl)
        }.toString()

        val root = postJson(fetchUrl.toString(), config.apiKey, payload, "DeepSeek 网页读取")
        val title = root.str("title").ifBlank { cleanUrl }
        val content = root.str("content").trim()
        if (content.isBlank()) {
            throw WebToolException("未能从该网页提取到可读正文内容：$cleanUrl")
        }
        val bounded = content.take(10_000)
        val out = buildString {
            append("网页标题：").append(title).append('\n')
            append("来源 URL：").append(cleanUrl).append("\n\n")
            append(bounded)
            if (content.length > bounded.length) append("\n\n（正文较长，已按预算节选前 ${bounded.length} 字）")
        }
        return out to listOf(ToolSource(title = title.take(120), url = cleanUrl, snippet = content.take(180)))
    }

    private suspend fun postJson(url: String, apiKey: String, payload: String, label: String): JsonObject {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        return suspendCancellableCoroutine { cont ->
            val call = client.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isCancelled) return
                    cont.resumeWithException(WebToolException("$label 网络请求失败：${e.message ?: "请检查网络连接"}", e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val body = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                        if (!resp.isSuccessful) {
                            val msg = when (resp.code) {
                                401 -> "$label 鉴权失败（HTTP 401），请核对 DeepSeek API Key。"
                                402 -> "$label 账户余额不足（HTTP 402），请检查 DeepSeek 账户额度。"
                                404, 405, 501 -> "当前配置的模型服务不支持 DeepSeek 网页工具接口（HTTP ${resp.code}）；请确认模型地址为 https://api.deepseek.com/v1。"
                                429 -> "$label 触发限流（HTTP 429），请稍后重试。"
                                else -> "$label 失败（HTTP ${resp.code}）。"
                            }
                            cont.resumeWithException(WebToolException(msg))
                            return
                        }
                        val parsed = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
                        if (parsed == null) {
                            cont.resumeWithException(WebToolException("$label 返回格式无法解析"))
                            return
                        }
                        cont.resume(parsed)
                    }
                }
            })
        }
    }

    companion object {
        private val urlPattern = Regex("""https?://[^\s<>"{}|\\^`\[\]（）【】，。；！？]+""", RegexOption.IGNORE_CASE)
        private val localDataTargetPattern = Regex(
            """(?:我的|本地|手机里|资料库里?的?)(?:资料|个人资料|笔记|待办|日记|记忆|文档|文件|日程|提醒|获奖|档案|记录)""",
        )
        private val explicitSearchPattern = Regex(
            """(?:上网|联网|在线|网页|网上)(?:查|搜|检索|看看|找)|(?:搜一下|搜索一下|搜一搜|查一下最新|帮我搜|帮我搜索|请搜索|查一下网)|^(?:请|帮我|给我|去)?(?:搜索|检索|查一下|查一查|查查|查找|查询)(?!我的|本地)|(?:今天|今日|当前|实时|最新)(?:的)?(?:天气|新闻|汇率|股价|金价|价格|油价|热搜|公告|政策|比分|赛程|版本)""",
            RegexOption.IGNORE_CASE,
        )

        internal fun resolveToolUrl(baseUrl: okhttp3.HttpUrl, toolSegment: String): okhttp3.HttpUrl {
            val path = baseUrl.encodedPath.trimEnd('/')
            return if (path.isEmpty() || path == "/") {
                baseUrl.newBuilder().addPathSegments("v1/$toolSegment").build()
            } else {
                baseUrl.newBuilder().addPathSegments(toolSegment).build()
            }
        }

        fun validatePublicWebUrl(raw: String): String {
            val clean = raw.trim().trimEnd('.', ',', ';', ')', ']', '，', '。', '；', '）', '】')
            if (clean.isEmpty() || clean.length > 8192) throw WebToolException("网页链接长度无效")
            val parsed = clean.toHttpUrlOrNull() ?: throw WebToolException("无效的 HTTP/HTTPS 网页链接")
            if (parsed.scheme !in setOf("http", "https")) throw WebToolException("仅支持 HTTP/HTTPS 网页链接")
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) throw WebToolException("不允许包含认证凭据的网页链接")
            if (isPrivateOrLocalHost(parsed.host)) throw WebToolException("出于安全限制，不允许读取本机或内网地址")
            return parsed.toString()
        }

        fun extractPublicUrls(text: String): List<String> = urlPattern.findAll(text)
            .mapNotNull { runCatching { validatePublicWebUrl(it.value) }.getOrNull() }
            .distinct()
            .take(2)
            .toList()

        /**
         * Determines whether a user message should invoke R5.5 web tools.
         * Ordinary chat messages without URLs or web-search cues stay 100% local/offline-first.
         */
        fun detectPlan(message: String, forceWebSearch: Boolean = false): WebToolPlan? {
            val clean = message.trim()
            if (clean.isEmpty()) return null
            val urls = extractPublicUrls(clean)
            if (urls.isNotEmpty()) {
                return WebToolPlan.Fetch(urls, clean)
            }
            if (forceWebSearch || (explicitSearchPattern.containsMatchIn(clean) && !localDataTargetPattern.containsMatchIn(clean))) {
                val query = clean
                    .removePrefix("联网搜索：").removePrefix("联网搜索:")
                    .replace(Regex("^(?:请|帮我|给我|去)?(?:上网|联网|网上)?(?:搜索|搜一下|搜一搜|查一下|查一查|查查|查找|查询|检索)[：:，,\\s]*"), "")
                    .trim()
                    .ifBlank { clean }
                    .take(128)
                return WebToolPlan.Search(query, clean)
            }
            return null
        }

        fun formatSourcesFooter(fetchedAt: String, sources: List<ToolSource>): String {
            val deduped = sources
                .filter { it.url.isNotBlank() }
                .distinctBy { canonicalUrlKey(it.url) }
                .take(4)
            if (deduped.isEmpty()) return "\n\n— 实时联网检索（DeepSeek 工具 · 抓取时间：$fetchedAt · 未命中外部链接）—"
            return buildString {
                append("\n\n— 实时联网来源（DeepSeek 工具 · 抓取时间：").append(fetchedAt).append("）—")
                deduped.forEachIndexed { idx, s ->
                    append("\n").append(idx + 1).append(". ").append(s.title).append(" — ").append(s.url)
                }
            }
        }

        fun splitSourcesFooter(content: String): ParsedWebReply {
            val markerRegex = Regex("""\n{1,2}—\s*实时联网(?:来源|检索)（[^）]*抓取时间：([^）·]+)[^）]*）—""")
            val match = markerRegex.find(content) ?: return ParsedWebReply(body = content)
            val body = content.substring(0, match.range.first).trimEnd()
            val fetchedAt = match.groupValues.getOrElse(1) { "" }.trim()
            val tail = content.substring(match.range.last + 1).trim()
            val lineRegex = Regex("""^\d+\.\s*(.+?)\s*—\s*(https?://\S+)$""")
            val sources = tail.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapNotNull { line ->
                    val m = lineRegex.matchEntire(line) ?: return@mapNotNull null
                    ToolSource(title = m.groupValues[1].trim(), url = m.groupValues[2].trim())
                }
                .distinctBy { canonicalUrlKey(it.url) }
                .toList()
            return ParsedWebReply(
                body = body.ifBlank { content },
                hasFooter = true,
                fetchedAt = fetchedAt,
                sources = sources,
            )
        }

        private fun canonicalUrlKey(raw: String): String =
            raw.trim().substringBefore('#').substringBefore('?').trimEnd('/').lowercase()

        private fun isPrivateOrLocalHost(rawHost: String): Boolean {
            val host = rawHost.lowercase().trim('[', ']')
            if (host == "localhost" || host == "::1" || host.endsWith(".local") || host.endsWith(".internal")) return true
            val parts = host.split('.').map { it.toIntOrNull() ?: return false }
            if (parts.size != 4 || parts.any { it !in 0..255 }) return false
            return parts[0] == 0 || parts[0] == 10 || parts[0] == 127 ||
                (parts[0] == 169 && parts[1] == 254) ||
                (parts[0] == 172 && parts[1] in 16..31) ||
                (parts[0] == 192 && parts[1] == 168)
        }
    }
}
