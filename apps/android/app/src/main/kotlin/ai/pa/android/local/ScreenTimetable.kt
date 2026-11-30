package ai.pa.android.local

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

@Composable
internal fun TodayTimetableCard(
    onOpenTimetable: () -> Unit,
) {
    val context = LocalContext.current
    val version by TimetableBus.version.collectAsState()
    val store = remember(context) { TimetableStore(context) }
    val config = remember(version) { store.load() }
    val now = remember(version) { LocalDateTime.now() }
    val today = now.toLocalDate()
    val week = TimetableCalculator.currentWeekNumber(config, today)
    val todaySessions = remember(config, today) { TimetableCalculator.sessionsForDate(config, today) }
    val (highlight, isOngoing) = remember(config, now) { TimetableCalculator.nextOrOngoingSession(config, now) }
    val tomorrowSessions = remember(config, today) { TimetableCalculator.sessionsForDate(config, today.plusDays(1)) }
    val showTomorrow = config.courses.isNotEmpty() && todaySessions.isNotEmpty() && highlight == null

    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenTimetable),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (showTomorrow) "明日课程预告" else "今日课程",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = TodayPalette.Ink,
                    )
                    if (config.courses.isNotEmpty()) {
                        Text(
                            "${weekdayLabelCn(if (showTomorrow) today.plusDays(1).dayOfWeek.value else today.dayOfWeek.value)} · 第 $week 周",
                            style = MaterialTheme.typography.labelSmall,
                            color = TodayPalette.Muted,
                        )
                    }
                }
                val (badgeBg, badgeBorder, badgeFg, badgeText) = when {
                    config.courses.isEmpty() -> listOf(TodayPalette.Neutral.container, TodayPalette.Neutral.border, TodayPalette.Muted, "去导入 ›")
                    highlight != null && isOngoing -> listOf(TodayPalette.Success.container, TodayPalette.Success.border, TodayPalette.Success.text, "上课中")
                    highlight != null -> {
                        val mins = ChronoUnit.MINUTES.between(now.toLocalTime(), highlight.startTime).coerceAtLeast(0L)
                        val label = if (mins < 60L) "${mins}分后" else "${mins / 60}小时后"
                        listOf(TodayPalette.Running.container, TodayPalette.Running.border, TodayPalette.Running.text, "下节 $label")
                    }
                    showTomorrow -> listOf(TodayPalette.PrimaryContainer, TodayPalette.BorderSoft, TodayPalette.Primary, "明日 ${tomorrowSessions.size} 节 ›")
                    else -> listOf(TodayPalette.Neutral.container, TodayPalette.Neutral.border, TodayPalette.Muted, "今日无课 ›")
                }
                Surface(
                    color = badgeBg as Color,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, badgeBorder as Color),
                ) {
                    Text(
                        badgeText as String,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeFg as Color,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }

            if (config.courses.isEmpty()) {
                Text(
                    "尚未导入课表。点此一键导入 WakeUp 课表或 .ics 文件，并可添加桌面小组件。",
                    style = MaterialTheme.typography.bodySmall,
                    color = TodayPalette.Muted,
                )
            } else {
                val list = if (showTomorrow) tomorrowSessions else todaySessions
                if (list.isEmpty()) {
                    Text(
                        "今日暂无课程安排，点此查看完整周课表或调整桌面组件。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.Muted,
                    )
                } else {
                    val ordered = if (!showTomorrow && highlight != null) {
                        val idx = list.indexOfFirst { it.entry.id == highlight.entry.id }
                        if (idx > 0) list.drop(idx) else list
                    } else list
                    ordered.take(3).forEach { s ->
                        val active = !showTomorrow && highlight?.entry?.id == s.entry.id
                        val dotColor = parseHexColorOrDefault(pickCourseColorHex(s.entry.name, s.entry.colorHex), TodayPalette.Primary)
                        Surface(
                            color = if (active) TodayPalette.PrimaryContainer else TodayPalette.CardSoft,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    Modifier
                                        .width(4.dp)
                                        .height(22.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(dotColor),
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        s.entry.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                        color = TodayPalette.Ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val meta = listOfNotNull(
                                        "第${s.entry.startNode}-${s.entry.endNode}节",
                                        s.entry.room.takeIf { it.isNotBlank() },
                                    ).joinToString(" · ")
                                    Text(meta, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Text(
                                    "${s.startLabel}-${s.endLabel}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (active) TodayPalette.Primary else TodayPalette.InkSecondary,
                                )
                            }
                        }
                    }
                    if (ordered.size > 3) {
                        Text("还有 ${ordered.size - 3} 节课，点击查看整周课表 ›", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary)
                    }
                }
            }
        }
    }
}

@Composable
internal fun TimetableScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { TimetableStore(context) }
    val version by TimetableBus.version.collectAsState()
    val config = remember(version) { store.load() }
    val today = remember { LocalDate.now() }
    val realCurrentWeek = remember(config.startDate) {
        TimetableCalculator.currentWeekNumber(config, today).coerceIn(1, config.maxWeek.coerceAtLeast(1))
    }

    var selectedWeek by remember { mutableIntStateOf(realCurrentWeek) }
    LaunchedEffect(config.startDate, config.maxWeek) {
        selectedWeek = TimetableCalculator.currentWeekNumber(config, today).coerceIn(1, config.maxWeek.coerceAtLeast(1))
    }

    var notice by remember { mutableStateOf<String?>(null) }
    var importPreview by remember { mutableStateOf<TimetableConfig?>(null) }
    var editingCourse by remember { mutableStateOf<TimetableCourseEntry?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var showTermSettings by remember { mutableStateOf(false) }
    var exportedAsset by remember { mutableStateOf<AttachmentAsset?>(null) }
    val scope = rememberCoroutineScope()
    val attachmentStore = remember(context) { AttachmentStore(context) }
    val saveAsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val asset = exportedAsset
        if (uri != null && asset != null) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val source = attachmentStore.verifyOriginal(asset)
                    context.contentResolver.openOutputStream(uri, "wt")?.use { out -> source.inputStream().use { it.copyTo(out) } }
                }
            }
        }
    }

    val openDocLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val fileName = uri.lastPathSegment.orEmpty()
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: error("无法读取所选文件")
            TimetableImporter.autoImport(text, fileName).getOrThrow()
        }.onSuccess { parsed ->
            importPreview = parsed.copy(
                widgetTheme = config.widgetTheme,
                preClassReminderEnabled = config.preClassReminderEnabled,
                preClassLeadMinutes = config.preClassLeadMinutes,
            )
            notice = null
        }.onFailure { err ->
            notice = "导入失败：${err.message ?: "请确认文件为 WakeUp 导出文件或标准 .ics 日历"}"
        }
    }

    BackHandler(onBack = onBack)
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header bar
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
                    Text("‹ 返回")
                }
                Column {
                    Text("课程表", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                    Text(config.termName, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (config.courses.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                runCatching {
                                    withContext(Dispatchers.IO) {
                                        DocumentExportSupport.exportTimetableWorkbook(context, attachmentStore, config, selectedWeek)
                                    }
                                }.onSuccess { published ->
                                    notice = "已导出「${published.asset.name}」至助理文件夹与系统 Download/PersonalAssistant 目录"
                                    exportedAsset = published.asset
                                }.onFailure { err ->
                                    notice = "课表导出失败：${err.message ?: "请稍后重试"}"
                                }
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) { Text("导出") }
                }
                TextButton(onClick = { openDocLauncher.launch(arrayOf("*/*")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
                    Text("导入")
                }
                TextButton(onClick = { showAddDialog = true }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
                    Text("＋ 课程")
                }
            }
        }

        notice?.let { msg ->
            Surface(
                color = TodayPalette.Success.container,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, TodayPalette.Success.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(msg, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TodayPalette.Success.text)
                    TextButton(onClick = { notice = null }) { Text("知道了") }
                }
            }
        }

        // Week Switcher Card
        Surface(
            color = TodayPalette.CardPure,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(
                        onClick = { selectedWeek = (selectedWeek - 1).coerceAtLeast(1) },
                        enabled = selectedWeek > 1,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("‹ 上周") }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        val isReal = selectedWeek == realCurrentWeek
                        Text(
                            if (isReal) "第 $selectedWeek 周（本周）" else "第 $selectedWeek 周",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isReal) TodayPalette.Primary else TodayPalette.Ink,
                        )
                        val mon = TimetableCalculator.dateFor(config, selectedWeek, 1)
                        val sun = TimetableCalculator.dateFor(config, selectedWeek, 7)
                        Text(
                            "${mon.monthValue}/${mon.dayOfMonth} - ${sun.monthValue}/${sun.dayOfMonth}",
                            style = MaterialTheme.typography.labelSmall,
                            color = TodayPalette.Muted,
                        )
                    }
                    TextButton(
                        onClick = { selectedWeek = (selectedWeek + 1).coerceAtMost(config.maxWeek.coerceAtLeast(1)) },
                        enabled = selectedWeek < config.maxWeek.coerceAtLeast(1),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("下周 ›") }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (selectedWeek != realCurrentWeek) {
                        FilterChip(
                            selected = false,
                            onClick = { selectedWeek = realCurrentWeek },
                            label = { Text("回到本周", fontSize = 12.sp) },
                        )
                    }
                    FilterChip(
                        selected = config.showOtherWeekCourses,
                        onClick = {
                            store.save(config.copy(showOtherWeekCourses = !config.showOtherWeekCourses, updatedAtMs = System.currentTimeMillis()))
                        },
                        label = { Text("灰显非本周课程", fontSize = 12.sp) },
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        onClick = { showTermSettings = true },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) { Text("学期/作息设置") }
                }
            }
        }

        // Week Timetable Grid or Empty Guide
        if (config.courses.isEmpty()) {
            Surface(
                color = TodayPalette.CardPure,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("还没有课程数据", style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
                    Text(
                        "支持从「WakeUp 课程表」分享导出的 .wakeup_schedule 文件，或高校教务系统导出的标准 .ics 日历文件一键导入；也可以手动添加课程。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.InkSecondary,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { openDocLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) {
                            Text("导入 WakeUp / .ics")
                        }
                        OutlinedButton(onClick = { showAddDialog = true }, modifier = Modifier.weight(1f)) {
                            Text("手动添加课程")
                        }
                    }
                    if (store.hasLibraryBackup()) {
                        TextButton(
                            onClick = {
                                val recovered = store.tryRecoverFromLibrary()
                                notice = if (recovered != null) "已从资料库恢复「${recovered.termName}」（${recovered.courses.size} 条课程）。" else "未发现可恢复的课表数据。"
                            },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        ) { Text("从资料库 learning/课程表.md 恢复 ›") }
                    }
                }
            }
        } else {
            WeekTimetableGridCard(
                config = config,
                week = selectedWeek,
                today = today,
                onCourseClick = { editingCourse = it },
            )
        }

        // Desktop Widget Appearance & 1-Tap Pin Card
        Surface(
            color = TodayPalette.CardPure,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("手机桌面课表小组件", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                Text("支持 4×2「今日课表」与 4×4「本周课表」两种尺寸，可在桌面自由拉伸，切换风格后立即同步。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("light" to "浅色卡片", "dark" to "深色卡片", "glass" to "半透明毛玻璃").forEach { (key, label) ->
                        FilterChip(
                            selected = config.widgetTheme == key,
                            onClick = {
                                store.updateWidgetTheme(key)
                                notice = "已切换桌面组件外观为「$label」并同步刷新。"
                            },
                            label = { Text(label, fontSize = 12.sp) },
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { notice = TimetableWidgets.requestPinWidget(context, weekMode = false).second },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) { Text("＋ 今日课表到桌面", fontSize = 12.sp) }
                    OutlinedButton(
                        onClick = { notice = TimetableWidgets.requestPinWidget(context, weekMode = true).second },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) { Text("＋ 本周课表到桌面", fontSize = 12.sp) }
                }
            }
        }

        // Pre-class Reminder Card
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
                    Column(Modifier.weight(1f)) {
                        Text("课前本地提醒", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                        Text("默认关闭；开启后将复用本地提醒引擎并遵守安静时段。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                    Switch(
                        checked = config.preClassReminderEnabled,
                        onCheckedChange = { checked ->
                            store.updatePreClassReminder(checked)
                            notice = if (checked) "已开启课前 ${config.preClassLeadMinutes} 分钟本地提醒。" else "已关闭课前提醒。"
                        },
                    )
                }
                if (config.preClassReminderEnabled) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(10, 15, 20, 30).forEach { mins ->
                            FilterChip(
                                selected = config.preClassLeadMinutes == mins,
                                onClick = {
                                    store.updatePreClassReminder(true, mins)
                                    notice = "已设置提前 $mins 分钟提醒上课。"
                                },
                                label = { Text("提前${mins}分", fontSize = 12.sp) },
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }

    importPreview?.let { preview ->
        AlertDialog(
            onDismissRequest = { importPreview = null },
            title = { Text("确认导入课程表") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("学期名称：${preview.termName}")
                    Text("开学周一：${preview.startDate}（1–${preview.maxWeek} 周）")
                    Text("解析课程：${preview.courses.size} 个时段 · 每日 ${preview.maxNodes} 节")
                    Text("导入后将替换当前课表，并自动同步一份到「资料库 / learning/课程表.md」及刷新桌面组件。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        store.save(preview)
                        selectedWeek = TimetableCalculator.currentWeekNumber(preview, today).coerceIn(1, preview.maxWeek)
                        importPreview = null
                        notice = "已导入「${preview.termName}」（${preview.courses.size} 个课程时段）。"
                    },
                ) { Text("确认导入") }
            },
            dismissButton = {
                TextButton(onClick = { importPreview = null }) { Text("取消") }
            },
        )
    }

    if (showAddDialog || editingCourse != null) {
        CourseEditorDialog(
            initial = editingCourse,
            maxWeek = config.maxWeek,
            maxNodes = config.maxNodes,
            onDismiss = {
                showAddDialog = false
                editingCourse = null
            },
            onSave = { entry ->
                store.upsertCourse(entry)
                showAddDialog = false
                editingCourse = null
                notice = "已保存课程「${entry.name}」。"
            },
            onDelete = editingCourse?.let { cur ->
                {
                    store.deleteCourse(cur.id)
                    editingCourse = null
                    notice = "已删除课程「${cur.name}」。"
                }
            },
        )
    }

    if (showTermSettings) {
        TermSettingsDialog(
            initial = config,
            onDismiss = { showTermSettings = false },
            onSave = { updated ->
                store.save(updated)
                showTermSettings = false
                notice = "已保存学期与作息时间设置。"
            },
        )
    }
    exportedAsset?.let { asset ->
        AttachmentPreviewDialog(
            asset = asset,
            store = attachmentStore,
            onDismiss = { exportedAsset = null },
            onExport = { saveAsLauncher.launch(asset.name) },
        )
    }
}

@Composable
private fun WeekTimetableGridCard(
    config: TimetableConfig,
    week: Int,
    today: LocalDate,
    onCourseClick: (TimetableCourseEntry) -> Unit,
) {
    val days = if (config.showWeekend) 7 else 5
    val nodes = config.maxNodes.coerceIn(8, 16)
    val rowHeightDp = 44.dp
    val headerHeightDp = 38.dp
    val timeColW = 34.dp
    val weekSessions = remember(config, week) { TimetableCalculator.sessionsForWeek(config, week) }

    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(8.dp)) {
            // Day Header Row
            Row(Modifier.fillMaxWidth().height(headerHeightDp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(timeColW), contentAlignment = Alignment.Center) {
                    Text("${week}周", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                }
                for (d in 1..days) {
                    val cellDate = TimetableCalculator.dateFor(config, week, d)
                    val isToday = cellDate == today
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (isToday) TodayPalette.PrimaryContainer else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                weekdayLabelCn(d).replace("周", ""),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (isToday) FontWeight.Bold else FontWeight.Medium,
                                color = if (isToday) TodayPalette.Primary else TodayPalette.Ink,
                            )
                            Text(
                                "${cellDate.monthValue}/${cellDate.dayOfMonth}",
                                fontSize = 9.sp,
                                color = if (isToday) TodayPalette.Primary else TodayPalette.Muted,
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = TodayPalette.BorderSoft)

            // Body Grid
            Row(Modifier.fillMaxWidth().height(rowHeightDp * nodes)) {
                // Left section times column
                Column(Modifier.width(timeColW).fillMaxHeight()) {
                    for (n in 1..nodes) {
                        val slot = config.timeSlots.firstOrNull { it.node == n }
                            ?: defaultTimetableTimeSlots().firstOrNull { it.node == n }
                        Box(Modifier.fillMaxWidth().height(rowHeightDp), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("$n", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.InkSecondary)
                                slot?.let {
                                    Text(it.startTime, fontSize = 8.sp, color = TodayPalette.Muted)
                                }
                            }
                        }
                    }
                }

                // Day Columns
                for (d in 1..days) {
                    val cellDate = TimetableCalculator.dateFor(config, week, d)
                    val isToday = cellDate == today
                    val dayCourses = weekSessions.filter { (entry, active) ->
                        entry.dayOfWeek == d && (active || config.showOtherWeekCourses)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .background(if (isToday) TodayPalette.PrimaryContainer.copy(alpha = 0.28f) else Color.Transparent),
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            for (n in 1..nodes) {
                                Box(Modifier.fillMaxWidth().height(rowHeightDp)) {
                                    HorizontalDivider(color = TodayPalette.BorderSoft.copy(alpha = 0.55f))
                                }
                            }
                        }
                        dayCourses.forEach { (entry, active) ->
                            val sNode = entry.startNode.coerceIn(1, nodes)
                            val eNode = entry.endNode.coerceIn(sNode, nodes)
                            val span = (eNode - sNode + 1).coerceAtLeast(1)
                            val color = if (active) {
                                parseHexColorOrDefault(pickCourseColorHex(entry.name, entry.colorHex), TodayPalette.Primary)
                            } else {
                                Color(0xFFB8C4D0)
                            }
                            Surface(
                                color = color.copy(alpha = if (active) 0.90f else 0.45f),
                                shape = RoundedCornerShape(7.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(1.5.dp)
                                    .offset(y = rowHeightDp * (sNode - 1))
                                    .height(rowHeightDp * span - 3.dp)
                                    .alpha(if (active) 1f else 0.72f)
                                    .clickable { onCourseClick(entry) },
                            ) {
                                Column(
                                    Modifier.fillMaxSize().padding(horizontal = 3.dp, vertical = 3.dp),
                                    verticalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        if (active) entry.name else "[非本周]${entry.name}",
                                        fontSize = 10.sp,
                                        lineHeight = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (active) Color.White else TodayPalette.Ink,
                                        maxLines = if (span >= 2) 3 else 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (entry.room.isNotBlank() && span >= 2) {
                                        Text(
                                            "@${entry.room}",
                                            fontSize = 8.5.sp,
                                            lineHeight = 10.sp,
                                            color = if (active) Color(0xFFEAF3FF) else TodayPalette.InkSecondary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CourseEditorDialog(
    initial: TimetableCourseEntry?,
    maxWeek: Int,
    maxNodes: Int,
    onDismiss: () -> Unit,
    onSave: (TimetableCourseEntry) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var room by remember { mutableStateOf(initial?.room.orEmpty()) }
    var teacher by remember { mutableStateOf(initial?.teacher.orEmpty()) }
    var day by remember { mutableStateOf((initial?.dayOfWeek ?: 1).toString()) }
    var startNode by remember { mutableStateOf((initial?.startNode ?: 1).toString()) }
    var endNode by remember { mutableStateOf((initial?.endNode ?: 2).toString()) }
    var startWeek by remember { mutableStateOf((initial?.startWeek ?: 1).toString()) }
    var endWeek by remember { mutableStateOf((initial?.endWeek ?: maxWeek.coerceAtLeast(16)).toString()) }
    var weekType by remember { mutableIntStateOf(initial?.weekType ?: 0) }
    var err by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "添加课程" else "编辑课程") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it; err = null }, label = { Text("课程名称 *") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(room, { room = it }, label = { Text("教室") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(teacher, { teacher = it }, label = { Text("教师") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(day, { day = it.filter(Char::isDigit).take(1) }, label = { Text("星期(1-7)") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(startNode, { startNode = it.filter(Char::isDigit).take(2) }, label = { Text("开始节") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(endNode, { endNode = it.filter(Char::isDigit).take(2) }, label = { Text("结束节") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(startWeek, { startWeek = it.filter(Char::isDigit).take(2) }, label = { Text("起始周") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(endWeek, { endWeek = it.filter(Char::isDigit).take(2) }, label = { Text("结束周") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "每周", 1 to "单周", 2 to "双周").forEach { (wt, label) ->
                        FilterChip(selected = weekType == wt, onClick = { weekType = wt }, label = { Text(label) })
                    }
                }
                err?.let { Text(it, color = TodayPalette.Danger.text, style = MaterialTheme.typography.labelSmall) }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) { Text("删除", color = TodayPalette.Danger.text) }
                }
                TextButton(onClick = {
                    val cleanName = name.trim()
                    val d = day.toIntOrNull()
                    val sn = startNode.toIntOrNull()
                    val en = endNode.toIntOrNull()
                    val sw = startWeek.toIntOrNull()
                    val ew = endWeek.toIntOrNull()
                    when {
                        cleanName.isBlank() -> err = "请填写课程名称"
                        d == null || d !in 1..7 -> err = "星期必须为 1–7"
                        sn == null || sn !in 1..20 || en == null || en !in sn..20 -> err = "节次范围无效（须 1–20 且结束节 >= 开始节）"
                        sw == null || sw < 1 || ew == null || ew < sw || ew > 40 -> err = "周次范围无效（1–40）"
                        else -> onSave(
                            TimetableCourseEntry(
                                id = initial?.id.orEmpty(),
                                name = cleanName,
                                room = room.trim(),
                                teacher = teacher.trim(),
                                dayOfWeek = d,
                                startNode = sn.coerceAtMost(maxNodes.coerceAtLeast(sn)),
                                step = (en - sn + 1).coerceIn(1, 12),
                                startWeek = sw,
                                endWeek = ew,
                                weekType = weekType,
                                customWeeks = initial?.customWeeks.orEmpty(),
                                colorHex = initial?.colorHex.orEmpty(),
                                note = initial?.note.orEmpty(),
                            ),
                        )
                    }
                }) { Text("保存") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun TermSettingsDialog(
    initial: TimetableConfig,
    onDismiss: () -> Unit,
    onSave: (TimetableConfig) -> Unit,
) {
    var termName by remember { mutableStateOf(initial.termName) }
    var startDate by remember { mutableStateOf(initial.startDate) }
    var maxWeek by remember { mutableStateOf(initial.maxWeek.toString()) }
    var maxNodes by remember { mutableStateOf(initial.maxNodes.toString()) }
    var showWeekend by remember { mutableStateOf(initial.showWeekend) }
    var slotsText by remember {
        mutableStateOf(
            initial.timeSlots.ifEmpty { defaultTimetableTimeSlots() }
                .joinToString("\n") { "${it.node} ${it.startTime}-${it.endTime}" },
        )
    }
    var err by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("学期与作息时间设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(termName, { termName = it }, label = { Text("学期名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(startDate, { startDate = it; err = null }, label = { Text("第 1 周周一日期（YYYY-MM-DD）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(maxWeek, { maxWeek = it.filter(Char::isDigit).take(2) }, label = { Text("总周数") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(maxNodes, { maxNodes = it.filter(Char::isDigit).take(2) }, label = { Text("每天节数") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("周课表显示周六/周日", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = showWeekend, onCheckedChange = { showWeekend = it })
                }
                OutlinedTextField(
                    slotsText,
                    { slotsText = it },
                    label = { Text("每节作息时间（格式：节次 HH:mm-HH:mm）") },
                    minLines = 5,
                    maxLines = 9,
                    modifier = Modifier.fillMaxWidth(),
                )
                err?.let { Text(it, color = TodayPalette.Danger.text, style = MaterialTheme.typography.labelSmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsedDate = TimetableCalculator.parseFlexibleDate(startDate)
                val mw = maxWeek.toIntOrNull()?.coerceIn(1, 40)
                val mn = maxNodes.toIntOrNull()?.coerceIn(6, 20)
                if (parsedDate == null) {
                    err = "开学日期格式错误，应为 YYYY-MM-DD"
                    return@TextButton
                }
                if (mw == null || mn == null) {
                    err = "请填写有效的周数与节数"
                    return@TextButton
                }
                val parsedSlots = slotsText.lines().mapNotNull { line ->
                    val m = Regex("^\\s*(\\d{1,2})\\s+(\\d{1,2}:\\d{2})\\s*[-~]\\s*(\\d{1,2}:\\d{2})\\s*$").matchEntire(line)
                        ?: return@mapNotNull null
                    val n = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                    val st = TimetableCalculator.parseFlexibleTime(m.groupValues[2]) ?: return@mapNotNull null
                    val et = TimetableCalculator.parseFlexibleTime(m.groupValues[3]) ?: return@mapNotNull null
                    TimetableSectionSlot(n, "%02d:%02d".format(st.hour, st.minute), "%02d:%02d".format(et.hour, et.minute))
                }
                onSave(
                    initial.copy(
                        termName = termName.trim().ifBlank { "本学期课表" },
                        startDate = parsedDate.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)).toString(),
                        maxWeek = mw,
                        maxNodes = mn,
                        showWeekend = showWeekend,
                        timeSlots = if (parsedSlots.isNotEmpty()) parsedSlots.sortedBy { it.node } else initial.timeSlots,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
            }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

private fun parseHexColorOrDefault(hex: String, fallback: Color): Color =
    runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrDefault(fallback)
