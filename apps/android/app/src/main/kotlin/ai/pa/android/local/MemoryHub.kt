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
    val activeMemories = remember(m.data) { m.data.rows("active_memories") }
    val allProposals = remember(m.data) { m.data.rows("proposals").reversed() }
    val pendingProposals = remember(allProposals) { allProposals.filter { it.str("status") == "pending" } }
    val changeLogs = remember(allProposals) { allProposals.filter { it.str("status") != "pending" } }

    var sectionTab by rememberSaveable { mutableIntStateOf(0) } // 0=当前生效 1=待确认 2=变更记录
    var categoryFilter by rememberSaveable { mutableStateOf("") } // ""=全部 or fact/preference/goal/temporary
    var showDeletionScope by rememberSaveable { mutableStateOf(false) }

    var editingActive by remember { mutableStateOf<JsonObject?>(null) }
    var editDraft by remember { mutableStateOf("") }
    var deactivatingActive by remember { mutableStateOf<JsonObject?>(null) }
    var undoingRecord by remember { mutableStateOf<JsonObject?>(null) }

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
                        "保存后，原内容会移入「${target.str("path")}」底部的「已更新 / 历史记录」，立即不再参与模型回答；新内容作为当前生效记忆。",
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
                    enabled = !m.busy && editDraft.isNotBlank() && editDraft.trim() != target.str("text").trim(),
                ) { Text("确认修改") }
            },
            dismissButton = {
                TextButton(onClick = { editingActive = null }) { Text("取消") }
            },
        )
    }

    deactivatingActive?.let { target ->
        AlertDialog(
            onDismissRequest = { deactivatingActive = null },
            title = { Text("停用这条记忆？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "「${target.str("text")}」会移入「${target.str("path")}」底部的「已更新 / 历史记录」，立即停止参与模型回答。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.Ink,
                    )
                    Text(
                        "说明：仅移出当前生效区，原文底部可回看演变记录；历史聊天与已导出的旧备份不受影响。",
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

        // Primary 3-tab selector: 当前生效 / 待确认 / 变更记录
        val tabs = listOf(
            "当前生效 (${activeMemories.size})",
            "待确认 (${pendingProposals.size})",
            "变更记录 (${changeLogs.size})",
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
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("删除、纠正与召回边界说明", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Ink, fontWeight = FontWeight.SemiBold)
                            TextButton(
                                onClick = { showDeletionScope = !showDeletionScope },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) { Text(if (showDeletionScope) "收起" else "查看说明") }
                        }
                        if (showDeletionScope) {
                            Text(
                                MemoryTaxonomy.deletionScopeNotice(),
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.InkSecondary,
                            )
                        } else {
                            Text(
                                when (sectionTab) {
                                    2 -> "仅每份文档的「最近一次改动」支持一键撤销；撤销会把该文档恢复到改动前，点按钮后先核对范围再确认。"
                                    else -> "日常点「修改」或「停用」即可管理当前记忆；旧内容移入文档历史区且不再用于回答。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.Muted,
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
                                    editDraft = item.str("text")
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

                else -> {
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
    val scopeLabel = item.str("scope_label").ifBlank { MemoryTaxonomy.scopeLabel(item.str("path")) }
    val createdAt = item.str("created_at")
    val source = item.str("source")

    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusBadge(categoryLabel, TodayPalette.Running)
                StatusBadge(scopeLabel, TodayPalette.Neutral)
            }

            Text(
                text = item.str("text"),
                style = MaterialTheme.typography.bodyLarge,
                color = TodayPalette.Ink,
            )

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "文档：${item.str("path")}" + if (createdAt.isNotBlank()) " · $createdAt" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.Primary,
                )
                if (source.isNotBlank()) {
                    Text(
                        "来源：$source",
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                TextButton(onClick = onEdit, enabled = !busy) { Text("修改") }
                TextButton(onClick = onDeactivate, enabled = !busy) { Text("停用") }
                TextButton(onClick = onOpenFile, enabled = !busy) { Text("查看原文") }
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
    val preview = item.str("action_summary").ifBlank { item.str("input_content").ifBlank { item.str("content") } }

    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, if (conflict) TodayPalette.Danger.border else TodayPalette.Warning.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusBadge(item.str("memory_category_label").ifBlank { "个人事实" }, TodayPalette.Running)
                StatusBadge(if (conflict) "已过期建议" else "待确认", if (conflict) TodayPalette.Danger else TodayPalette.Warning)
                StatusBadge(item.str("scope_label").ifBlank { MemoryTaxonomy.scopeLabel(item.str("path")) }, TodayPalette.Neutral)
            }

            Text(preview, style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink, maxLines = 6, overflow = TextOverflow.Ellipsis)

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("目标文档：${item.str("path")}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary)
                Text("来源：${item.str("source")}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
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
    val supersededSummary = item.str("superseded_summary")
    val createdAt = item.str("created_at")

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
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusBadge(badgeLabel, badgeTone)
                    if (canUndo) StatusBadge("最近一次改动", TodayPalette.Running)
                }
                Text(item.str("path"), style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary)
            }

            Text(
                text = item.str("action_summary").ifBlank { item.str("input_content").ifBlank { item.str("content") } },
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

            Text(
                text = listOfNotNull(
                    createdAt.takeIf { it.isNotBlank() },
                    item.str("source").takeIf { it.isNotBlank() }?.let { "来源：$it" },
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = TodayPalette.Muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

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
