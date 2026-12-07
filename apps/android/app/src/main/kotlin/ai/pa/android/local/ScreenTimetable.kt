package ai.pa.android.local

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.material3.Button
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

@Composable
internal fun TodayTimetableCard(
    onOpenTimetable: () -> Unit,
) {
    val context = LocalContext.current
    val version by TimetableBus.version.collectAsState()
    val pinVersion by TimetableWidgetPinBus.version.collectAsState()
    val store = remember(context) { TimetableStore(context) }
    val config = remember(version) { store.load() }
    val placementStatus = remember(context, pinVersion, version) { TimetableWidgets.placementStatus(context) }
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
                    if (placementStatus.totalCount == 0) {
                        Text(
                            "可点此将课表添加到手机桌面小组件 ›",
                            style = MaterialTheme.typography.labelSmall,
                            color = TodayPalette.Primary,
                        )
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
    val lifecycleOwner = LocalLifecycleOwner.current
    val store = remember(context) { TimetableStore(context) }
    val version by TimetableBus.version.collectAsState()
    val pinVersion by TimetableWidgetPinBus.version.collectAsState()
    val bridgeVersion by TimetableDesktopStateBus.version.collectAsState()
    val config = remember(version) { store.load() }
    val today = remember { LocalDate.now() }
    val realCurrentWeek = remember(config.startDate) {
        TimetableCalculator.currentWeekNumber(config, today).coerceIn(1, config.maxWeek.coerceAtLeast(1))
    }

    var selectedWeek by remember { mutableIntStateOf(realCurrentWeek) }
    LaunchedEffect(config.startDate, config.maxWeek) {
        selectedWeek = TimetableCalculator.currentWeekNumber(config, today).coerceIn(1, config.maxWeek.coerceAtLeast(1))
    }

    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val placementStatus = remember(context, pinVersion, resumeTick, version) {
        TimetableWidgets.placementStatus(context)
    }
    val bridgeSnapshot = remember(context, bridgeVersion, resumeTick, version) {
        TimetableDesktopPrefs.loadSnapshot(context)
    }
    val pendingTodos = remember(context, version, resumeTick, bridgeVersion) {
        TimetableTodoPlanner.loadPendingTodos(context)
    }

    var notice by remember { mutableStateOf<String?>(null) }
    var calendarSyncing by remember { mutableStateOf(false) }
    var importPreview by remember { mutableStateOf<TimetableConfig?>(null) }
    var editingCourse by remember { mutableStateOf<TimetableCourseEntry?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var showTermSettings by remember { mutableStateOf(false) }
    var showWidgetGuideDialog by remember { mutableStateOf(false) }
    var guideReason by remember { mutableStateOf<String?>(null) }
    var pendingPinWatch by remember { mutableStateOf<Pair<Boolean, Int>?>(null) }
    var pinWatchJob by remember { mutableStateOf<Job?>(null) }
    var previewWeekMode by remember { mutableStateOf(false) }
    var exportedAsset by remember { mutableStateOf<AttachmentAsset?>(null) }
    val scope = rememberCoroutineScope()

    fun runCalendarSync() {
        if (calendarSyncing) return
        calendarSyncing = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                TimetableCalendarSync.syncToSystemCalendar(context, config, today, pendingTodos)
            }
            calendarSyncing = false
            res.onSuccess { s ->
                notice = "已同步第${s.startWeek}–${s.endWeek}周共 ${s.insertedCount} 节课程与 ${s.todoInsertedCount} 条待办至系统日历「${s.calendarName}」。现在可在 vivo 桌面长按空白处 → 原子组件 → 添加系统自带「日程」组件即可显示课表与待办。"
            }.onFailure { err ->
                notice = "同步系统日历失败：${err.message ?: "请检查系统日历权限与本地日历账户"}"
            }
        }
    }

    val calendarPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.values.all { it }) {
            runCalendarSync()
        } else {
            notice = "需要系统日历读写权限，才能把课表同步到 vivo 官方「日程」桌面组件。"
        }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            notice = TimetableOngoingNotification.setEnabled(context, true).second
        } else {
            notice = "未授予通知权限，无法在通知栏与锁屏常驻显示课表。"
        }
    }

    LaunchedEffect(pendingPinWatch, placementStatus) {
        val (wMode, before) = pendingPinWatch ?: return@LaunchedEffect
        val nowCount = placementStatus.countFor(wMode)
        if (nowCount > before) {
            pinWatchJob?.cancel()
            pendingPinWatch = null
            guideReason = null
            val lbl = if (wMode) "本周课表" else "今日课表"
            notice = "已成功将「$lbl」添加到手机桌面（当前共 $nowCount 个）。"
        }
    }

    fun startPinWidget(weekMode: Boolean) {
        val lbl = if (weekMode) "本周课表" else "今日课表"
        val res = TimetableWidgets.requestPinWidget(context, weekMode)
        pinWatchJob?.cancel()
        if (!res.accepted) {
            pendingPinWatch = null
            notice = res.message
            guideReason = res.message
            showWidgetGuideDialog = true
        } else {
            pendingPinWatch = weekMode to res.beforeCount
            notice = res.message
            pinWatchJob = scope.launch {
                delay(3200L)
                val latest = TimetableWidgets.placementStatus(context)
                if (pendingPinWatch?.first == weekMode && latest.countFor(weekMode) <= res.beforeCount) {
                    pendingPinWatch = null
                    guideReason = "未检测到桌面新增「$lbl」小组件（常见于系统关闭了「桌面快捷方式」权限，或需要从桌面小组件列表手动添加）。"
                    showWidgetGuideDialog = true
                }
            }
        }
    }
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

        // Vivo-proof Desktop Calendar Sync & Ongoing Lockscreen Notification Card
        Surface(
            color = TodayPalette.CardPure,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "vivo / 桌面稳妥显示：系统日历 + 通知栏/锁屏",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = TodayPalette.Ink,
                )
                Text(
                    "如果 vivo OriginOS（含抽屉模式）拦截自装应用桌面组件，下面两种方式 100% 不受系统商店白名单限制：",
                    style = MaterialTheme.typography.bodySmall,
                    color = TodayPalette.Muted,
                )

                // Section A: System Calendar Sync
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "① 同步到系统日历（配合 vivo 官方「日程」原子组件）",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = TodayPalette.Ink,
                    )
                    Text(
                        "同步本学期课程 + 未完成待办（定时待办写入30分钟日程、全天与逾期待办记为全天日程，均不附带重复响铃；无期限待办不刷屏日历）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.InkSecondary,
                    )
                    val totalCalendarItems = bridgeSnapshot.lastCalendarSyncCount + bridgeSnapshot.lastTodoSyncCount
                    val syncStatusText = if (totalCalendarItems > 0 || bridgeSnapshot.lastCalendarSyncAtMs > 0L) {
                        val timeText = remember(bridgeSnapshot.lastCalendarSyncAtMs) {
                            if (bridgeSnapshot.lastCalendarSyncAtMs > 0L) {
                                Instant.ofEpochMilli(bridgeSnapshot.lastCalendarSyncAtMs)
                                    .atZone(ZoneId.systemDefault())
                                    .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                            } else "刚刚"
                        }
                        "最近同步：$timeText · 已写入 ${bridgeSnapshot.lastCalendarSyncCount} 节课程 · ${bridgeSnapshot.lastTodoSyncCount} 条待办至「${bridgeSnapshot.lastCalendarName.ifBlank { "系统日历" }}」"
                    } else {
                        "尚未同步到系统日历"
                    }
                    Text(
                        syncStatusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (totalCalendarItems > 0) TodayPalette.Success.text else TodayPalette.Muted,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (TimetableCalendarSync.hasCalendarPermissions(context)) {
                                    runCalendarSync()
                                } else {
                                    calendarPermLauncher.launch(
                                        arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
                                    )
                                }
                            },
                            enabled = !calendarSyncing && (config.courses.isNotEmpty() || pendingTodos.isNotEmpty()),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(if (calendarSyncing) "正在同步..." else "同步课程与待办到系统日历", fontSize = 12.sp)
                        }
                        if (totalCalendarItems > 0 || bridgeSnapshot.lastCalendarSyncAtMs > 0L) {
                            OutlinedButton(
                                onClick = {
                                    if (!TimetableCalendarSync.hasCalendarPermissions(context)) {
                                        notice = "需要日历权限才能清理已同步的日程。"
                                        return@OutlinedButton
                                    }
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) { TimetableCalendarSync.clearSyncedEvents(context) }
                                        res.onSuccess { n ->
                                            notice = "已清空个人助理写入系统日历的 $n 条课程与待办日程（未改动任何个人日程）。"
                                        }.onFailure { err ->
                                            notice = "清空失败：${err.message ?: "请检查日历权限"}"
                                        }
                                    }
                                },
                                enabled = !calendarSyncing,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Text("清空已同步", fontSize = 12.sp)
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                "待办变动自动同步到系统日历",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = TodayPalette.Ink,
                            )
                            Text(
                                "新增、修改或勾选完成待办时，自动更新 vivo 官方日程组件（需先完成首次同步）。",
                                style = MaterialTheme.typography.labelSmall,
                                color = TodayPalette.Muted,
                            )
                        }
                        Switch(
                            checked = bridgeSnapshot.autoSyncTodosToCalendar,
                            onCheckedChange = { checked ->
                                TimetableDesktopPrefs.setAutoSyncTodosToCalendar(context, checked)
                                if (checked && TimetableDesktopPrefs.hasSyncedCalendarBefore(context) && TimetableCalendarSync.hasCalendarPermissions(context)) {
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            TimetableCalendarSync.syncTodosOnlyToSystemCalendar(context, pendingTodos, today)
                                        }
                                        res.onSuccess { (ins, _) ->
                                            notice = "已开启自动联动，并同步了 $ins 条待办到系统日历。"
                                        }.onFailure {
                                            notice = "已开启待办变动自动同步到系统日历。"
                                        }
                                    }
                                } else {
                                    notice = if (checked) "已开启待办变动自动同步到系统日历。" else "已暂停待办自动同步系统日历（通知栏与桌面组件仍会实时刷新）。"
                                }
                            },
                        )
                    }
                }

                HorizontalDivider(color = TodayPalette.BorderSubtle)

                // Section B: Ongoing Lockscreen / Notification Shade Card
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "② 通知栏 / 锁屏常驻今日课表",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = TodayPalette.Ink,
                            )
                            Text(
                                "静音高可见常驻（不响铃不震动），支持锁屏实时倒计时与下拉一键完成待办。",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.Muted,
                            )
                        }
                        Switch(
                            checked = bridgeSnapshot.ongoingEnabled,
                            onCheckedChange = { checked ->
                                if (checked) {
                                    val notifEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifEnabled) {
                                        notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        val (ok, msg) = TimetableOngoingNotification.setEnabled(context, true)
                                        notice = msg
                                        if (!ok) {
                                            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            runCatching { context.startActivity(intent) }
                                        }
                                    }
                                } else {
                                    notice = TimetableOngoingNotification.setEnabled(context, false).second
                                }
                            },
                        )
                    }

                    if (bridgeSnapshot.ongoingEnabled) {
                        val ongoingCfg = bridgeSnapshot.ongoingConfig
                        fun updateOngoing(transform: (OngoingDisplayConfig) -> OngoingDisplayConfig) {
                            TimetableDesktopPrefs.updateOngoingConfig(context, transform)
                            TimetableOngoingNotification.syncIfEnabled(context, pendingTodos)
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("显示：", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                            listOf("both" to "课表+待办", "courses_only" to "仅课表", "todos_only" to "仅待办").forEach { (mode, label) ->
                                FilterChip(
                                    selected = ongoingCfg.displayMode == mode,
                                    onClick = { updateOngoing { it.copy(displayMode = mode) } },
                                    label = { Text(label, fontSize = 11.sp) },
                                )
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            FilterChip(
                                selected = ongoingCfg.showUndatedTodos,
                                onClick = { updateOngoing { it.copy(showUndatedTodos = !it.showUndatedTodos) } },
                                label = { Text("含无期限待办", fontSize = 11.sp) },
                            )
                            FilterChip(
                                selected = ongoingCfg.showRoomAndTeacher,
                                onClick = { updateOngoing { it.copy(showRoomAndTeacher = !it.showRoomAndTeacher) } },
                                label = { Text("教室与老师", fontSize = 11.sp) },
                            )
                            FilterChip(
                                selected = ongoingCfg.showLiveCountdown,
                                onClick = { updateOngoing { it.copy(showLiveCountdown = !it.showLiveCountdown) } },
                                label = { Text("实时倒计时", fontSize = 11.sp) },
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            TextButton(
                                onClick = { notice = TimetableOngoingNotification.openOngoingChannelSettings(context).second },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                            ) {
                                Text("锁屏未显示？去通知渠道设置 ›", fontSize = 12.sp)
                            }
                            TextButton(
                                onClick = {
                                    TimetableOngoingNotification.syncIfEnabled(context, pendingTodos)
                                    notice = "已立即刷新通知栏常驻卡片。"
                                },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                            ) {
                                Text("立即刷新通知", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        // Desktop Widget Appearance & 1-Tap Pin Card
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
                    Text("手机桌面课表小组件", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                    val placedBadge = if (placementStatus.totalCount > 0) {
                        "桌面已放置：今日 ${placementStatus.todayCount} · 本周 ${placementStatus.weekCount}"
                    } else {
                        "尚未添加到桌面"
                    }
                    Surface(
                        color = if (placementStatus.totalCount > 0) TodayPalette.Success.container else TodayPalette.Neutral.container,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, if (placementStatus.totalCount > 0) TodayPalette.Success.border else TodayPalette.Neutral.border),
                    ) {
                        Text(
                            placedBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (placementStatus.totalCount > 0) TodayPalette.Success.text else TodayPalette.Muted,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    "支持 4×2「今日课表」与 4×4「本周课表」两种尺寸，上下课节点自动准点刷新，切换风格立即同步。",
                    style = MaterialTheme.typography.bodySmall,
                    color = TodayPalette.Muted,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("效果预览：", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                    FilterChip(
                        selected = !previewWeekMode,
                        onClick = { previewWeekMode = false },
                        label = { Text("今日预览", fontSize = 11.sp) },
                    )
                    FilterChip(
                        selected = previewWeekMode,
                        onClick = { previewWeekMode = true },
                        label = { Text("本周预览", fontSize = 11.sp) },
                    )
                }
                val previewBitmap = remember(config, previewWeekMode, pendingTodos) {
                    TimetableWidgets.renderInAppPreviewBitmap(config, previewWeekMode, rawTodos = pendingTodos)
                }
                Surface(
                    color = if (config.widgetTheme == "dark") Color(0xFF0F172A) else Color(0xFFEAF1FB),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Image(
                        bitmap = previewBitmap.asImageBitmap(),
                        contentDescription = if (previewWeekMode) "本周课表桌面小组件预览" else "今日课表桌面小组件预览",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(if (previewWeekMode) 220.dp else 132.dp)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(12.dp)),
                    )
                }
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
                        onClick = { startPinWidget(weekMode = false) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) { Text("＋ 今日课表到桌面", fontSize = 12.sp) }
                    OutlinedButton(
                        onClick = { startPinWidget(weekMode = true) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) { Text("＋ 本周课表到桌面", fontSize = 12.sp) }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(
                        onClick = {
                            guideReason = null
                            showWidgetGuideDialog = true
                        },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) {
                        Text(
                            if (guideReason != null) "桌面没出现？点此授权 / 查看手动步骤" else "桌面权限 / 手动添加教程 ›",
                            fontSize = 12.sp,
                        )
                    }
                    TextButton(
                        onClick = {
                            TimetableWidgets.refreshAll(context)
                            resumeTick++
                            val latest = TimetableWidgets.placementStatus(context)
                            notice = if (latest.totalCount > 0) {
                                "已刷新桌面上的 ${latest.totalCount} 个课表小组件。"
                            } else {
                                "暂未检测到桌面上的课表小组件，可点击上方添加或查看手动步骤。"
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) { Text("刷新桌面组件", fontSize = 12.sp) }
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

    if (showWidgetGuideDialog) {
        val isVivo = remember { TimetableWidgets.isVivoFamily() }
        AlertDialog(
            onDismissRequest = { showWidgetGuideDialog = false },
            title = { Text(if (isVivo) "vivo 抽屉桌面与小组件引导" else "桌面小组件添加与权限引导") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    guideReason?.let { reason ->
                        Text(reason, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Primary)
                    }
                    if (isVivo) {
                        Text(
                            "检测到 vivo / iQOO 设备：OriginOS 对未上架应用商店的第三方小组件常会拦截 App 内一键弹窗，且「抽屉模式」从桌面上滑会直接打开应用抽屉。",
                            style = MaterialTheme.typography.bodySmall,
                            color = TodayPalette.Ink,
                        )
                        Text(
                            "抽屉桌面手动找组件步骤：\n1. 回到桌面空白处双指捏合（或长按空白处）→ 点底部「原子组件」→ 一直滑到底部找「应用挂件 / 安卓小部件」→ 个人助理；\n2. 或上滑进入应用抽屉 → 长按「个人助理」图标，看菜单里是否有「小工具 / 组件」。",
                            style = MaterialTheme.typography.bodySmall,
                            color = TodayPalette.InkSecondary,
                        )
                        Text(
                            "最稳妥替代方案（推荐）：\n若原子组件库仍找不到，可点击本页上方的「同步本学期到系统日历」后拖入系统自带的「日程」原子组件，并开启「通知栏 / 锁屏常驻今日课表」。",
                            style = MaterialTheme.typography.bodySmall,
                            color = TodayPalette.Primary,
                        )
                    } else {
                        Text(
                            "在小米 HyperOS / MIUI、OPPO、vivo、荣耀等系统上，App 内一键添加需要允许「桌面快捷方式」权限；也可以直接从桌面手动拖放：",
                            style = MaterialTheme.typography.bodySmall,
                            color = TodayPalette.Ink,
                        )
                        Text(
                            "方式一（授权一键添加）：\n点下方「一键去系统权限设置」→ 权限管理 / 其他权限 → 开启「桌面快捷方式 / 在桌面创建快捷方式 → 始终允许」，返回后再点添加即可。",
                            style = MaterialTheme.typography.bodySmall,
                            color = TodayPalette.InkSecondary,
                        )
                        Text(
                            "方式二（手机桌面手动添加，100% 可用）：\n1. 回到手机桌面，长按空白处（或双指捏合）点「添加小组件 / 小部件」；\n2. 在列表中找到「个人助理」（小米/HyperOS 请滑到底部点开「Android 小部件 / 经典小组件」）；\n3. 将「今日课表 (4×2)」或「本周课表 (4×4)」拖到桌面。",
                            style = MaterialTheme.typography.bodySmall,
                            color = TodayPalette.InkSecondary,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val (_, msg) = TimetableWidgets.openDesktopShortcutPermissionSettings(context)
                        notice = msg
                    },
                ) { Text("一键去系统权限设置") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { showWidgetGuideDialog = false }) { Text("关闭") }
                    TextButton(
                        onClick = {
                            TimetableWidgets.refreshAll(context)
                            resumeTick++
                            val latest = TimetableWidgets.placementStatus(context)
                            showWidgetGuideDialog = false
                            notice = if (latest.totalCount > 0) {
                                "已检测到桌面课表小组件（今日 ${latest.todayCount} · 本周 ${latest.weekCount}），并已同步最新课表。"
                            } else {
                                "暂未检测到桌面小组件，可按上方步骤在桌面手动拖放。"
                            }
                        },
                    ) { Text("我已放好，刷新状态") }
                }
            },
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
