package ai.pa.android.local

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val PRESET_SUBJECTS = listOf(
    "计网", "数据结构", "操作系统", "高数", "线代", "概率论",
    "马原", "毛概", "习思想", "英语", "大物", "Python", "C语言", "驾考",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DocumentKnowledgeBaseScreen(
    m: LocalViewModel,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val kbVersion by DocumentKbBus.version.collectAsState()
    val kb = remember(context) { DocumentKnowledgeBase(context) }

    val docs by produceState<List<KbIndexedDoc>>(emptyList(), kbVersion, m.data) {
        value = withContext(Dispatchers.IO) { kb.listIndexedDocs() }
    }

    var filterMode by remember { mutableStateOf("all") } // "all" | "enabled" | "subject:<name>"
    var query by remember { mutableStateOf("") }
    var editingSubjectFor by remember { mutableStateOf<KbIndexedDoc?>(null) }
    var previewingAsset by remember { mutableStateOf<AttachmentAsset?>(null) }
    var confirmingDelete by remember { mutableStateOf<KbIndexedDoc?>(null) }

    val activeSubject = filterMode.removePrefix("subject:").takeIf { filterMode.startsWith("subject:") }.orEmpty()
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            m.importFilesToKnowledgeBase(uris, defaultSubject = activeSubject)
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val asset = previewingAsset
        if (uri != null && asset != null) m.exportAttachment(asset, uri)
    }

    val snippetHits by produceState<Map<String, KbSearchSnippet>>(emptyMap(), query, kbVersion, docs.size) {
        val clean = query.trim()
        value = if (clean.isEmpty()) emptyMap()
        else withContext(Dispatchers.IO) { kb.searchKbDocs(clean) }
    }

    val subjects = remember(docs) { docs.mapNotNull { it.subject.takeIf(String::isNotBlank) }.distinct().sorted() }
    val cleanQuery = query.trim()
    val displayed = remember(docs, filterMode, cleanQuery, snippetHits) {
        docs.filter { doc ->
            val scopeOk = when {
                filterMode == "enabled" -> doc.enabled
                filterMode.startsWith("subject:") -> doc.subject.equals(filterMode.removePrefix("subject:"), ignoreCase = true)
                else -> true
            }
            val queryOk = cleanQuery.isEmpty() ||
                doc.asset.name.contains(cleanQuery, ignoreCase = true) ||
                doc.subject.contains(cleanQuery, ignoreCase = true) ||
                snippetHits.containsKey(doc.asset.id)
            scopeOk && queryOk
        }.let { list ->
            if (cleanQuery.isEmpty()) list
            else list.sortedByDescending { doc ->
                val nameBonus = if (doc.asset.name.contains(cleanQuery, true)) 200 else 0
                nameBonus + (snippetHits[doc.asset.id]?.score ?: 0)
            }
        }
    }

    BackHandler(onBack = onBack)

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("‹ 资料") }
            Text("文档与题库库", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
            TextButton(onClick = { importLauncher.launch(arrayOf("*/*")) }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text("＋ 导入文件")
            }
        }

        Surface(
            color = TodayPalette.CardPure,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, TodayPalette.BorderSoft),
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        ) {
            Text(
                "已启用的文档与题库会自动服务：① 对话跨文档引用问答 ② 全局放大镜正文检索 ③ 屏幕「答题模式」原题文本对齐与讲义辅助（已自动跳过 -已填写 个人申请表副本）。",
                style = MaterialTheme.typography.bodySmall,
                color = TodayPalette.Muted,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            )
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            label = { Text("在文档与题库正文中检索") },
            placeholder = { Text("输入题目关键词、概念或文件名…") },
        )

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = filterMode == "all",
                onClick = { filterMode = "all" },
                label = { Text("全部 (${docs.size})") },
            )
            FilterChip(
                selected = filterMode == "enabled",
                onClick = { filterMode = "enabled" },
                label = { Text("已启用 (${docs.count { it.enabled }})") },
            )
            subjects.forEach { subj ->
                FilterChip(
                    selected = filterMode == "subject:$subj",
                    onClick = { filterMode = "subject:$subj" },
                    label = { Text(subj) },
                )
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (displayed.isEmpty()) {
                item {
                    Surface(
                        color = TodayPalette.CardPure,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                if (docs.isEmpty()) "尚未导入可读文档或题库" else "没有符合条件的文档",
                                style = MaterialTheme.typography.titleSmall,
                                color = TodayPalette.Ink,
                            )
                            Text(
                                "点右上角「＋ 导入文件」即可批量导入 PDF、Word、Excel、PPT、CSV、TXT、Markdown 等复习课件与题库。",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.Muted,
                            )
                        }
                    }
                }
            } else {
                items(displayed, key = { it.asset.id }) { doc ->
                    val hit = snippetHits[doc.asset.id]
                    Surface(
                        color = TodayPalette.CardPure,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, if (doc.enabled) TodayPalette.BorderSubtle else TodayPalette.BorderSoft),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Surface(
                                    color = TodayPalette.PrimaryContainer,
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Text(
                                        DocumentFormatSupport.badge(doc.asset.name),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TodayPalette.Primary,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        doc.asset.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = TodayPalette.Ink,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val stats = listOfNotNull(
                                        doc.asset.pageCount.takeIf { it > 0 }?.let { "${it}页" },
                                        "${doc.asset.charCount} 字符",
                                        PhoneFilesConnector.formatSize(doc.asset.size),
                                        if (doc.autoExcluded && !doc.enabled) "自动排除填写副本" else null,
                                    ).joinToString(" · ")
                                    Text(stats, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                                }
                                Switch(
                                    checked = doc.enabled,
                                    onCheckedChange = { m.setKbDocEnabled(doc.asset.id, it) },
                                )
                            }

                            if (hit != null) {
                                Surface(
                                    color = TodayPalette.CardSoft,
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            "命中：${hit.locator}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TodayPalette.Primary,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            hit.excerpt,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TodayPalette.InkSecondary,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }

                            HorizontalDivider(color = TodayPalette.BorderSoft.copy(alpha = 0.7f))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Surface(
                                    color = if (doc.subject.isBlank()) TodayPalette.CardSoft else TodayPalette.PrimaryContainer,
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                                    modifier = Modifier.clickable { editingSubjectFor = doc },
                                ) {
                                    Text(
                                        if (doc.subject.isBlank()) "＋ 设科目" else "科目：${doc.subject}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (doc.subject.isBlank()) TodayPalette.Muted else TodayPalette.Primary,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    )
                                }
                                Spacer(Modifier.weight(1f))
                                TextButton(
                                    onClick = { previewingAsset = doc.asset },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                                ) { Text("查看原文", fontSize = 12.5.sp) }
                                TextButton(
                                    onClick = { confirmingDelete = doc },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                                ) { Text("移除", fontSize = 12.5.sp, color = TodayPalette.Danger.text) }
                            }
                        }
                    }
                }
            }
        }
    }

    editingSubjectFor?.let { target ->
        var subjectInput by remember(target.asset.id) { mutableStateOf(target.subject) }
        AlertDialog(
            onDismissRequest = { editingSubjectFor = null },
            title = { Text("设置所属科目 / 分类") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("设置后可在「答题模式」悬浮窗一键切换只检索该科目的题库。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                    OutlinedTextField(
                        value = subjectInput,
                        onValueChange = { subjectInput = it.take(24) },
                        label = { Text("科目名称（留空则不分组）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PRESET_SUBJECTS.forEach { preset ->
                            FilterChip(
                                selected = subjectInput == preset,
                                onClick = { subjectInput = if (subjectInput == preset) "" else preset },
                                label = { Text(preset, fontSize = 12.sp) },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    m.setKbDocSubject(target.asset.id, subjectInput)
                    editingSubjectFor = null
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editingSubjectFor = null }) { Text("取消") }
            },
        )
    }

    previewingAsset?.let { asset ->
        AttachmentPreviewDialog(
            asset = asset,
            store = m.runtime.attachmentStore,
            onDismiss = { previewingAsset = null },
            onExport = { exportLauncher.launch(asset.name) },
            onExtract = { previewingAsset = null; m.extractPersonal(asset) },
            onFill = {
                previewingAsset = null
                if (asset.kind == AttachmentKind.SHEET) m.fillSpreadsheet(asset) else m.fillWord(asset)
            },
        )
    }

    confirmingDelete?.let { doc ->
        val usedAsAwardEvidence = remember(doc.asset.id) {
            m.runtime.personalStore.listAwards().any { doc.asset.id in it.evidenceIds }
        }
        AlertDialog(
            onDismissRequest = { confirmingDelete = null },
            title = { Text(if (usedAsAwardEvidence) "仅停用检索？" else "移除本地文档？") },
            text = {
                Text(
                    if (usedAsAwardEvidence) {
                        "「${doc.asset.name}」当前关联在「获奖与佐证」记录中。为保护佐证原件，建议仅关闭其知识库检索参与。"
                    } else {
                        "确定将「${doc.asset.name}」从手机附件与文档库删除吗？删除后无法再参与检索，也不再占位。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (usedAsAwardEvidence) m.setKbDocEnabled(doc.asset.id, false) else m.removeKbDoc(doc.asset)
                    confirmingDelete = null
                }) {
                    Text(if (usedAsAwardEvidence) "停用检索" else "确认移除", color = TodayPalette.Danger.text)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingDelete = null }) { Text("取消") }
            },
        )
    }
}
