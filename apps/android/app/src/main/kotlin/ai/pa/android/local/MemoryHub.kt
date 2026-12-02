package ai.pa.android.local

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject

/**
 * R3.6 / R3.7 / CR-017 (Plan A): Unified Memory Management view hosted inside Library.
 * Cleanly separates:
 * - 当前生效: real active memory lines from Markdown docs (modify / deactivate / open file)
 * - 待确认: pending assistant suggestions awaiting explicit user confirmation
 * - 变更记录: concise audit trail of writes/edits/expirations, with scoped undo confirmation
 *   exclusively on the latest reversible write of each file.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MemoryManagementView(
    m: LocalViewModel,
    onBack: () -> Unit,
    onOpenFile: (String) -> Unit,
) {
    val context = LocalContext.current
    val hygienePrefs = remember(context) { MemoryHygienePrefs(context) }
    val activeMemories = remember(m.data) { m.data.rows("active_memories") }
    val allProposals = remember(m.data) { m.data.rows("proposals").reversed() }
    val pendingProposals = remember(allProposals) { allProposals.filter { it.str("status") == "pending" } }
    val changeLogs = remember(allProposals) { allProposals.filter { it.str("status") != "pending" } }

    var thresholdDays by remember { mutableIntStateOf(hygienePrefs.getThresholdDays()) }
    var ignoredIds by remember { mutableStateOf(hygienePrefs.ignoredIds()) }
    val hygieneReport = remember(activeMemories, thresholdDays, ignoredIds) {
        MemoryHygieneEngine.audit(activeMemories, thresholdDays = thresholdDays, ignoredIds = ignoredIds)
    }

    var sectionTab by rememberSaveable { mutableIntStateOf(0) } // 0=当前生效 1=待确认 2=变更记录 3=记忆体检
    var categoryFilter by rememberSaveable { mutableStateOf("") } // ""=全部 or fact/preference/goal/temporary
    var showDeletionScope by rememberSaveable { mutableStateOf(false) }

    var editingActive by remember { mutableStateOf<JsonObject?>(null) }
    var editDraft by remember { mutableStateOf("") }
    var deactivatingActive by remember { mutableStateOf<JsonObject?>(null) }
    var undoingRecord by remember { mutableStateOf<JsonObject?>(null) }
    var confirmBatchArchive by remember { mutableStateOf<List<MemoryHygieneItem>?>(null) }

    val filteredActive = remember(activeMemories, categoryFilter) {
        if (categoryFilter.isEmpty()) activeMemories
        else activeMemories.filter { it.str("memory_category") == categoryFilter }
    }

    editingActive?.let { target ->
        AlertDialog(
            onDismissRequest = { editingActive = null },
            title = { Text("修改这条记忆") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "保存后，旧内容会移入「${LibraryPresentation.formatFriendlyPath(target.str("path"))}」历史区，不再参与回答。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.InkSecondary,
                    )
                    OutlinedTextField(
                        value = editDraft,
                        onValueChange = { editDraft = it },
                        label = { Text("修改后的内容") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 5,
                        shape = RoundedCornerShape(14.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        m.correctMemoryLine(target.str("path"), target.str("text"), editDraft)
                        editingActive = null
                    },
                    enabled = !m.busy && editDraft.isNotBlank() && editDraft.trim() != LibraryPresentation.cleanMemoryText(target.str("text")).trim(),
                ) { Text("确认修改") }
            },
            dismissButton = {
                TextButton(onClick = { editingActive = null }) { Text("取消") }
            },
        )
    }

    deactivatingActive?.let { target ->
        val cleanTarget = LibraryPresentation.cleanMemoryText(target.str("text"))
        AlertDialog(
            onDismissRequest = { deactivatingActive = null },
            title = { Text("停用这条记忆？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "「$cleanTarget」将移入历史区并停止参与模型回答。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.Ink,
                    )
                    Text(
                        "原文底部仍可回看演变记录；历史聊天与旧备份不受影响。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.Muted,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        m.expireMemoryLine(target.str("path"), target.str("text"))
                        deactivatingActive = null
                    },
                    enabled = !m.busy,
                ) { Text("确认停用") }
            },
            dismissButton = {
                TextButton(onClick = { deactivatingActive = null }) { Text("取消") }
            },
        )
    }

    undoingRecord?.let { target ->
        AlertDialog(
            onDismissRequest = { undoingRecord = null },
            title = { Text("撤销这次改动？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "目标文档：${target.str("path")}",
                        style = MaterialTheme.typography.labelLarge,
                        color = TodayPalette.Primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "将撤销的操作：${target.str("action_summary")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.Ink,
                    )
                    Text(
                        target.str("undo_scope_summary").ifBlank { "确认后会把整份文档恢复到本次改动前的状态。" },
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.InkSecondary,
                    )
                    Surface(
                        color = TodayPalette.CardSoft,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            "不包含范围：不会改动聊天记录、其他资料文档或已导出的旧备份。",
                            style = MaterialTheme.typography.labelSmall,
                            color = TodayPalette.Muted,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        m.undoMemory(target.str("id"))
                        undoingRecord = null
                    },
                    enabled = !m.busy,
                ) { Text("确认撤销") }
            },
            dismissButton = {
                TextButton(onClick = { undoingRecord = null }) { Text("取消") }
            },
        )
    }

    confirmBatchArchive?.let { targets ->
        AlertDialog(
            onDismissRequest = { confirmBatchArchive = null },
            title = { Text("批量移入历史区（${targets.size} 条）？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "以下 ${targets.size} 条超期临时或高度重复记忆将移入各自文档的「已更新 / 历史记录」，不再参与模型回答：",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.Ink,
                    )
                    targets.take(5).forEach { t ->
                        Text("• ${t.cleanText}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (targets.size > 5) {
                        Text("…等共 ${targets.size} 条", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                    Text(
                        "冲突条目不参与批量归档，仍需逐条确认。",
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        m.expireMemoryLinesBatch(targets.map { it.path to it.text })
                        confirmBatchArchive = null
                    },
                    enabled = !m.busy,
                ) { Text("确认批量归档") }
            },
            dismissButton = {
                TextButton(onClick = { confirmBatchArchive = null }) { Text("取消") }
            },
        )
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = onBack) { Text("‹ 资料") }
            Text("记忆管理", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
            StatusBadge(
                if (pendingProposals.isNotEmpty()) "待确认 ${pendingProposals.size}" else "生效 ${activeMemories.size}",
                if (pendingProposals.isNotEmpty()) TodayPalette.Warning else TodayPalette.Success,
            )
        }

        // Primary 4-tab selector: 当前生效 / 待确认 / 变更记录 / 记忆体检
        val tabs = listOf(
            "当前生效 (${activeMemories.size})",
            "待确认 (${pendingProposals.size})",
            "变更记录 (${changeLogs.size})",
            "记忆体检 (${hygieneReport.totalCount})",
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            tabs.forEachIndexed { idx, title ->
                FilterChip(
                    selected = sectionTab == idx,
                    onClick = { sectionTab = idx },
                    label = { Text(title, maxLines = 1) },
                )
            }
        }

        // Category filter only applies to 当前生效
        if (sectionTab == 0) {
            val categoryOptions = listOf("" to "全部类型") + MemoryCategory.entries.map { it.code to it.label }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                categoryOptions.forEach { (code, title) ->
                    FilterChip(
                        selected = categoryFilter == code,
                        onClick = { categoryFilter = code },
                        label = { Text(title, maxLines = 1) },
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Pending shortcut banner when viewing 当前生效
            if (sectionTab == 0 && pendingProposals.isNotEmpty()) {
                item(key = "pending_banner") {
                    Surface(
                        color = TodayPalette.Warning.container,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, TodayPalette.Warning.border),
                        modifier = Modifier.fillMaxWidth().clickable { sectionTab = 1 },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "有 ${pendingProposals.size} 条待确认的记忆建议",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.Warning.text,
                                fontWeight = FontWeight.Medium,
                            )
                            Text("去查看 ›", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Warning.text, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            item(key = "scope_notice") {
                Surface(
                    color = TodayPalette.CardSoft,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("删除、纠正与召回边界说明", style = MaterialTheme.typography.labelMedium, color = TodayPalette.InkSecondary, fontWeight = FontWeight.Medium)
                            TextButton(
                                onClick = { showDeletionScope = !showDeletionScope },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                            ) { Text(if (showDeletionScope) "收起" else "查看说明", style = MaterialTheme.typography.labelMedium) }
                        }
                        if (showDeletionScope) {
                            Text(
                                MemoryTaxonomy.deletionScopeNotice(),
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.InkSecondary,
                                modifier = Modifier.padding(bottom = 6.dp),
                            )
                        } else if (sectionTab == 2) {
                            Text(
                                "仅每份文档的「最近一次改动」支持一键撤销；撤销会把该文档恢复到改动前，点按钮后先核对范围再确认。",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.Muted,
                                modifier = Modifier.padding(bottom = 6.dp),
                            )
                        }
                    }
                }
            }

            when (sectionTab) {
                0 -> {
                    if (filteredActive.isEmpty()) {
                        item(key = "empty_active") {
                            EmptyMemoryCard(
                                if (activeMemories.isEmpty()) "当前没有生效的长期记忆。在对话中明确说「记住…」或在待确认中保存后，会按条显示在这里。"
                                else "当前类型下没有生效记忆。"
                            )
                        }
                    } else {
                        items(filteredActive, key = { it.str("id") }) { item ->
                            ActiveMemoryCard(
                                item = item,
                                busy = m.busy,
                                onEdit = {
                                    editingActive = item
                                    editDraft = LibraryPresentation.cleanMemoryText(item.str("text"))
                                },
                                onDeactivate = { deactivatingActive = item },
                                onOpenFile = { onOpenFile(item.str("path")) },
                            )
                        }
                    }
                }

                1 -> {
                    if (pendingProposals.isEmpty()) {
                        item(key = "empty_pending") {
                            EmptyMemoryCard("当前没有待确认的记忆建议。助理推测但你未明确要求记住的信息，会先放在这里等你确认。")
                        }
                    } else {
                        items(pendingProposals, key = { it.str("id") }) { item ->
                            PendingProposalCard(
                                item = item,
                                busy = m.busy,
                                onConfirm = { m.proposal(item.str("id"), true) },
                                onReject = { m.proposal(item.str("id"), false) },
                                onOpenFile = { onOpenFile(item.str("path")) },
                            )
                        }
                    }
                }

                2 -> {
                    if (changeLogs.isEmpty()) {
                        item(key = "empty_logs") {
                            EmptyMemoryCard("还没有记忆变更记录。")
                        }
                    } else {
                        items(changeLogs, key = { it.str("id") }) { item ->
                            ChangeLogCard(
                                item = item,
                                busy = m.busy,
                                onRequestUndo = { undoingRecord = item },
                                onOpenFile = { onOpenFile(item.str("path")) },
                            )
                        }
                    }
                }

                else -> {
                    item(key = "hygiene_controls") {
                        Surface(
                            color = TodayPalette.CardPure,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("临时记忆超期阈值", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Ink, fontWeight = FontWeight.Medium)
                                    if (ignoredIds.isNotEmpty()) {
                                        TextButton(
                                            onClick = {
                                                hygienePrefs.clearIgnored()
                                                ignoredIds = emptySet()
                                            },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        ) { Text("恢复已忽略 (${ignoredIds.size})", style = MaterialTheme.typography.labelMedium) }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(7, 14, 30).forEach { days ->
                                        FilterChip(
                                            selected = thresholdDays == days,
                                            onClick = {
                                                thresholdDays = days
                                                hygienePrefs.setThresholdDays(days)
                                            },
                                            label = { Text("${days} 天") },
                                        )
                                    }
                                }
                                Text(
                                    "0 Token 本地扫描：超期临时记忆 ${hygieneReport.expiredTemporary.size} · 相似重复 ${hygieneReport.duplicates.size} · 潜在冲突 ${hygieneReport.conflicts.size}。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TodayPalette.Muted,
                                )
                            }
                        }
                    }

                    val batchTargets = (hygieneReport.expiredTemporary + hygieneReport.duplicates)
                        .distinctBy { it.path to it.text }
                    if (batchTargets.isNotEmpty()) {
                        item(key = "hygiene_batch") {
                            Surface(
                                color = TodayPalette.Warning.container,
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, TodayPalette.Warning.border),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        "共 ${batchTargets.size} 条超期或重复记忆可一键归档",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TodayPalette.Warning.text,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        onClick = { confirmBatchArchive = batchTargets },
                                        enabled = !m.busy,
                                    ) {
                                        Text("一键归档", color = TodayPalette.Warning.text, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }

                    if (hygieneReport.totalCount == 0) {
                        item(key = "empty_hygiene") {
                            EmptyMemoryCard("当前记忆库状态很整洁，暂未发现超过 ${thresholdDays} 天的临时上下文、高度相似重复或立场冲突记忆。")
                        }
                    } else {
                        items(hygieneReport.allItems, key = { it.id }) { hItem ->
                            val activeMatch = remember(activeMemories, hItem) {
                                activeMemories.firstOrNull { it.str("path") == hItem.path && it.str("text") == hItem.text }
                            }
                            MemoryHygieneCard(
                                item = hItem,
                                busy = m.busy,
                                onDeactivate = {
                                    deactivatingActive = activeMatch ?: kotlinx.serialization.json.buildJsonObject {
                                        put("path", kotlinx.serialization.json.JsonPrimitive(hItem.path))
                                        put("text", kotlinx.serialization.json.JsonPrimitive(hItem.text))
                                    }
                                },
                                onEdit = {
                                    editingActive = activeMatch ?: kotlinx.serialization.json.buildJsonObject {
                                        put("path", kotlinx.serialization.json.JsonPrimitive(hItem.path))
                                        put("text", kotlinx.serialization.json.JsonPrimitive(hItem.text))
                                    }
                                    editDraft = hItem.cleanText
                                },
                                onOpenFile = { onOpenFile(hItem.path) },
                                onIgnore = {
                                    hygienePrefs.ignore(hItem.id)
                                    ignoredIds = hygienePrefs.ignoredIds()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyMemoryCard(message: String) {
    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = TodayPalette.Muted,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveMemoryCard(
    item: JsonObject,
    busy: Boolean,
    onEdit: () -> Unit,
    onDeactivate: () -> Unit,
    onOpenFile: () -> Unit,
) {
    val categoryLabel = item.str("memory_category_label").ifBlank { "个人事实" }
    val displayText = LibraryPresentation.cleanMemoryText(item.str("text"))
    val docLabel = LibraryPresentation.formatFriendlyPath(item.str("path"))
    val compactTime = LibraryPresentation.formatCompactTime(item.str("created_at"))
    val sourceLabel = LibraryPresentation.formatFriendlySource(item.str("source"))
    val metaLine = listOf(docLabel, sourceLabel, compactTime).filter { it.isNotBlank() }.joinToString(" · ")

    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusBadge(categoryLabel, TodayPalette.Running)
                if (metaLine.isNotBlank()) {
                    Text(
                        metaLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Text(
                text = displayText,
                style = MaterialTheme.typography.bodyLarge,
                color = TodayPalette.Ink,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = onEdit,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                ) { Text("修改") }
                TextButton(
                    onClick = onDeactivate,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                ) { Text("停用") }
                TextButton(
                    onClick = onOpenFile,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                ) { Text("原文") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PendingProposalCard(
    item: JsonObject,
    busy: Boolean,
    onConfirm: () -> Unit,
    onReject: () -> Unit,
    onOpenFile: () -> Unit,
) {
    val docStatus = item.str("document_status")
    val conflict = item.str("proposal_conflict") == "true"
    val preview = LibraryPresentation.cleanMemoryText(
        item.str("action_summary").ifBlank { item.str("input_content").ifBlank { item.str("content") } }
    )
    val metaLine = listOf(
        LibraryPresentation.formatFriendlyPath(item.str("path")),
        LibraryPresentation.formatFriendlySource(item.str("source")),
    ).filter { it.isNotBlank() }.joinToString(" · ")

    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, if (conflict) TodayPalette.Danger.border else TodayPalette.Warning.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusBadge(item.str("memory_category_label").ifBlank { "个人事实" }, TodayPalette.Running)
                StatusBadge(if (conflict) "已过期建议" else "待确认", if (conflict) TodayPalette.Danger else TodayPalette.Warning)
            }

            Text(preview, style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink, maxLines = 5, overflow = TextOverflow.Ellipsis)

            if (metaLine.isNotBlank()) {
                Text(metaLine, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

            if (conflict) {
                Surface(color = TodayPalette.Danger.container, shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, TodayPalette.Danger.border)) {
                    Text("原文后续已变化，此旧建议不可直接覆盖；可查看原文或忽略。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Danger.text, modifier = Modifier.padding(10.dp))
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onConfirm, enabled = !busy && item.str("can_apply") == "true") { Text("确认保存") }
                if (docStatus != "absent") TextButton(onClick = onOpenFile, enabled = !busy) { Text("查看原文") }
                TextButton(onClick = onReject, enabled = !busy) { Text("忽略") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChangeLogCard(
    item: JsonObject,
    busy: Boolean,
    onRequestUndo: () -> Unit,
    onOpenFile: () -> Unit,
) {
    val status = item.str("status")
    val docStatus = item.str("document_status")
    val actionKind = item.str("action_kind")
    val canUndo = item.str("can_undo") == "true"
    val supersededSummary = LibraryPresentation.cleanMemoryText(item.str("superseded_summary"))
    val compactTime = LibraryPresentation.formatCompactTime(item.str("created_at"))
    val sourceLabel = LibraryPresentation.formatFriendlySource(item.str("source"))
    val summaryText = LibraryPresentation.cleanMemoryText(
        item.str("action_summary").ifBlank { item.str("input_content").ifBlank { item.str("content") } }
    )

    val (badgeLabel, badgeTone) = when {
        status == "undone" -> "已撤销" to TodayPalette.Neutral
        status == "rejected" -> "已忽略" to TodayPalette.Neutral
        actionKind == "expire" -> "停用移出" to TodayPalette.Warning
        actionKind == "correct" -> "手工修改" to TodayPalette.Running
        actionKind == "update" -> "更新替换" to TodayPalette.Success
        actionKind == "clean" -> "整理重复" to TodayPalette.Running
        else -> "新增保存" to TodayPalette.Success
    }

    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusBadge(badgeLabel, badgeTone)
                    if (canUndo) StatusBadge("最近一次改动", TodayPalette.Running)
                }
                Text(LibraryPresentation.formatFriendlyPath(item.str("path")), style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary)
            }

            Text(
                text = summaryText,
                style = MaterialTheme.typography.bodyMedium,
                color = TodayPalette.Ink,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )

            if (supersededSummary.isNotBlank()) {
                Surface(
                    color = TodayPalette.CardSoft,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "旧内容已移入历史区：$supersededSummary",
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.InkSecondary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }

            val metaLine = listOf(compactTime, sourceLabel).filter { it.isNotBlank() }.joinToString(" · ")
            if (metaLine.isNotBlank()) {
                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (docStatus != "absent") {
                    TextButton(onClick = onOpenFile, enabled = !busy) { Text("查看原文") }
                }
                if (canUndo) {
                    TextButton(onClick = onRequestUndo, enabled = !busy) { Text("撤销本次改动") }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoryHygieneCard(
    item: MemoryHygieneItem,
    busy: Boolean,
    onDeactivate: () -> Unit,
    onEdit: () -> Unit,
    onOpenFile: () -> Unit,
    onIgnore: () -> Unit,
) {
    val badgeTone = when (item.kind) {
        MemoryHygieneKind.EXPIRED_TEMPORARY -> TodayPalette.Warning
        MemoryHygieneKind.SIMILAR_DUPLICATE -> TodayPalette.Running
        MemoryHygieneKind.POTENTIAL_CONFLICT -> TodayPalette.Danger
    }
    val metaLine = listOfNotNull(
        LibraryPresentation.formatFriendlyPath(item.path),
        item.ageDays?.let { if (it == 0L) "今天" else "${it} 天前" },
    ).joinToString(" · ")

    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, badgeTone.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                StatusBadge(item.kind.label, badgeTone)
                Text(metaLine, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                item.cleanText,
                style = MaterialTheme.typography.bodyMedium,
                color = TodayPalette.Ink,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            Text(item.reason, style = MaterialTheme.typography.labelSmall, color = badgeTone.text)
            if (item.counterpartCleanText.isNotBlank()) {
                val counterpartPrefix = if (item.kind == MemoryHygieneKind.SIMILAR_DUPLICATE) "保留对照" else "冲突对照"
                val counterpartLoc = LibraryPresentation.formatFriendlyPath(item.counterpartPath)
                Surface(
                    color = TodayPalette.CardSoft,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "$counterpartPrefix（$counterpartLoc）：${item.counterpartCleanText}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.InkSecondary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onDeactivate, enabled = !busy) { Text("移入历史区") }
                TextButton(onClick = onEdit, enabled = !busy) { Text("去编辑") }
                TextButton(onClick = onOpenFile, enabled = !busy) { Text("查看原文") }
                TextButton(onClick = onIgnore, enabled = !busy) { Text("忽略") }
            }
        }
    }
}
