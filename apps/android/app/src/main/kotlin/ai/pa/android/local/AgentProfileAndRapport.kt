package ai.pa.android.local

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** #13 Agent Profile Customization & Local Rapport Archive. */
@Serializable
internal data class AgentProfileConfig(
    val name: String = "个人助理",
    val avatarStyle: String = "sprout", // sprout | sun | star | tech | cat | bamboo
    val personaKey: String = "balanced", // balanced | concise | warm | coach | custom
    val customPersona: String = "",
)

internal class AgentProfileStore(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): AgentProfileConfig {
        val raw = prefs.getString(KEY_PROFILE, null) ?: return AgentProfileConfig()
        return runCatching { json.decodeFromString<AgentProfileConfig>(raw) }.getOrDefault(AgentProfileConfig())
    }

    fun save(cfg: AgentProfileConfig): AgentProfileConfig {
        val clean = cfg.copy(
            name = cfg.name.trim().ifBlank { "个人助理" }.take(20),
            customPersona = cfg.customPersona.trim().take(240),
        )
        prefs.edit().putString(KEY_PROFILE, json.encodeToString(clean)).apply()
        return clean
    }

    fun personaPromptSection(): String {
        val cfg = load()
        val tone = when (cfg.personaKey) {
            "concise" -> "风格要求（极简干练）：结论先行、字字精炼，省去一切铺垫寒暄，优先用短句或不超过 5 点的列表直给可执行答案。"
            "warm" -> "风格要求（温柔陪伴）：语气温和细腻、富有同理心，先自然接住用户的情绪与处境，再提供体贴清晰的建议，像知心老友般让人放松。"
            "coach" -> "风格要求（严师督促）：像高标准教练与导师一样犀利敏锐，直指思维盲区、拖延借口或逻辑漏洞，把大目标拆成今天就能动手的最小行动并督促落地。"
            "custom" -> if (cfg.customPersona.isNotBlank()) "用户自定义人设要求：${cfg.customPersona}" else ""
            else -> ""
        }
        val namePart = if (cfg.name != "个人助理") "用户在对话中赋予你的专属名字是「${cfg.name}」，自称或回应称呼时请自然代入。" else ""
        val combined = listOf(namePart, tone).filter { it.isNotBlank() }.joinToString(" ")
        return if (combined.isBlank()) "" else "\n【个性化形象与语气设定】$combined"
    }

    companion object {
        private const val PREFS_NAME = "agent_profile_v1"
        private const val KEY_PROFILE = "profile_json"
        val AVATAR_PRESETS = listOf(
            "sprout" to "小芽",
            "sun" to "暖阳",
            "star" to "星辰",
            "tech" to "极客",
            "cat" to "萌猫",
            "bamboo" to "青竹",
        )
        val PERSONA_PRESETS = listOf(
            "balanced" to "默认温和高效",
            "concise" to "极简干练",
            "warm" to "温柔陪伴",
            "coach" to "严师督促",
            "custom" to "自定义人设",
        )
    }
}

internal data class RapportSummary(
    val level: Int,
    val title: String,
    val score: Int,
    val nextLevelScore: Int,
    val chatTurns: Int,
    val doneTodos: Int,
    val activeMemories: Int,
    val completedTasks: Int,
    val milestones: List<String>,
)

internal object RapportCalculator {
    fun compute(snapshot: JsonObject): RapportSummary {
        val events = snapshot.rows("events")
        val chatTurns = events.count { it.str("type") == "user" }
        val doneTodos = snapshot.rows("todos").count { it.str("status") == "done" }
        val activeMemories = snapshot.rows("active_memories").size
        val completedTasks = snapshot.rows("tasks").count { it.str("status") == "completed" }
        val score = chatTurns * 2 + doneTodos * 5 + activeMemories * 4 + completedTasks * 8
        val thresholds = listOf(0, 20, 60, 120, 220, 360, 550, 800, 1200, 1800)
        val titles = listOf("初识伙伴", "渐入佳境", "得力助手", "默契搭档", "效率拍档", "贴心管家", "深度知己", "全能副驾", "终身智囊", "心有灵犀")
        val idx = thresholds.indexOfLast { score >= it }.coerceAtLeast(0)
        val next = thresholds.getOrNull(idx + 1) ?: (score + 500)
        val milestones = buildList {
            if (chatTurns >= 1) add("✓ 开启首次对话")
            if (doneTodos >= 3) add("✓ 携手完成 $doneTodos 项待办")
            if (activeMemories >= 3) add("✓ 共同沉淀 $activeMemories 条长期记忆")
            if (completedTasks >= 1) add("✓ 协同完成 $completedTasks 个后台/电脑任务")
            if (chatTurns >= 30) add("✓ 深度交流突破 30 轮")
        }
        return RapportSummary(
            level = idx + 1,
            title = titles[idx],
            score = score,
            nextLevelScore = next,
            chatTurns = chatTurns,
            doneTodos = doneTodos,
            activeMemories = activeMemories,
            completedTasks = completedTasks,
            milestones = milestones,
        )
    }
}

@Composable
internal fun AgentAvatarCanvas(avatarStyle: String, size: Dp = 30.dp) {
    val bgColor = when (avatarStyle) {
        "sun" -> Color(0xFFFFF0D4)
        "star" -> Color(0xFFE7ECFA)
        "tech" -> Color(0xFFE2F1F8)
        "cat" -> Color(0xFFFCE9E6)
        "bamboo" -> Color(0xFFE2F4E8)
        else -> Color(0xFFE6F1EC)
    }
    val accent = when (avatarStyle) {
        "sun" -> Color(0xFFEA8C2E)
        "star" -> Color(0xFF5A73D8)
        "tech" -> Color(0xFF2B6EA6)
        "cat" -> Color(0xFFD96B5D)
        "bamboo" -> Color(0xFF3E9460)
        else -> Color(0xFF6EA38B)
    }
    Canvas(Modifier.size(size)) {
        val u = this.size.minDimension / 38f
        drawCircle(bgColor, radius = 19f * u)
        drawRoundRect(
            color = Color(0xFFFFFBF3),
            topLeft = Offset(7f * u, 10f * u),
            size = Size(24f * u, 22f * u),
            cornerRadius = CornerRadius(10f * u),
        )
        when (avatarStyle) {
            "cat" -> {
                val earL = Path().apply { moveTo(9f * u, 13f * u); lineTo(12f * u, 5f * u); lineTo(16f * u, 11f * u); close() }
                val earR = Path().apply { moveTo(29f * u, 13f * u); lineTo(26f * u, 5f * u); lineTo(22f * u, 11f * u); close() }
                drawPath(earL, accent)
                drawPath(earR, accent)
            }
            "sun" -> {
                drawCircle(accent, radius = 4f * u, center = Offset(19f * u, 7f * u))
            }
            "star" -> {
                drawCircle(accent, radius = 3.2f * u, center = Offset(19f * u, 7f * u))
                drawCircle(accent.copy(alpha = 0.55f), radius = 1.8f * u, center = Offset(26f * u, 8f * u))
            }
            "tech" -> {
                drawLine(accent, Offset(19f * u, 10f * u), Offset(19f * u, 5f * u), strokeWidth = 2f * u, cap = StrokeCap.Round)
                drawCircle(accent, radius = 2.4f * u, center = Offset(19f * u, 4.5f * u))
            }
            else -> {
                val sprout = Path().apply {
                    moveTo(19f * u, 11f * u)
                    cubicTo(18f * u, 4f * u, 25f * u, 3f * u, 27f * u, 5f * u)
                    cubicTo(26f * u, 10f * u, 22f * u, 12f * u, 19f * u, 11f * u)
                    close()
                }
                drawPath(sprout, accent)
            }
        }
        drawCircle(TodayPalette.Ink, 1.15f * u, Offset(14f * u, 20f * u))
        drawCircle(TodayPalette.Ink, 1.15f * u, Offset(24f * u, 20f * u))
        drawArc(
            color = TodayPalette.Ink, startAngle = 15f, sweepAngle = 150f, useCenter = false,
            topLeft = Offset(16f * u, 21f * u), size = Size(6f * u, 5f * u),
            style = Stroke(width = 1.25f * u, cap = StrokeCap.Round),
        )
    }
}

@Composable
internal fun AgentProfileRapportScreen(
    profile: AgentProfileConfig,
    rapport: RapportSummary,
    onSave: (AgentProfileConfig) -> Unit,
    onBack: () -> Unit,
) {
    var name by remember(profile) { mutableStateOf(profile.name) }
    var avatar by remember(profile) { mutableStateOf(profile.avatarStyle) }
    var persona by remember(profile) { mutableStateOf(profile.personaKey) }
    var custom by remember(profile) { mutableStateOf(profile.customPersona) }
    var savedBanner by remember { mutableStateOf(false) }

    BackHandler(onBack = onBack)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 返回") }
            Text("助理形象与默契度", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 4.dp))
        }

        // Rapport Card
        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AgentAvatarCanvas(avatar, size = 48.dp)
                    Column(Modifier.weight(1f)) {
                        Text("${name.ifBlank { "个人助理" }} · Lv.${rapport.level} ${rapport.title}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                        Text("默契值 ${rapport.score} / ${rapport.nextLevelScore}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                }
                LinearProgressIndicator(
                    progress = { (rapport.score.toFloat() / rapport.nextLevelScore.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("对话 ${rapport.chatTurns} 轮", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                    Text("待办 ${rapport.doneTodos}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                    Text("记忆 ${rapport.activeMemories}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                    Text("任务 ${rapport.completedTasks}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                }
                if (rapport.milestones.isNotEmpty()) {
                    Text(rapport.milestones.joinToString("  "), style = MaterialTheme.typography.labelSmall, color = TodayPalette.Success.text)
                }
            }
        }

        // Profile Customization Card
        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("自定义形象与性格", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                OutlinedTextField(value = name, onValueChange = { name = it; savedBanner = false }, label = { Text("助理昵称") }, singleLine = true, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp))
                Text("头像风格", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Muted)
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AgentProfileStore.AVATAR_PRESETS.forEach { (key, label) ->
                        val selected = avatar == key
                        Surface(
                            color = if (selected) TodayPalette.PrimaryContainer else TodayPalette.CardSoft,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, if (selected) TodayPalette.Primary else TodayPalette.BorderSoft),
                            modifier = Modifier.clickable { avatar = key; savedBanner = false },
                        ) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                AgentAvatarCanvas(key, size = 24.dp)
                                Text(label, style = MaterialTheme.typography.labelSmall, color = if (selected) TodayPalette.Primary else TodayPalette.Ink)
                            }
                        }
                    }
                }
                Text("对话语气风格", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Muted)
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AgentProfileStore.PERSONA_PRESETS.forEach { (key, label) ->
                        FilterChip(selected = persona == key, onClick = { persona = key; savedBanner = false }, label = { Text(label) })
                    }
                }
                if (persona == "custom") {
                    OutlinedTextField(
                        value = custom,
                        onValueChange = { custom = it; savedBanner = false },
                        label = { Text("自定义人设指令（如：用简洁学术风格回答）") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(if (savedBanner) "已保存并实时生效" else "", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Success.text)
                    Button(
                        onClick = {
                            onSave(AgentProfileConfig(name = name, avatarStyle = avatar, personaKey = persona, customPersona = custom))
                            savedBanner = true
                        },
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("保存形象") }
                }
            }
        }
    }
}
