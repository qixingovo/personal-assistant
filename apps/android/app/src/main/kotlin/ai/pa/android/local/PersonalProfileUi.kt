package ai.pa.android.local

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PersonalDraftEntryCard(draft: PersonalDraft, onClick: () -> Unit) {
    Card(onClick = onClick, colors = CardDefaults.cardColors(containerColor = TodayPalette.Warning.container), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("待确认提取 · ${draft.facts.size} 条字段 / ${draft.awards.size} 条获奖", color = TodayPalette.Warning.text, fontWeight = FontWeight.SemiBold)
            Text("来源：${draft.sourceLabel}。尚未进入正式资料或用于填表。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
        }
    }
}

@Composable
internal fun PersonalDraftDialog(
    draft: PersonalDraft,
    personal: PersonalStore,
    busy: Boolean,
    onConfirm: (Set<Int>, Set<Int>) -> Unit,
    onDismissDraft: () -> Unit,
    onClose: () -> Unit,
    onConfirmWithEdits: ((List<ProfileFactCandidate>, List<AwardCandidate>, Set<Int>, Set<Int>) -> Unit)? = null,
) {
    val editableFacts = remember(draft.id) { mutableStateListOf<ProfileFactCandidate>().also { it.addAll(draft.facts) } }
    val editableAwards = remember(draft.id) { mutableStateListOf<AwardCandidate>().also { it.addAll(draft.awards) } }
    val selectedFacts = remember(draft.id) { mutableStateListOf<Int>().also { it.addAll(draft.facts.indices) } }
    val selectedAwards = remember(draft.id) { mutableStateListOf<Int>().also { it.addAll(draft.awards.indices) } }
    val editingFactRows = remember(draft.id) { mutableStateMapOf<Int, Boolean>() }
    val editingAwardRows = remember(draft.id) { mutableStateMapOf<Int, Boolean>() }
    val existing by produceState<Map<String, String>>(emptyMap(), draft.id) { value = withContext(Dispatchers.IO) { personal.confirmedFacts() } }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("核对后确认入库") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("仅勾选项会保存。来源和佐证用于核对，可点「编辑」微调字段；草稿不会自动用于填表。",
                        style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                }
                items(editableFacts.size) { index ->
                    val fact = editableFacts[index]
                    val conflict = existing[fact.field].orEmpty().let { it.isNotBlank() && it.replace(Regex("\\s"), "") != fact.value.replace(Regex("\\s"), "") }
                    val rowEditing = editingFactRows[index] == true
                    CandidateRow(
                        selected = index in selectedFacts,
                        title = "${fact.field}：${fact.value}",
                        subtitle = buildString {
                            append("置信度 ${(fact.confidence * 100).toInt()}%\n来源：${fact.source}")
                            if(fact.evidenceIds.isNotEmpty()) append("\n佐证：${fact.evidenceIds.joinToString("、")}")
                            if(conflict) append("\n冲突：已保存为「${existing[fact.field]}」，请取消勾选并先核对原文。")
                        },
                        warning = conflict || fact.confidence < 0.65,
                        editing = rowEditing,
                        onToggleEdit = if (onConfirmWithEdits != null) ({ editingFactRows[index] = !rowEditing }) else null,
                        editContent = {
                            OutlinedTextField(
                                value = fact.field,
                                onValueChange = { editableFacts[index] = fact.copy(field = it) },
                                label = { Text("字段名") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = fact.value,
                                onValueChange = { editableFacts[index] = fact.copy(value = it) },
                                label = { Text("字段值") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                    ) { if(index in selectedFacts) selectedFacts.remove(index) else selectedFacts.add(index) }
                }
                items(editableAwards.size) { index ->
                    val award = editableAwards[index]
                    val rowEditing = editingAwardRows[index] == true
                    CandidateRow(
                        selected = index in selectedAwards,
                        title = award.title,
                        subtitle = buildString {
                            append(listOf(award.date, award.level, award.issuer, award.recipient).filter { it.isNotBlank() }.joinToString(" · "))
                            append("\n置信度 ${(award.confidence * 100).toInt()}%\n来源：${award.source}")
                            append(if(award.evidenceIds.isEmpty()) "\n佐证：未可靠关联" else "\n佐证：${award.evidenceIds.joinToString("、")}")
                        },
                        warning = award.confidence < 0.65 || award.evidenceIds.isEmpty(),
                        editing = rowEditing,
                        onToggleEdit = if (onConfirmWithEdits != null) ({ editingAwardRows[index] = !rowEditing }) else null,
                        editContent = {
                            OutlinedTextField(
                                value = award.title,
                                onValueChange = { editableAwards[index] = award.copy(title = it) },
                                label = { Text("奖项名称") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = award.level,
                                onValueChange = { editableAwards[index] = award.copy(level = it) },
                                label = { Text("获奖级别（如 国家级 / 省级 / 二等奖）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = award.issuer,
                                onValueChange = { editableAwards[index] = award.copy(issuer = it) },
                                label = { Text("颁发机构") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = award.date,
                                onValueChange = { editableAwards[index] = award.copy(date = it) },
                                label = { Text("获奖日期（如 2026-11）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = award.recipient,
                                onValueChange = { editableAwards[index] = award.copy(recipient = it) },
                                label = { Text("获奖人") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = award.description,
                                onValueChange = { editableAwards[index] = award.copy(description = it) },
                                label = { Text("补充说明（团队/组别/编号）") },
                                maxLines = 2,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                    ) { if(index in selectedAwards) selectedAwards.remove(index) else selectedAwards.add(index) }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && (selectedFacts.isNotEmpty() || selectedAwards.isNotEmpty()),
                onClick = {
                    val edited = editableFacts.toList() != draft.facts || editableAwards.toList() != draft.awards
                    if (edited && onConfirmWithEdits != null) {
                        onConfirmWithEdits(editableFacts.toList(), editableAwards.toList(), selectedFacts.toSet(), selectedAwards.toSet())
                    } else {
                        onConfirm(selectedFacts.toSet(), selectedAwards.toSet())
                    }
                }) { Text("确认勾选入库") }
        },
        dismissButton = {
            Row {
                TextButton(enabled = !busy, onClick = onDismissDraft) { Text("舍弃草稿") }
                TextButton(onClick = onClose) { Text("稍后") }
            }
        },
    )
}

@Composable
private fun CandidateRow(
    selected: Boolean,
    title: String,
    subtitle: String,
    warning: Boolean,
    editing: Boolean = false,
    onToggleEdit: (() -> Unit)? = null,
    editContent: (@Composable () -> Unit)? = null,
    onToggle: () -> Unit,
) {
    Surface(
        color = if(warning) TodayPalette.Warning.container else TodayPalette.CardSoft,
        shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.Top) {
            Checkbox(checked = selected, onCheckedChange = { onToggle() })
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, color = TodayPalette.Ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    if (onToggleEdit != null) {
                        TextButton(
                            onClick = onToggleEdit,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.defaultMinSize(minHeight = 28.dp),
                        ) { Text(if (editing) "完成" else "编辑", fontSize = 12.sp) }
                    }
                }
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = if(warning) TodayPalette.Warning.text else TodayPalette.Muted)
                if (editing && editContent != null) {
                    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        editContent()
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChatPersonalDraftCard(
    draft: PersonalDraft,
    attachmentStore: AttachmentStore,
    busy: Boolean,
    onQuickConfirm: (Set<Int>, Set<Int>) -> Unit,
    onOpenEditor: () -> Unit,
    onDismissDraft: () -> Unit,
    onOpenAwards: () -> Unit,
) {
    val modifier = Modifier.fillMaxWidth(0.92f).padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 6.dp)
    when (draft.status) {
        "confirmed" -> Surface(
            modifier = modifier,
            color = TodayPalette.Success.container,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, TodayPalette.Success.border),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "✓ 已入库至「获奖与佐证 / 个人资料」",
                    color = TodayPalette.Success.text,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onOpenAwards,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.defaultMinSize(minHeight = 30.dp),
                ) { Text("查看获奖库 ›", fontSize = 12.sp) }
            }
        }
        "dismissed" -> Surface(
            modifier = modifier,
            color = TodayPalette.CardSoft,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, TodayPalette.BorderSoft),
        ) {
            Text(
                text = "已舍弃本次提取草稿",
                color = TodayPalette.Muted,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        else -> {
            val selectedFacts = remember(draft.id) { mutableStateListOf<Int>().also { it.addAll(draft.facts.indices) } }
            val selectedAwards = remember(draft.id) { mutableStateListOf<Int>().also { it.addAll(draft.awards.indices) } }
            val evidenceIds = remember(draft.id) {
                (draft.awards.flatMap { it.evidenceIds } + draft.facts.flatMap { it.evidenceIds }).distinct()
            }
            val evidenceNames by produceState<List<String>>(emptyList(), evidenceIds) {
                value = withContext(Dispatchers.IO) {
                    evidenceIds.mapNotNull { id -> runCatching { attachmentStore.get(id).name }.getOrNull() }
                }
            }
            Surface(
                modifier = modifier,
                color = TodayPalette.CardPure,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, TodayPalette.Warning.border),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "待确认入库 · ${draft.awards.size} 项获奖 / ${draft.facts.size} 项资料",
                            color = TodayPalette.Warning.text,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (evidenceNames.isNotEmpty()) "已挂 ${evidenceNames.size} 份佐证" else "未关联佐证",
                            color = if (evidenceNames.isNotEmpty()) TodayPalette.Primary else TodayPalette.Muted,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    draft.awards.forEachIndexed { idx, award ->
                        Surface(
                            color = TodayPalette.CardSoft,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth().clickable {
                                if (idx in selectedAwards) selectedAwards.remove(idx) else selectedAwards.add(idx)
                            },
                        ) {
                            Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.Top) {
                                Checkbox(
                                    checked = idx in selectedAwards,
                                    onCheckedChange = {
                                        if (idx in selectedAwards) selectedAwards.remove(idx) else selectedAwards.add(idx)
                                    },
                                )
                                Column(Modifier.weight(1f).padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(award.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                    val meta = listOf(award.level, award.date, award.issuer, award.recipient).filter { it.isNotBlank() }.joinToString(" · ")
                                    if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                                    if (award.description.isNotBlank()) {
                                        Text(award.description, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                    draft.facts.forEachIndexed { idx, fact ->
                        Surface(
                            color = TodayPalette.CardSoft,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth().clickable {
                                if (idx in selectedFacts) selectedFacts.remove(idx) else selectedFacts.add(idx)
                            },
                        ) {
                            Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = idx in selectedFacts,
                                    onCheckedChange = {
                                        if (idx in selectedFacts) selectedFacts.remove(idx) else selectedFacts.add(idx)
                                    },
                                )
                                Text(
                                    text = "${fact.field}：${fact.value}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TodayPalette.Ink,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                    if (evidenceNames.isNotEmpty()) {
                        Text(
                            text = "佐证文件：${evidenceNames.joinToString("、")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = TodayPalette.Muted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    HorizontalDivider(color = TodayPalette.BorderSoft)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = { onQuickConfirm(selectedFacts.toSet(), selectedAwards.toSet()) },
                            enabled = !busy && (selectedFacts.isNotEmpty() || selectedAwards.isNotEmpty()),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                        ) { Text("确认入库", fontSize = 13.sp) }
                        OutlinedButton(
                            onClick = onOpenEditor,
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                        ) { Text("修改字段", fontSize = 13.sp) }
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = onDismissDraft,
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.defaultMinSize(minHeight = 34.dp),
                        ) { Text("忽略", fontSize = 12.sp, color = TodayPalette.Muted) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AwardIndexView(
    m: LocalViewModel,
    reviewDraft: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by remember { mutableStateOf("") }
    var evidenceFilter by remember { mutableStateOf(0) }
    var showSource by remember { mutableStateOf(false) }
    var expandedAwardPath by remember { mutableStateOf<String?>(null) }
    var exportedAwardAsset by remember { mutableStateOf<AttachmentAsset?>(null) }
    val exportAwardLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val asset = exportedAwardAsset
        if (uri != null && asset != null) m.exportAttachment(asset, uri)
    }
    val awards by produceState<List<AwardRecord>>(emptyList(), m.content, m.personalDrafts.size) {
        value = withContext(Dispatchers.IO) { runCatching { m.runtime.personalStore.listAwards() }.getOrDefault(emptyList()) }
    }
    val filtered = awards.filter { record ->
        (query.isBlank() || "${record.title} ${record.level} ${record.issuer} ${record.date}".contains(query, true)) &&
            (evidenceFilter == 0 || evidenceFilter == 1 && record.evidenceIds.isNotEmpty() || evidenceFilter == 2 && record.evidenceIds.isEmpty())
    }
    LazyColumn(modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(m.personalDrafts, key = { it.id }) { draft -> PersonalDraftEntryCard(draft) { reviewDraft(draft.id) } }
        item {
            OutlinedTextField(query, { query = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("搜索奖项、级别或颁发方") })
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(evidenceFilter == 0, { evidenceFilter = 0 }, label = { Text("全部") })
                FilterChip(evidenceFilter == 1, { evidenceFilter = 1 }, label = { Text("有佐证") })
                FilterChip(evidenceFilter == 2, { evidenceFilter = 2 }, label = { Text("缺佐证") })
                Spacer(Modifier.weight(1f))
                if (awards.isNotEmpty()) {
                    TextButton(
                        onClick = { m.exportConfirmedAwardsXlsx { exportedAwardAsset = it } },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("导出 Excel") }
                }
            }
        }
        items(filtered, key = { it.path }) { award ->
            val expanded = expandedAwardPath == award.path
            Card(colors = CardDefaults.cardColors(containerColor = TodayPalette.CardPure), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(award.title, color = TodayPalette.Ink, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(listOf(award.date.ifBlank { "未记录日期" }, award.level, award.issuer).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if(award.evidenceIds.isNotEmpty()) {
                            TextButton(onClick = { expandedAwardPath = if(expanded) null else award.path }) {
                                Text(if(expanded) "收起佐证" else "展开佐证（${award.evidenceIds.size}）")
                            }
                        } else {
                            Text("未关联佐证", Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall, color = TodayPalette.Warning.text)
                        }
                        androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                        TextButton(onClick = { m.openFile(award.path) }) { Text("详情") }
                    }
                    if(expanded) AwardEvidenceList(m, award.evidenceIds)
                }
            }
        }
        if(filtered.isEmpty()) item { Text(if(awards.isEmpty()) "暂无已确认获奖。可从聊天或附件预览发起提取，再在这里确认。" else "没有匹配结果", color = TodayPalette.Muted) }
        item {
            Text("备份提示：资料 ZIP 只包含 Markdown，不包含待确认草稿和附件原件；重要佐证请用“导出副本”另行备份。",
                style = MaterialTheme.typography.bodySmall, color = TodayPalette.Warning.text)
        }
        item { TextButton(onClick = { showSource = !showSource }) { Text(if(showSource) "收起 Wiki Markdown" else "查看 Wiki Markdown 与手写区") } }
        if(showSource) item {
            Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(12.dp)) {
                SelectionContainer(Modifier.padding(14.dp)) { Text(m.content, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink) }
            }
        }
    }
    exportedAwardAsset?.let { asset ->
        AttachmentPreviewDialog(
            asset = asset,
            store = m.runtime.attachmentStore,
            onDismiss = { exportedAwardAsset = null },
            onExport = { exportAwardLauncher.launch(asset.name) },
        )
    }
}

@Composable
internal fun AwardEvidencePanel(m: LocalViewModel, content: String) {
    val ids = remember(content) { Regex("\\[\\[attachment:([a-zA-Z0-9-]+)\\|").findAll(content).map { it.groupValues[1] }.distinct().toList() }
    if(ids.isNotEmpty()) AwardEvidenceList(m, ids)
}

@Composable
private fun AwardEvidenceList(m: LocalViewModel, ids: List<String>) {
    val assets by produceState<List<AttachmentAsset>>(emptyList(), ids) {
        value = withContext(Dispatchers.IO) { ids.mapNotNull { runCatching { m.runtime.attachmentStore.get(it) }.getOrNull() } }
    }
    var viewing by remember { mutableStateOf<AttachmentAsset?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val asset = viewing
        if(uri != null && asset != null) m.exportAttachment(asset, uri)
    }
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("佐证材料", color = TodayPalette.Ink, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
        assets.forEach { asset ->
            Surface(color = TodayPalette.PrimaryContainer, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth().clickable { viewing = asset }) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(asset.name, color = TodayPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${asset.kind.label} · 点击查看或导出", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                    }
                    Text("查看", color = TodayPalette.Primary)
                }
            }
        }
        if(assets.size < ids.size) Text("部分佐证文件已缺失；索引仍保留，请重新添加原材料。", color = TodayPalette.Danger.text, style = MaterialTheme.typography.bodySmall)
    }
    viewing?.let { asset -> AttachmentPreviewDialog(asset, store = m.runtime.attachmentStore, onDismiss = { viewing = null }, onExport = { export.launch(asset.name) }) }
}
