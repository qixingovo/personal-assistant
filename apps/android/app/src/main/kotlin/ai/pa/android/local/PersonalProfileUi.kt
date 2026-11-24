package ai.pa.android.local

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
) {
    val selectedFacts = remember(draft.id) { mutableStateListOf<Int>().also { it.addAll(draft.facts.indices) } }
    val selectedAwards = remember(draft.id) { mutableStateListOf<Int>().also { it.addAll(draft.awards.indices) } }
    val existing by produceState<Map<String, String>>(emptyMap(), draft.id) { value = withContext(Dispatchers.IO) { personal.confirmedFacts() } }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("核对后确认入库") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("仅勾选项会保存。来源和佐证用于核对；低置信度或冲突内容请取消勾选。草稿不会自动用于填表。",
                        style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                }
                items(draft.facts.size) { index ->
                    val fact = draft.facts[index]
                    val conflict = existing[fact.field].orEmpty().let { it.isNotBlank() && it.replace(Regex("\\s"), "") != fact.value.replace(Regex("\\s"), "") }
                    CandidateRow(
                        selected = index in selectedFacts,
                        title = "${fact.field}：${fact.value}",
                        subtitle = buildString {
                            append("置信度 ${(fact.confidence * 100).toInt()}%\n来源：${fact.source}")
                            if(fact.evidenceIds.isNotEmpty()) append("\n佐证：${fact.evidenceIds.joinToString("、")}")
                            if(conflict) append("\n冲突：已保存为「${existing[fact.field]}」，请取消勾选并先核对原文。")
                        },
                        warning = conflict || fact.confidence < 0.65,
                    ) { if(index in selectedFacts) selectedFacts.remove(index) else selectedFacts.add(index) }
                }
                items(draft.awards.size) { index ->
                    val award = draft.awards[index]
                    CandidateRow(
                        selected = index in selectedAwards,
                        title = award.title,
                        subtitle = buildString {
                            append(listOf(award.date, award.level, award.issuer, award.recipient).filter { it.isNotBlank() }.joinToString(" · "))
                            append("\n置信度 ${(award.confidence * 100).toInt()}%\n来源：${award.source}")
                            append(if(award.evidenceIds.isEmpty()) "\n佐证：未可靠关联" else "\n佐证：${award.evidenceIds.joinToString("、")}")
                        },
                        warning = award.confidence < 0.65 || award.evidenceIds.isEmpty(),
                    ) { if(index in selectedAwards) selectedAwards.remove(index) else selectedAwards.add(index) }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && (selectedFacts.isNotEmpty() || selectedAwards.isNotEmpty()),
                onClick = { onConfirm(selectedFacts.toSet(), selectedAwards.toSet()) }) { Text("确认勾选入库") }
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
private fun CandidateRow(selected: Boolean, title: String, subtitle: String, warning: Boolean, onToggle: () -> Unit) {
    Surface(
        color = if(warning) TodayPalette.Warning.container else TodayPalette.CardSoft,
        shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.Top) {
            Checkbox(checked = selected, onCheckedChange = { onToggle() })
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, color = TodayPalette.Ink, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = if(warning) TodayPalette.Warning.text else TodayPalette.Muted)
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(evidenceFilter == 0, { evidenceFilter = 0 }, label = { Text("全部") })
                FilterChip(evidenceFilter == 1, { evidenceFilter = 1 }, label = { Text("有佐证") })
                FilterChip(evidenceFilter == 2, { evidenceFilter = 2 }, label = { Text("缺佐证") })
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
