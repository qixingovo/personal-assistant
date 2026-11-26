package ai.pa.android.local

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.TimeUnit

/** #9 Skills Hub: curated built-in & custom toggleable assistant skills. */
@Serializable
internal data class AssistantSkill(
    val id: String,
    val name: String,
    val icon: String = "✦",
    val description: String,
    val instruction: String,
    val enabled: Boolean = false,
    val builtIn: Boolean = false,
    val sourceRepo: String = "",
    val sourceUrl: String = "",
)

internal class SkillsStore(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): List<AssistantSkill> {
        val raw = prefs.getString(KEY_SKILLS, null)
        val saved = if (raw != null) runCatching { json.decodeFromString<List<AssistantSkill>>(raw) }.getOrNull() else null
        if (saved != null) return saved
        return DEFAULT_SKILLS
    }

    fun save(skills: List<AssistantSkill>) {
        prefs.edit().putString(KEY_SKILLS, json.encodeToString(skills.take(50))).apply()
    }

    fun setEnabled(id: String, enabled: Boolean): List<AssistantSkill> {
        val next = load().map { if (it.id == id) it.copy(enabled = enabled) else it }
        save(next)
        return next
    }

    fun addCustom(name: String, description: String, instruction: String): List<AssistantSkill> {
        val skill = AssistantSkill(
            id = "skill_${UUID.randomUUID().toString().take(8)}",
            name = name.trim().take(40),
            icon = "⚡",
            description = description.trim().take(120),
            instruction = instruction.trim().take(2400),
            enabled = true,
            builtIn = false,
        )
        val next = listOf(skill) + load()
        save(next)
        return next
    }

    fun upsertFromGitHub(imported: List<AssistantSkill>): List<AssistantSkill> {
        if (imported.isEmpty()) return load()
        val current = load().toMutableList()
        val newlyAdded = mutableListOf<AssistantSkill>()
        imported.forEach { incoming ->
            val clean = incoming.copy(
                name = incoming.name.trim().take(40),
                description = incoming.description.trim().take(120),
                instruction = incoming.instruction.trim().take(2400),
                builtIn = false,
            )
            val existingIdx = if (clean.sourceUrl.isNotBlank()) {
                current.indexOfFirst { !it.builtIn && it.sourceUrl.equals(clean.sourceUrl, ignoreCase = true) }
            } else -1
            if (existingIdx >= 0) {
                val old = current[existingIdx]
                current[existingIdx] = clean.copy(id = old.id, enabled = old.enabled)
            } else {
                newlyAdded += clean
            }
        }
        val next = (newlyAdded + current).take(50)
        save(next)
        return next
    }

    fun deleteCustom(id: String): List<AssistantSkill> {
        val next = load().filterNot { it.id == id && !it.builtIn }
        save(next)
        return next
    }

    fun activePromptSection(): String {
        val active = load().filter { it.enabled }
        if (active.isEmpty()) return ""
        val sb = StringBuilder("\n【用户已启用的技能（按需遵循）】")
        var budget = 3600
        for (sk in active.take(8)) {
            if (budget <= 120) break
            val perCap = minOf(900, budget)
            val snippet = sk.instruction.replace(Regex("\\s+"), " ").trim().take(perCap)
            sb.append("\n- 「${sk.name}」：$snippet")
            budget -= snippet.length
        }
        return sb.toString()
    }

    companion object {
        private const val PREFS_NAME = "assistant_skills_v1"
        private const val KEY_SKILLS = "skills_json"
        val DEFAULT_SKILLS = listOf(
            AssistantSkill("sk_paper", "论文与长文精读", "📄", "按研究问题、方法、核心结论、局限性四段结构化精读", "分析论文或长文档时，优先输出：1) 核心问题 2) 关键方法/证据 3) 3条精华结论 4) 潜在局限。", enabled = false, builtIn = true),
            AssistantSkill("sk_polish", "简历与文案润色", "✍️", "用 STAR 法则和量化指标优化表达，提供修改对比", "润色简历、申报书或汇报文案时，突出量化成果、删除空话，并给出改写前后对比。", enabled = false, builtIn = true),
            AssistantSkill("sk_weekly", "周报与复盘生成", "📊", "汇总进展、问题与下周计划，适合直接汇报", "生成周报或阶段复盘时，按「本周产出 / 关键风险 / 下周重点」分点输出，控制篇幅精炼。", enabled = false, builtIn = true),
            AssistantSkill("sk_code", "代码审查与调试", "💻", "优先定位根因、边界漏洞与最小修改方案", "代码问答时先指出根本原因与潜在边界风险，再给出可直接验证的精简修复代码。", enabled = false, builtIn = true),
            AssistantSkill("sk_english", "英语口语与翻译陪练", "🗣️", "地道英文表达纠错 + 场景例句", "处理英文练习或翻译时，先给自然地道版本，再简短点出 1-2 个中式表达改进建议。", enabled = false, builtIn = true),
            AssistantSkill("sk_budget", "极简记账梳理", "💰", "按餐饮/交通/学习/购物分类汇总消费", "用户提到开销或账单时，按分类整理金额与占比，并给出温和的预算提示。", enabled = false, builtIn = true),
        )
    }
}

@Composable
internal fun SkillsHubScreen(
    skills: List<AssistantSkill>,
    busy: Boolean = false,
    message: String? = null,
    githubCandidates: List<GitHubSkillCandidate> = emptyList(),
    onScanGitHub: (String, String) -> Unit = { _, _ -> },
    onImportGitHubCandidates: (List<GitHubSkillCandidate>) -> Unit = {},
    onClearGitHubScan: () -> Unit = {},
    onSyncGitHubSkill: (AssistantSkill) -> Unit = {},
    onToggle: (String, Boolean) -> Unit,
    onAddCustom: (String, String, String) -> Unit,
    onDeleteCustom: (String) -> Unit,
    onUseInChat: (AssistantSkill) -> Unit,
    onBack: () -> Unit,
) {
    var showCreate by remember { mutableStateOf(false) }
    var showGitHub by remember { mutableStateOf(false) }
    var repoUrl by remember { mutableStateOf("") }
    var ghToken by remember { mutableStateOf("") }
    var selectedPaths by remember(githubCandidates) {
        mutableStateOf(githubCandidates.take(5).map { it.path }.toSet())
    }
    var name by remember { mutableStateOf("") }
    var desc by remember { mutableStateOf("") }
    var inst by remember { mutableStateOf("") }

    BackHandler(onBack = onBack)
    if (showGitHub || githubCandidates.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = {
                if (!busy) {
                    showGitHub = false
                    onClearGitHubScan()
                }
            },
            title = { Text("从 GitHub 仓库导入 Skill") },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "支持 owner/repo、GitHub 仓库/目录链接或单个 SKILL.md 链接。仅安全下载 Markdown 文本指令，绝不执行远端脚本。",
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                    )
                    OutlinedTextField(
                        value = repoUrl,
                        onValueChange = { repoUrl = it },
                        label = { Text("GitHub 仓库或 SKILL.md 链接") },
                        placeholder = { Text("如 anthropics/skills 或 https://github.com/...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = ghToken,
                        onValueChange = { ghToken = it },
                        label = { Text("GitHub Token（可选，私有库/防限流）") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    if (!message.isNullOrBlank()) {
                        Text(message, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary)
                    }
                    if (githubCandidates.isNotEmpty()) {
                        HorizontalDivider(color = TodayPalette.BorderSoft)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("发现 ${githubCandidates.size} 个技能（已选 ${selectedPaths.size}）", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                            TextButton(
                                onClick = {
                                    selectedPaths = if (selectedPaths.size == githubCandidates.size) emptySet()
                                    else githubCandidates.take(15).map { it.path }.toSet()
                                },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                            ) { Text(if (selectedPaths.size == githubCandidates.size) "取消全选" else "全选(最多15)") }
                        }
                        githubCandidates.forEach { c ->
                            val checked = c.path in selectedPaths
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    selectedPaths = if (checked) selectedPaths - c.path else (selectedPaths + c.path).take(15).toSet()
                                }.padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Checkbox(checked = checked, onCheckedChange = {
                                    selectedPaths = if (it) (selectedPaths + c.path).take(15).toSet() else selectedPaths - c.path
                                })
                                Column(Modifier.weight(1f)) {
                                    Text(c.nameHint, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = TodayPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(c.path, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (githubCandidates.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            val chosen = githubCandidates.filter { it.path in selectedPaths }
                            onImportGitHubCandidates(chosen)
                            showGitHub = false
                        },
                        enabled = !busy && selectedPaths.isNotEmpty(),
                    ) { Text("下载并导入 (${selectedPaths.size})") }
                } else {
                    TextButton(
                        onClick = { onScanGitHub(repoUrl.trim(), ghToken.trim()) },
                        enabled = !busy && repoUrl.isNotBlank(),
                    ) { Text(if (busy) "扫描中…" else "扫描并下载") }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showGitHub = false
                        onClearGitHubScan()
                    },
                    enabled = !busy,
                ) { Text("关闭") }
            },
        )
    }
    if (showCreate) {
        AlertDialog(
            onDismissRequest = { showCreate = false },
            title = { Text("新建自定义技能") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("技能名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = desc, onValueChange = { desc = it }, label = { Text("一句话说明") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = inst, onValueChange = { inst = it }, label = { Text("给助理的行为指令") }, minLines = 3, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (name.isNotBlank() && inst.isNotBlank()) {
                            onAddCustom(name, desc.ifBlank { inst.take(40) }, inst)
                            name = ""; desc = ""; inst = ""; showCreate = false
                        }
                    },
                    enabled = name.isNotBlank() && inst.isNotBlank(),
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showCreate = false }) { Text("取消") } },
        )
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 返回") }
                Text("技能中心", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 4.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { showGitHub = true }, enabled = !busy, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)) { Text("⬇ GitHub") }
                TextButton(onClick = { showCreate = true }, enabled = !busy, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)) { Text("＋自定义") }
            }
        }
        Text(
            "已启用 ${skills.count { it.enabled }} / ${skills.size} 项 · 支持从 GitHub 仓库拉取 SKILL.md，也可直接在对话里让助理下载",
            style = MaterialTheme.typography.labelMedium,
            color = TodayPalette.Muted,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        if (!message.isNullOrBlank()) {
            Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft), modifier = Modifier.fillMaxWidth()) {
                Text(message, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary, modifier = Modifier.padding(12.dp))
            }
        }
        skills.forEach { sk ->
            Surface(
                color = TodayPalette.CardPure,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, if (sk.enabled) TodayPalette.Primary.copy(alpha = 0.25f) else TodayPalette.BorderSubtle),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(sk.icon, fontSize = 18.sp)
                        Column(Modifier.weight(1f)) {
                            Text(sk.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                            Text(sk.description, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (sk.sourceRepo.isNotBlank()) {
                                Text("来源：GitHub · ${sk.sourceRepo}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Switch(checked = sk.enabled, onCheckedChange = { onToggle(sk.id, it) })
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { onUseInChat(sk) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp), modifier = Modifier.height(28.dp)) {
                            Text("在对话中使用 ›", style = MaterialTheme.typography.labelSmall)
                        }
                        if (sk.sourceUrl.isNotBlank()) {
                            TextButton(onClick = { onSyncGitHubSkill(sk) }, enabled = !busy, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp), modifier = Modifier.height(28.dp)) {
                                Text("同步更新", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        if (!sk.builtIn) {
                            TextButton(onClick = { onDeleteCustom(sk.id) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp), modifier = Modifier.height(28.dp)) {
                                Text("删除", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** #11 Mobile Remote MCP Server Registry + Streamable HTTP JSON-RPC 2.0 Client. */
@Serializable
internal data class McpToolDescriptor(
    val name: String,
    val description: String = "",
)

@Serializable
internal data class McpServerConfig(
    val id: String,
    val name: String,
    val url: String,
    val bearerToken: String = "",
    val enabled: Boolean = true,
    val tools: List<McpToolDescriptor> = emptyList(),
    val lastCheckedAt: String = "",
    val lastError: String = "",
)

internal class McpServerStore(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): List<McpServerConfig> {
        val raw = prefs.getString(KEY_SERVERS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<McpServerConfig>>(raw) }.getOrDefault(emptyList())
    }

    fun save(list: List<McpServerConfig>) {
        prefs.edit().putString(KEY_SERVERS, json.encodeToString(list.take(12))).apply()
    }

    fun upsert(item: McpServerConfig): List<McpServerConfig> {
        val cur = load().filterNot { it.id == item.id }
        val next = listOf(item) + cur
        save(next)
        return next
    }

    fun setEnabled(id: String, enabled: Boolean): List<McpServerConfig> {
        val next = load().map { if (it.id == id) it.copy(enabled = enabled) else it }
        save(next)
        return next
    }

    fun remove(id: String): List<McpServerConfig> {
        val next = load().filterNot { it.id == id }
        save(next)
        return next
    }

    fun enabledToolsManifest(): String {
        val active = load().filter { it.enabled && it.tools.isNotEmpty() }
        if (active.isEmpty()) return ""
        val lines = active.flatMap { srv ->
            srv.tools.take(8).map { t -> "- [${srv.name}] ${t.name}：${t.description.take(80)}" }
        }
        return "\n【已连接的远程 MCP 工具（只读清单）】\n${lines.joinToString("\n")}"
    }

    companion object {
        private const val PREFS_NAME = "remote_mcp_servers_v1"
        private const val KEY_SERVERS = "servers_json"
    }
}

internal object RemoteMcpClient {
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun parseSseOrJson(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            return runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
        }
        val dataLines = trimmed.lines().filter { it.startsWith("data:") }.map { it.removePrefix("data:").trim() }
        for (line in dataLines.asReversed()) {
            val obj = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull()
            if (obj != null) return obj
        }
        return null
    }

    private suspend fun rpc(url: String, token: String, method: String, params: JsonObject = buildJsonObject {}): JsonObject =
        withContext(Dispatchers.IO) {
            val bodyObj = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", UUID.randomUUID().toString().take(8))
                put("method", method)
                put("params", params)
            }
            val req = Request.Builder()
                .url(url.trim())
                .header("Accept", "application/json, text/event-stream")
                .header("Content-Type", "application/json")
                .apply { if (token.isNotBlank()) header("Authorization", "Bearer ${token.trim()}") }
                .post(bodyObj.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${raw.take(120)}")
                val parsed = parseSseOrJson(raw) ?: error("服务端未返回有效 JSON-RPC 响应")
                val err = parsed["error"] as? JsonObject
                if (err != null) error(err.str("message").ifBlank { "MCP RPC 错误" })
                parsed["result"] as? JsonObject ?: buildJsonObject {}
            }
        }

    suspend fun preflightAndListTools(url: String, token: String): List<McpToolDescriptor> {
        require(url.startsWith("https://") || url.startsWith("http://")) { "MCP 地址须以 http:// 或 https:// 开头" }
        // Optional MCP initialize handshake (some stateless servers accept tools/list directly)
        runCatching {
            rpc(
                url,
                token,
                "initialize",
                buildJsonObject {
                    put("protocolVersion", "2024-11-05")
                    put("capabilities", buildJsonObject {})
                    put("clientInfo", buildJsonObject { put("name", "PersonalAssistantAndroid"); put("version", "0.13.0") })
                },
            )
        }
        val listRes = rpc(url, token, "tools/list")
        val arr = listRes["tools"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val name = obj.str("name").trim()
            if (name.isBlank()) null else McpToolDescriptor(name = name, description = obj.str("description").take(140))
        }
    }

    suspend fun callTool(server: McpServerConfig, toolName: String, arguments: JsonObject = buildJsonObject {}): String {
        val res = rpc(
            server.url,
            server.bearerToken,
            "tools/call",
            buildJsonObject {
                put("name", toolName)
                put("arguments", arguments)
            },
        )
        val content = res["content"] as? JsonArray
        val texts = content?.mapNotNull { (it as? JsonObject)?.str("text")?.takeIf(String::isNotBlank) }.orEmpty()
        return texts.joinToString("\n").ifBlank { res.toString().take(2000) }
    }
}

@Composable
internal fun McpServersScreen(
    servers: List<McpServerConfig>,
    busy: Boolean,
    message: String?,
    onAddAndTest: (String, String, String) -> Unit,
    onRetest: (McpServerConfig) -> Unit,
    onToggle: (String, Boolean) -> Unit,
    onDelete: (String) -> Unit,
    onBack: () -> Unit,
) {
    var showAdd by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }

    BackHandler(onBack = onBack)
    if (showAdd) {
        AlertDialog(
            onDismissRequest = { if (!busy) showAdd = false },
            title = { Text("添加远程 MCP 服务器") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("支持 Streamable HTTP JSON-RPC 2.0 MCP 端点，添加时会自动执行预检并拉取工具目录。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("名称（如 Notion / 自建工具）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("端点 URL（https://.../mcp）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = token, onValueChange = { token = it }, label = { Text("Bearer Token（可选）") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onAddAndTest(name.trim().ifBlank { "MCP 服务" }, url.trim(), token.trim())
                        name = ""; url = ""; token = ""; showAdd = false
                    },
                    enabled = url.trim().startsWith("http") && !busy,
                ) { Text("预检并添加") }
            },
            dismissButton = { TextButton(onClick = { showAdd = false }, enabled = !busy) { Text("取消") } },
        )
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 返回") }
                Text("远程 MCP 服务器", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 4.dp))
            }
            TextButton(onClick = { showAdd = true }, enabled = !busy) { Text("＋添加") }
        }
        if (!message.isNullOrBlank()) {
            Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft), modifier = Modifier.fillMaxWidth()) {
                Text(message, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary, modifier = Modifier.padding(12.dp))
            }
        }
        if (servers.isEmpty()) {
            Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                Text("尚未添加远程 MCP 服务器。点右上角「＋添加」接入支持 HTTP JSON-RPC 2.0 的 MCP 服务。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted, modifier = Modifier.padding(16.dp))
            }
        } else {
            servers.forEach { srv ->
                Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(srv.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                Text(srv.url, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Switch(checked = srv.enabled, onCheckedChange = { onToggle(srv.id, it) })
                        }
                        if (srv.lastError.isNotBlank()) {
                            Text("预检失败：${srv.lastError}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text)
                        } else {
                            Text("已发现 ${srv.tools.size} 个工具" + if (srv.lastCheckedAt.isNotBlank()) " · 检于 ${srv.lastCheckedAt}" else "", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Success.text)
                        }
                        srv.tools.take(4).forEach { t ->
                            Text("· ${t.name}${if (t.description.isNotBlank()) "：${t.description}" else ""}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { onRetest(srv) }, enabled = !busy, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp), modifier = Modifier.height(28.dp)) { Text("重新预检", style = MaterialTheme.typography.labelSmall) }
                            TextButton(onClick = { onDelete(srv.id) }, enabled = !busy, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp), modifier = Modifier.height(28.dp)) { Text("移除", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text) }
                        }
                    }
                }
            }
        }
    }
}
