package ai.pa.android.local

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ApiUsageScreen(
    onOpenModelSettings: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val modelSettings = remember(context) { ModelSettings(context) }
    val usageStore = remember(context) { ApiUsageStore(context) }
    val balanceClient = remember(modelSettings) { DeepSeekBalanceClient(modelSettings) }
    val usageVersion by ApiUsageBus.version.collectAsState()
    val modelView = remember(usageVersion) { runCatching { modelSettings.view() }.getOrNull() }
    val overview = remember(usageVersion) { usageStore.loadOverview() }

    var liveBalance by remember { mutableStateOf(overview.cachedBalance) }
    var refreshingBalance by remember { mutableStateOf(false) }
    var selectedWindow by remember { mutableIntStateOf(0) } // 0=今日, 1=近7天, 2=累计
    var showRecentRecords by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    fun triggerRefreshBalance() {
        if (refreshingBalance) return
        refreshingBalance = true
        statusNotice = null
        scope.launch {
            val fetched = withContext(Dispatchers.IO) { balanceClient.fetchBalance() }
            liveBalance = fetched
            refreshingBalance = false
        }
    }

    LaunchedEffect(Unit) {
        if (modelView?.configured == true) {
            triggerRefreshBalance()
        }
    }

    val activeBalance = liveBalance ?: overview.cachedBalance
    val activeSummary = when (selectedWindow) {
        1 -> overview.last7Days
        2 -> overview.allTime
        else -> overview.today
    }

    BackHandler(onBack = onBack)
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
                    Text("‹ 返回")
                }
                Text(
                    "API 用量与余额",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TodayPalette.Ink,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
            TextButton(
                onClick = { triggerRefreshBalance() },
                enabled = !refreshingBalance,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(if (refreshingBalance) "刷新中…" else "刷新余额")
            }
        }

        statusNotice?.let { msg ->
            Surface(
                color = TodayPalette.Success.container,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, TodayPalette.Success.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(msg, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TodayPalette.Success.text)
                    TextButton(onClick = { statusNotice = null }) { Text("知道了") }
                }
            }
        }

        // 1. Official DeepSeek Balance Card
        Surface(
            color = TodayPalette.CardPure,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("DeepSeek 官方账户余额", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                        Text(
                            modelView?.endpoint ?: ModelConfig.DEFAULT_ENDPOINT,
                            style = MaterialTheme.typography.labelSmall,
                            color = TodayPalette.Muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val badgeTone = when {
                        modelView?.configured != true -> TodayPalette.Neutral
                        activeBalance == null -> TodayPalette.Neutral
                        !activeBalance.supported || activeBalance.errorMessage.isNotBlank() -> TodayPalette.Warning
                        isLowBalance(activeBalance) -> TodayPalette.Danger
                        else -> TodayPalette.Success
                    }
                    val badgeText = when {
                        modelView?.configured != true -> "未配置"
                        refreshingBalance -> "查询中"
                        activeBalance == null -> "待查询"
                        !activeBalance.supported -> "非官方地址"
                        activeBalance.errorMessage.isNotBlank() -> "查询异常"
                        !activeBalance.isAvailable -> "不可用"
                        isLowBalance(activeBalance) -> "余额偏低"
                        else -> "账户可用"
                    }
                    Surface(
                        color = badgeTone.container,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, badgeTone.border),
                    ) {
                        Text(
                            badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeTone.text,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }

                if (refreshingBalance) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }

                if (modelView?.configured != true) {
                    Text(
                        "尚未配置模型 API Key，请先在「模型与电脑连接」保存 DeepSeek 官方密钥。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.InkSecondary,
                    )
                    TextButton(onClick = onOpenModelSettings, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("去配置 API Key ›")
                    }
                } else {
                    if (isLowBalance(activeBalance)) {
                        Surface(
                            color = TodayPalette.Danger.container,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, TodayPalette.Danger.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "余额预警：可用余额低于 ¥5 / \$1（或已耗尽），请及时在 DeepSeek 官网充值以免请求返回 HTTP 402。",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.Danger.text,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }

                    if (activeBalance != null && activeBalance.errorMessage.isNotBlank()) {
                        Surface(
                            color = TodayPalette.Warning.container,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, TodayPalette.Warning.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                activeBalance.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.Warning.text,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }

                    val shownBalances = activeBalance?.balances.orEmpty().ifEmpty {
                        overview.cachedBalance?.takeIf { it.supported && it.errorMessage.isBlank() }?.balances.orEmpty()
                    }
                    if (shownBalances.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            shownBalances.forEach { info ->
                                val sym = formatCurrencySymbol(info.currency)
                                val delta = formatBalanceDelta(info.totalBalance, info.previousTotalBalance)
                                Surface(
                                    color = TodayPalette.CardSoft,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                "${info.currency} 总余额",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = TodayPalette.InkSecondary,
                                            )
                                            delta?.let { d ->
                                                Text(
                                                    "较上次 $d",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if (d.startsWith("-")) TodayPalette.Warning.text else TodayPalette.Success.text,
                                                )
                                            }
                                        }
                                        Text(
                                            "$sym${info.totalBalance}",
                                            fontSize = 24.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = TodayPalette.Ink,
                                        )
                                        Text(
                                            "充值余额：$sym${info.toppedUpBalance}    赠送余额：$sym${info.grantedBalance}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TodayPalette.Muted,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    val ts = (activeBalance ?: overview.cachedBalance)?.fetchedAtMs ?: 0L
                    if (ts > 0L) {
                        Text(
                            "最近查询：${ApiUsageStore.formatTimeShort(ts)}（余额与金额均以 DeepSeek 官方接口为准）",
                            style = MaterialTheme.typography.labelSmall,
                            color = TodayPalette.Muted,
                        )
                    }
                }
            }
        }

        // 2. Local Calls & Token Overview Card
        Surface(
            color = TodayPalette.CardPure,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("本机调用与 Token 统计", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("今日", "近 7 天", "累计").forEachIndexed { idx, label ->
                        FilterChip(
                            selected = selectedWindow == idx,
                            onClick = { selectedWindow = idx },
                            label = { Text(label) },
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    UsageKpiTile(
                        title = "请求次数",
                        value = "${activeSummary.calls}",
                        sub = if (activeSummary.failedCalls > 0) "失败 ${activeSummary.failedCalls} 次" else "全部成功",
                        modifier = Modifier.weight(1f),
                    )
                    UsageKpiTile(
                        title = "总 Token",
                        value = formatTokensCompact(activeSummary.totalTokens),
                        sub = "输入 ${formatTokensCompact(activeSummary.promptTokens)} / 输出 ${formatTokensCompact(activeSummary.completionTokens)}",
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    UsageKpiTile(
                        title = "缓存命中率",
                        value = activeSummary.cacheHitRatePercent?.let { "$it%" } ?: "—",
                        sub = if (activeSummary.cacheHitTokens > 0L) {
                            "命中 ${formatTokensCompact(activeSummary.cacheHitTokens)}"
                        } else {
                            "暂无命中数据"
                        },
                        modifier = Modifier.weight(1f),
                    )
                    UsageKpiTile(
                        title = "平均耗时",
                        value = if (activeSummary.calls > 0) "${activeSummary.avgElapsedMs}ms" else "—",
                        sub = "不含诊断测试请求",
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 3. Scene & Model Distribution Card
        if (activeSummary.byScene.isNotEmpty() || activeSummary.byModel.isNotEmpty()) {
            Surface(
                color = TodayPalette.CardPure,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (activeSummary.byScene.isNotEmpty()) {
                        Text("按场景分布", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                        val maxSceneTokens = (activeSummary.byScene.maxOfOrNull { it.totalTokens } ?: 0L).coerceAtLeast(1L)
                        activeSummary.byScene.forEach { grp ->
                            UsageBreakdownBarRow(
                                label = grp.label,
                                detail = "${grp.calls} 次 · ${formatTokensCompact(grp.totalTokens)} tokens",
                                ratio = (grp.totalTokens.toFloat() / maxSceneTokens.toFloat()).coerceIn(0.04f, 1f),
                                barColor = TodayPalette.Primary,
                            )
                        }
                    }
                    if (activeSummary.byScene.isNotEmpty() && activeSummary.byModel.isNotEmpty()) {
                        HorizontalDivider(color = TodayPalette.BorderSoft)
                    }
                    if (activeSummary.byModel.isNotEmpty()) {
                        Text("按模型分布", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                        val maxModelTokens = (activeSummary.byModel.maxOfOrNull { it.totalTokens } ?: 0L).coerceAtLeast(1L)
                        activeSummary.byModel.forEach { grp ->
                            UsageBreakdownBarRow(
                                label = grp.label,
                                detail = "${grp.calls} 次 · ${formatTokensCompact(grp.totalTokens)} tokens",
                                ratio = (grp.totalTokens.toFloat() / maxModelTokens.toFloat()).coerceIn(0.04f, 1f),
                                barColor = TodayPalette.Success.dot,
                            )
                        }
                    }
                }
            }
        }

        // 4. Last 7 Days Daily Trend Card
        Surface(
            color = TodayPalette.CardPure,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("近 7 天每日趋势", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                val maxDayTokens = (overview.dailyTrend7d.maxOfOrNull { it.totalTokens } ?: 0L).coerceAtLeast(1L)
                overview.dailyTrend7d.forEach { day ->
                    val shortDate = if (day.dateKey.length >= 10) day.dateKey.substring(5) else day.dateKey
                    val ratio = if (day.totalTokens > 0L) {
                        (day.totalTokens.toFloat() / maxDayTokens.toFloat()).coerceIn(0.04f, 1f)
                    } else 0f
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(shortDate, style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                        Box(
                            Modifier
                                .weight(1f)
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(TodayPalette.CardSoft),
                        ) {
                            if (ratio > 0f) {
                                Box(
                                    Modifier
                                        .fillMaxWidth(ratio)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(TodayPalette.Primary),
                                )
                            }
                        }
                        Text(
                            "${day.calls}次 / ${formatTokensCompact(day.totalTokens)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = TodayPalette.Muted,
                        )
                    }
                }
            }
        }

        // 5. Recent Records & Clear Card
        Surface(
            color = TodayPalette.CardPure,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "最近调用明细（${overview.recentRecords.size}/50）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = TodayPalette.Ink,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = { showRecentRecords = !showRecentRecords },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text(if (showRecentRecords) "收起" else "展开")
                        }
                        if (overview.allTime.calls > 0 || overview.recentRecords.isNotEmpty()) {
                            TextButton(
                                onClick = { confirmClear = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Text("清空统计", color = TodayPalette.Danger.text)
                            }
                        }
                    }
                }
                Text(
                    "仅在本机统计请求计数、Token 与耗时元数据，不记录聊天原文，也不会随云端备份上传。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.Muted,
                )
                if (showRecentRecords) {
                    if (overview.recentRecords.isEmpty()) {
                        Text("暂无调用记录。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                    } else {
                        overview.recentRecords.forEachIndexed { idx, rec ->
                            if (idx > 0) HorizontalDivider(color = TodayPalette.BorderSoft)
                            Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        "${ApiUsageStore.formatTimeShort(rec.timestampMs)} · ${apiSceneLabel(rec.scene)} · ${rec.model}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = TodayPalette.Ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        if (rec.success) "${rec.elapsedMs}ms" else "失败(${rec.httpStatus})",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (rec.success) TodayPalette.Success.text else TodayPalette.Danger.text,
                                    )
                                }
                                Text(
                                    "总 ${rec.totalTokens}（输入 ${rec.promptTokens} / 输出 ${rec.completionTokens}" +
                                        (if (rec.cacheHitTokens > 0L) " / 缓存 ${rec.cacheHitTokens}" else "") + "）",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TodayPalette.Muted,
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空本地 API 用量统计") },
            text = { Text("确定要清空本机记录的调用次数、Token 消耗、7 日趋势与明细吗？不会影响官方余额，也不影响 API Key 配置。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        usageStore.clearLocalUsage()
                        confirmClear = false
                        statusNotice = "已清空本机 API 调用统计。"
                    },
                ) { Text("确认清空", color = TodayPalette.Danger.text) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun UsageKpiTile(
    title: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = TodayPalette.CardSoft,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
        modifier = modifier,
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
            Text(value, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = TodayPalette.Ink)
            Text(sub, style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun UsageBreakdownBarRow(
    label: String,
    detail: String,
    ratio: Float,
    barColor: Color,
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = TodayPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(7.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(TodayPalette.CardSoft),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(ratio)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(4.dp))
                    .background(barColor),
            )
        }
    }
}
