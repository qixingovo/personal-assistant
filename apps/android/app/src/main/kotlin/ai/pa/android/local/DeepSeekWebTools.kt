package ai.pa.android.local

import kotlinx.coroutines.CancellationException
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
    val engineLabel: String = "",
)

internal data class WebToolResult(
    val text: String,
    val sources: List<ToolSource>,
    val engineLabel: String,
)

internal sealed interface WebToolPlan {
    data class Search(val query: String, val originalQuestion: String) : WebToolPlan
    data class Fetch(val urls: List<String>, val originalQuestion: String) : WebToolPlan
}

/**
 * R5.5 / Phase 2 Web search & scrape client:
 * Prioritizes Firecrawl (`/v2/search` with live `scrapeOptions`, `/v2/scrape`) using encrypted user config or self-hosted URL,
 * with optional fallback to DeepSeek `/v1/tools/search` & `/v1/tools/fetch`, preserving SSRF guards.
 */
internal class DeepSeekWebTools(
    private val settings: ModelSettings,
    private val toolSettings: ToolSettings? = null,
    readTimeoutMs: Long = 45_000L,
) {
    class WebToolException(
        message: String,
        val statusCode: Int? = null,
        cause: Throwable? = null,
    ) : IOException(message, cause)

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

    private fun firecrawlCandidate(): FirecrawlConfig? {
        val cfg = runCatching { toolSettings?.loadFirecrawlConfig() }.getOrNull() ?: return null
        val isOfficial = cfg.baseUrl.lowercase().contains("://api.firecrawl.dev")
        if (cfg.hasKey || !isOfficial) return cfg
        val modelCfg = runCatching { settings.load() }.getOrNull()
        if (!cfg.fallbackDeepSeek || modelCfg == null || !modelCfg.hasKey) return cfg
        return null
    }

    suspend fun search(query: String, originalQuestion: String = query, count: Int = 6): Pair<String, List<ToolSource>> =
        searchDetailed(query, originalQuestion, count).let { it.text to it.sources }

    suspend fun searchDetailed(query: String, originalQuestion: String = query, count: Int = 5): WebToolResult {
        val cleanQuery = query.replace(Regex("[\\r\\n]+"), " ").trim().take(128)
        if (cleanQuery.isEmpty()) throw WebToolException("搜索关键词不能为空")

        val fc = firecrawlCandidate()
        if (fc != null) {
            return searchWithFirecrawl(fc, cleanQuery, originalQuestion, count)
        }

        val config = settings.load()
        if (!config.hasKey) throw WebToolException("请先在「设置 → 联网与审计」配置 Firecrawl API Key 或自建地址。")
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
            return WebToolResult("未检索到与「$cleanQuery」相关的公开网页结果。", emptyList(), "DeepSeek 联网")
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
        return WebToolResult(summaryText.take(10_000), sources, "DeepSeek 联网")
    }

    private fun extractFirecrawlItems(rawData: Any?): List<JsonObject> = when (rawData) {
        is JsonArray -> rawData.mapNotNull { it as? JsonObject }
        is JsonObject -> {
            val merged = mutableListOf<JsonObject>()
            listOf("web", "news", "results").forEach { key ->
                (rawData[key] as? JsonArray)?.mapNotNullTo(merged) { it as? JsonObject }
            }
            merged
        }
        else -> emptyList()
    }

    private suspend fun searchWithFirecrawl(
        fc: FirecrawlConfig,
        cleanQuery: String,
        originalQuestion: String,
        count: Int,
    ): WebToolResult {
        val isOfficial = fc.baseUrl.lowercase().contains("://api.firecrawl.dev")
        if (isOfficial && !fc.hasKey) {
            throw WebToolException("请先在「设置 → 联网与审计」配置 Firecrawl API Key 或填写自建 Firecrawl 地址。")
        }
        val isFresh = FRESHNESS_PATTERN.containsMatchIn("$originalQuestion $cleanQuery")
        val maxAge = if (isFresh) 0L else 3_600_000L
        val scrapeLimit = count.coerceIn(1, 4)
        val endpoint = fc.baseUrl.trimEnd('/') + "/v2/search"
        val payloadWithScrape = buildJsonObject {
            put("query", cleanQuery)
            put("limit", scrapeLimit)
            put("sources", JsonArray(listOf(JsonPrimitive("web"))))
            put("timeout", 35_000L)
            put("scrapeOptions", buildJsonObject {
                put("formats", JsonArray(listOf(JsonPrimitive("markdown"))))
                put("onlyMainContent", true)
                put("maxAge", maxAge)
            })
        }.toString()

        val root = try {
            postJson(endpoint, fc.apiKey, payloadWithScrape, "Firecrawl 网页检索")
        } catch (e: WebToolException) {
            if (e.statusCode in setOf(401, 402, 403, 429)) throw e
            val lightPayload = buildJsonObject {
                put("query", cleanQuery)
                put("limit", count.coerceIn(1, 6))
                put("sources", JsonArray(listOf(JsonPrimitive("web"))))
                put("timeout", 15_000L)
            }.toString()
            postJson(endpoint, fc.apiKey, lightPayload, "Firecrawl 网页检索")
        }

        val items = extractFirecrawlItems(root["data"])
        if (items.isEmpty()) {
            return WebToolResult("未通过 Firecrawl 检索到与「$cleanQuery」相关的公开网页结果。", emptyList(), "Firecrawl 检索")
        }

        val hasAnyInlineMarkdown = items.any { it.str("markdown").isNotBlank() }
        val scrapedMarkdownByUrl = mutableMapOf<String, String>()
        if (!hasAnyInlineMarkdown) {
            val candidateUrls = items.mapNotNull { item ->
                val meta = item["metadata"] as? JsonObject
                val rawUrl = item.str("url").ifBlank { meta?.str("sourceURL").orEmpty() }
                runCatching { validatePublicWebUrl(rawUrl) }.getOrNull()
            }.distinct().take(2)
            for (u in candidateUrls) {
                try {
                    val scraped = scrapeWithFirecrawl(fc, u, maxAge = maxAge)
                    val body = scraped.text.substringAfter("\n\n", "").trim()
                    if (body.isNotBlank()) scrapedMarkdownByUrl[u] = body.take(3_200)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                }
            }
        }

        val sources = mutableListOf<ToolSource>()
        var scrapedCount = 0
        val summaryText = buildString {
            append("Firecrawl 检索关键词：").append(cleanQuery).append('\n')
            items.take(count.coerceIn(1, 6)).forEachIndexed { idx, item ->
                val meta = item["metadata"] as? JsonObject
                val url = item.str("url").ifBlank { meta?.str("sourceURL").orEmpty() }
                val title = item.str("title").ifBlank { meta?.str("title").orEmpty() }.ifBlank { "无标题网页" }
                val highlights = (item["highlights"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                    ?.filter { it.isNotEmpty() }
                    .orEmpty()
                val snippet = item.str("description")
                    .ifBlank { item.str("snippet") }
                    .ifBlank { highlights.firstOrNull().orEmpty() }
                    .ifBlank { meta?.str("description").orEmpty() }
                val richSummary = (if (highlights.isNotEmpty()) highlights.joinToString(" | ") else snippet).take(700)
                val normalizedUrl = runCatching { validatePublicWebUrl(url) }.getOrNull()
                val md = item.str("markdown").trim()
                    .ifBlank { normalizedUrl?.let { scrapedMarkdownByUrl[it] }.orEmpty() }
                    .take(3_200)
                if (md.isNotBlank()) scrapedCount++
                if (url.isNotBlank()) {
                    sources += ToolSource(title = title.take(120), url = url, snippet = snippet.take(200))
                }
                append("\n[").append(idx + 1).append("] ").append(title).append('\n')
                if (url.isNotBlank()) append("URL: ").append(url).append('\n')
                if (richSummary.isNotBlank()) append("摘要: ").append(richSummary).append('\n')
                if (md.isNotBlank()) append("正文摘录：\n").append(md).append('\n')
            }
        }.trim()
        val engineLabel = if (scrapedCount > 0) "Firecrawl 实时抓取" else "Firecrawl 检索"
        return WebToolResult(summaryText.take(14_000), sources, engineLabel)
    }

    suspend fun fetch(url: String): Pair<String, List<ToolSource>> =
        fetchDetailed(url).let { it.text to it.sources }

    suspend fun fetchDetailed(url: String): WebToolResult {
        val cleanUrl = validatePublicWebUrl(url)
        val fc = firecrawlCandidate()
        if (fc != null) {
            return scrapeWithFirecrawl(fc, cleanUrl, maxAge = 0L)
        }
        val config = settings.load()
        if (!config.hasKey) throw WebToolException("请先在「设置 → 联网与审计」配置 Firecrawl API Key，再使用网页读取。")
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
        return WebToolResult(out, listOf(ToolSource(title = title.take(120), url = cleanUrl, snippet = content.take(180))), "DeepSeek 联网")
    }

    private suspend fun scrapeWithFirecrawl(fc: FirecrawlConfig, cleanUrl: String, maxAge: Long = 0L): WebToolResult {
        val isOfficial = fc.baseUrl.lowercase().contains("://api.firecrawl.dev")
        if (isOfficial && !fc.hasKey) {
            throw WebToolException("请先在「设置 → 联网与审计」配置 Firecrawl API Key 或填写自建 Firecrawl 地址。")
        }
        val payload = buildJsonObject {
            put("url", cleanUrl)
            put("formats", JsonArray(listOf(JsonPrimitive("markdown"))))
            put("onlyMainContent", true)
            put("maxAge", maxAge)
            put("timeout", 35_000L)
        }.toString()
        val root = postJson(fc.baseUrl.trimEnd('/') + "/v2/scrape", fc.apiKey, payload, "Firecrawl 网页抓取")
        val dataObj = (root["data"] as? JsonObject) ?: root
        val meta = dataObj["metadata"] as? JsonObject
        val title = meta?.str("title")?.ifBlank { null } ?: dataObj.str("title").ifBlank { cleanUrl }
        val markdown = dataObj.str("markdown").trim()
        if (markdown.isBlank()) {
            throw WebToolException("Firecrawl 未能从该网页提取到可读 Markdown 内容：$cleanUrl")
        }
        val bounded = markdown.take(12_000)
        val out = buildString {
            append("网页标题：").append(title).append('\n')
            append("来源 URL：").append(cleanUrl).append("\n\n")
            append(bounded)
            if (markdown.length > bounded.length) append("\n\n（正文较长，已按预算节选前 ${bounded.length} 字）")
        }
        return WebToolResult(out, listOf(ToolSource(title = title.take(120), url = cleanUrl, snippet = markdown.take(180))), "Firecrawl 实时抓取")
    }

    suspend fun testFirecrawlConnection(): String {
        val cfg = toolSettings?.loadFirecrawlConfig()
            ?: throw WebToolException("未能读取 Firecrawl 设置。")
        val isOfficial = cfg.baseUrl.lowercase().contains("://api.firecrawl.dev")
        if (isOfficial && !cfg.hasKey) {
            throw WebToolException("尚未保存 Firecrawl API Key，请先填入 fc-... 再测试。")
        }
        val started = System.nanoTime()
        val payload = buildJsonObject {
            put("query", "firecrawl")
            put("limit", 1)
            put("sources", JsonArray(listOf(JsonPrimitive("web"))))
            put("timeout", 12_000L)
        }.toString()
        val root = postJson(cfg.baseUrl.trimEnd('/') + "/v2/search", cfg.apiKey, payload, "Firecrawl 连接测试")
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
        val items = extractFirecrawlItems(root["data"])
        val modeText = if (isOfficial) "官方云端" else "自建服务"
        return "Firecrawl 连接成功（$modeText · 命中 ${items.size} 条 · ${elapsedMs}ms）"
    }

    private suspend fun postJson(url: String, apiKey: String, payload: String, label: String): JsonObject {
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(payload.toRequestBody(jsonMedia))
        if (apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer $apiKey")
        }
        val req = builder.build()
        return suspendCancellableCoroutine { cont ->
            val call = client.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isCancelled) return
                    cont.resumeWithException(WebToolException("$label 网络请求失败：${e.message ?: "请检查网络连接"}", cause = e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val body = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                        if (!resp.isSuccessful) {
                            val errObj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
                            val detail = errObj?.str("error")?.ifBlank { errObj.str("message") }.orEmpty().take(120)
                            val isFirecrawl = label.contains("Firecrawl", ignoreCase = true)
                            val msg = if (isFirecrawl) {
                                when (resp.code) {
                                    401, 403 -> "Firecrawl 鉴权失败（HTTP ${resp.code}），请核对「设置 → 联网与审计」中的 Firecrawl API Key。"
                                    402 -> "Firecrawl 额度不足（HTTP 402），请检查 Firecrawl 账户剩余 credits。"
                                    400 -> "Firecrawl 请求参数错误（HTTP 400）${if (detail.isNotBlank()) "：$detail" else ""}"
                                    429 -> "Firecrawl 触发限流（HTTP 429），请稍后重试。"
                                    else -> "Firecrawl 请求失败（HTTP ${resp.code}）${if (detail.isNotBlank()) "：$detail" else ""}"
                                }
                            } else {
                                when (resp.code) {
                                    401 -> "$label 鉴权失败（HTTP 401），请核对 DeepSeek API Key。"
                                    402 -> "$label 账户余额不足（HTTP 402），请检查 DeepSeek 账户额度。"
                                    404, 405, 501 -> "当前配置的模型服务不支持 DeepSeek 网页工具接口（HTTP ${resp.code}）；请确认模型地址为 https://api.deepseek.com/v1。"
                                    429 -> "$label 触发限流（HTTP 429），请稍后重试。"
                                    else -> "$label 失败（HTTP ${resp.code}）${if (detail.isNotBlank()) "：$detail" else ""}。"
                                }
                            }
                            cont.resumeWithException(WebToolException(msg, statusCode = resp.code))
                            return
                        }
                        val parsed = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
                        if (parsed == null) {
                            cont.resumeWithException(WebToolException("$label 返回格式无法解析"))
                            return
                        }
                        if (parsed["success"] is JsonPrimitive && parsed.str("success") == "false") {
                            val detail = parsed.str("error").ifBlank { parsed.str("message") }
                            cont.resumeWithException(WebToolException(detail.ifBlank { "$label 返回失败" }))
                            return
                        }
                        cont.resume(parsed)
                    }
                }
            })
        }
    }

    companion object {
        private val FRESHNESS_PATTERN = Regex(
            """最近|近期|今天|今日|明天|现在|实时|最新|即将|本周|本月|赛程|比赛|竞赛|天气|新闻|热搜|比分|股价|金价|汇率|价格|油价|公告|upcoming|latest|recent|today|schedule|contest""",
            RegexOption.IGNORE_CASE,
        )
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

        fun formatSourcesFooter(fetchedAt: String, sources: List<ToolSource>, engineLabel: String = "Firecrawl"): String {
            val deduped = sources
                .filter { it.url.isNotBlank() }
                .distinctBy { canonicalUrlKey(it.url) }
                .take(4)
            if (deduped.isEmpty()) return "\n\n— 实时联网检索（$engineLabel · 抓取时间：$fetchedAt · 未命中外部链接）—"
            return buildString {
                append("\n\n— 实时联网来源（").append(engineLabel).append(" · 抓取时间：").append(fetchedAt).append("）—")
                deduped.forEachIndexed { idx, s ->
                    append("\n").append(idx + 1).append(". ").append(s.title).append(" — ").append(s.url)
                }
            }
        }

        fun splitSourcesFooter(content: String): ParsedWebReply {
            val markerRegex = Regex("""\n{1,2}—\s*实时联网(?:来源|检索)（(?:([^）·]+?)\s*·\s*)?抓取时间：([^）·]+)[^）]*）—""")
            val match = markerRegex.find(content) ?: return ParsedWebReply(body = content)
            val body = content.substring(0, match.range.first).trimEnd()
            val engineLabel = match.groupValues.getOrElse(1) { "" }.trim()
            val fetchedAt = match.groupValues.getOrElse(2) { "" }.trim()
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
                engineLabel = engineLabel,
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
