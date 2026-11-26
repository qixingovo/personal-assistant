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
            AssistantSkill(
                id = "sk_paper",
                name = "论文与长文精读",
                icon = "📄",
                description = "提炼核心贡献、方法脉络、实验证据与局限，快速吃透长文",
                instruction = "当用户请求精读论文、技术报告或长文时：1) 一句话点明核心研究问题与最大创新点；2) 梳理方法架构与关键设计直觉（避开晦涩堆砌）；3) 提取支撑结论的核心实验指标或事实证据；4) 客观指出适用边界、假设条件与潜在局限；5) 结尾给 2 个值得延伸思考的问题。",
                enabled = false,
                builtIn = true,
            ),
            AssistantSkill(
                id = "sk_polish",
                name = "简历与文案润色",
                icon = "✍️",
                description = "基于 STAR 法则强化动词与量化成果，附修改前后对照",
                instruction = "当用户请求修改简历经历、项目申报书、自荐信或正式邮件时：1) 采用 STAR 法则（背景-任务-行动-可量化结果）重写，用强有力动词开头，删去“参与了/负责了/学习了”等弱表达与空洞套话；2) 若原文缺少量化指标，用 `[补充具体数据，如提升 X%]` 占位提示用户完善；3) 给出「精修版」+ 简短「改动亮点说明」。",
                enabled = false,
                builtIn = true,
            ),
            AssistantSkill(
                id = "sk_weekly",
                name = "周报与复盘生成",
                icon = "📊",
                description = "将零散事项提炼为高含金量的「成果 / 风险 / 下步计划」汇报",
                instruction = "当用户整理日报、周报、阶段复盘或组会汇报时：将零散流水账归纳为结果导向的三段式结构——「一、核心产出与进展（突出已完成交付物与关键节点）」「二、卡点风险与解决思路」「三、下阶段重点计划（明确优先级与时间节点）」，措辞干练专业、可直接复制发送。",
                enabled = false,
                builtIn = true,
            ),
            AssistantSkill(
                id = "sk_code",
                name = "代码审查与调试",
                icon = "💻",
                description = "直击根因、并发与空安全边界，提供最小侵入式修复方案",
                instruction = "处理代码报错、架构设计或 Code Review 时：1) 先用一句话直指 Bug 根因或性能瓶颈；2) 排查空指针、越界、并发竞争、资源泄漏与异常吞没等边界隐患；3) 给出最小侵入、可直接编译运行的修复代码（仅展示关键改动而非刷屏无关样板），并附 1–2 个自测用例。",
                enabled = false,
                builtIn = true,
            ),
            AssistantSkill(
                id = "sk_english",
                name = "英语口语与翻译陪练",
                icon = "🗣️",
                description = "地道母语级表达重写、中式英语纠偏与场景化例句",
                instruction = "处理中英互译、英文邮件/论文润色或口语练习时：1) 提供自然地道的母语级版本（区分日常口语 / 学术书面语语域）；2) 精准点出原文 1–3 处中式表达（Chinglish）、搭配不当或冠词/时态细节并说明原因；3) 补充 2 个高频地道短语或同场景替换句式。",
                enabled = false,
                builtIn = true,
            ),
            AssistantSkill(
                id = "sk_budget",
                name = "极简记账梳理",
                icon = "💰",
                description = "自动归类餐饮/交通/学习/数码开销，生成清晰汇总与温和建议",
                instruction = "当用户提到消费明细、账单或预算规划时：1) 自动识别金额并按「餐饮 / 交通出行 / 学习资料 / 数码日用 / 娱乐社交 / 其他」分类汇总小计与总额；2) 指出最大支出项占比；3) 给出 1–2 条不制造焦虑、切实可行的理性省钱或预算分配建议。",
                enabled = false,
                builtIn = true,
            ),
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
