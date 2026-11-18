package ai.pa.android.local

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun BackupPreviewDialog(preview: BackupPreview, onPrepareRestore: (() -> Unit)? = null, onClose: () -> Unit) {
    var showDetails by remember(preview) { mutableStateOf(false) }
    var showPlanIssues by remember(preview) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onClose, title = { Text("备份校验预览") },
        text = { Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when(preview.blankRestore) {
                BlankRestorePreflight.ExistingData -> Text("目标不是空白环境：存在个人数据或非初始文件。首版不合并、不覆盖。")
                is BlankRestorePreflight.Bound -> Text(when {
                    onPrepareRestore != null -> "本机快照符合空白条件。请核对内容，再进入恢复确认。"
                    (preview.planInspection?.blockedPending ?: 0) > 0 -> "本机快照符合空白条件，但备份中有待处理计划需要核对。"
                    else -> "本机快照符合空白环境条件；已记录备份和快照版本。"
                })
                null -> Unit
            }
            preview.planInspection?.let { report ->
                Text("计划重试预检：${report.inspected} 份；待处理 ${report.pending} 份；待处理待核对 ${report.blockedPending} 份")
                if(report.issues.isNotEmpty()) TextButton(onClick = { showPlanIssues = true }) { Text("查看计划预检问题（${report.issues.size}）") }
                Text("预检只解析，不重试；通过也不代表恢复获准或执行成功。", style = MaterialTheme.typography.bodySmall)
            }
            preview.comparisons?.let { rows ->
                Text("与手机当前快照比较")
                Text(BackupDifference.entries.joinToString(" · ") { kind -> "${kind.label} ${rows.count { it.difference == kind }}" })
                TextButton(onClick = { showDetails = true }) { Text("查看逐项差异") }
                Text("包含状态文件；仅手机现有不表示将删除。同名不同不自动覆盖，列表不是恢复计划。", style = MaterialTheme.typography.bodySmall)
            }
            Text("ZIP 基本结构、清单、SHA-256 及本地状态规则校验通过；不验证来源真实性，不代表恢复演练通过。")
            Text("来源版本：${preview.appVersion}\n创建时间：${preview.createdAt}\nMarkdown：${preview.documents} 篇（含日记 ${preview.diaryDocuments} 篇）\n聊天记录：${preview.events} 条\n任务：${preview.tasks} 个\n记忆记录：${preview.proposals} 条\n待办：${preview.todos} 条\n解压数据：${preview.bytes / 1024} KiB")
            Text("范围：活动 Markdown（含待办、日记）及助理状态；状态可能含历史个人快照。")
            Text("本应用导出规则排除凭据存储、应用偏好、归档原文与电脑文件。所选文件的版本与时间由清单声明；校验不证明正文没有被人为放入敏感内容。")
            preview.warnings.forEach { Text(it, color = MaterialTheme.colorScheme.error) }
            Text("这里只读取并检查文件，没有覆盖手机资料，也没有启动任务。已复用本地状态和待办规则；计划格式、用户消息引用和快照哈希已预检；资料冲突、操作幂等和端到端可恢复性、回滚仍待验证。")
        } }, confirmButton = {
            TextButton(onClick = onPrepareRestore ?: onClose) { Text(if(onPrepareRestore != null) "进入恢复确认" else "关闭预览") }
        }, dismissButton = { if(onPrepareRestore != null) TextButton(onClick = onClose) { Text("关闭预览") } })
    if(showPlanIssues) AlertDialog(onDismissRequest = { showPlanIssues = false }, title = { Text("计划预检问题（只读）") },
        text = { androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val issues = preview.planInspection?.issues.orEmpty()
            items(issues.size) { index ->
                val issue = issues[index]
                Column { Text("${if(issue.pending) "待处理" else "历史已完成"} · ${issue.operation}", style = MaterialTheme.typography.labelLarge)
                    issue.problems.forEach { Text(it, style = MaterialTheme.typography.bodySmall) } }
            }
        } }, confirmButton = { TextButton(onClick = { showPlanIssues = false }) { Text("返回摘要") } })
    if(showDetails) AlertDialog(onDismissRequest = { showDetails = false }, title = { Text("逐项差异（只读）") },
        text = { androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val rows = preview.comparisons.orEmpty()
            items(rows.size, key = { rows[it].path }) { index ->
                val row = rows[index]
                Column { Text(row.difference.label, style = MaterialTheme.typography.labelLarge); Text(row.path, style = MaterialTheme.typography.bodySmall) }
            }
        } }, confirmButton = { TextButton(onClick = { showDetails = false }) { Text("返回摘要") } })
}

internal fun backupErrorMessage(error: Exception): String = when((error as? BackupArchive.Invalid)?.reason) {
    "legacy" -> "这是旧版无清单备份，暂不支持校验预览。请保留原文件；可用新版重新导出。"
    "version" -> "备份格式版本尚不支持，请保留原文件并核对来源版本。"
    "state" -> "备份内的状态或待办记录未通过本地数据规则检查。原资料保持不变，请保留文件核对来源。"
    "limit" -> "备份超过预览容量上限（压缩8 MiB、解压6 MiB、最多2048项）。原资料保持不变。"
    else -> "备份校验未通过，可能文件损坏、路径异常或内容与清单不一致。原资料保持不变。"
}
