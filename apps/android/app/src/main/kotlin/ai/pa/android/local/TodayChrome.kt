package ai.pa.android.local

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import kotlinx.serialization.json.JsonObject
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlin.math.cos
import kotlin.math.sin

private fun headerDotColor(status: String): Color = when {
    status == "就绪" -> Color(0xFF2E8B63)
    "执行中" in status || "排队" in status -> TodayPalette.Running.dot
    "待重试" in status -> TodayPalette.Danger.dot
    "中断" in status || "等待" in status -> TodayPalette.Warning.dot
    else -> TodayPalette.Muted
}

/** Normal-flow top bar. The host owns status-bar insets and the page background. */
@Composable
internal fun TodayHeader(
    status: String,
    onSettings: () -> Unit,
    onSearch: (() -> Unit)?,
    agentName: String = "个人助理",
    avatarStyle: String = "sprout",
    onOpenAgentProfile: (() -> Unit)? = null,
    onNewTopic: (() -> Unit)? = null,
    newTopicEnabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HeaderCircleButton(
            onClick = onSettings,
            contentDescription = "设置",
        ) {
            Icon(Icons.Default.Settings, contentDescription = "设置", tint = TodayPalette.Ink, modifier = Modifier.size(19.dp))
        }
        Box(Modifier.weight(1f).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
            Row(
                modifier = Modifier
                    .widthIn(max = 320.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable(enabled = onOpenAgentProfile != null) { onOpenAgentProfile?.invoke() }
                    .padding(horizontal = 8.dp, vertical = 3.dp)
                    .semantics { contentDescription = "助理形象与默契度" },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AgentAvatarCanvas(avatarStyle = avatarStyle, size = 30.dp)
                Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        agentName.ifBlank { "个人助理" },
                        color = TodayPalette.Ink,
                        fontSize = 14.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(Modifier.size(6.dp).background(headerDotColor(status), CircleShape))
                        Text(
                            status,
                            color = TodayPalette.Muted,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (onNewTopic != null || onSearch != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onNewTopic != null) {
                    IconButton(
                        onClick = onNewTopic,
                        enabled = newTopicEnabled,
                        modifier = Modifier.size(42.dp),
                    ) {
                        Surface(
                            modifier = Modifier.size(34.dp).semantics { contentDescription = "换个话题" },
                            shape = CircleShape,
                            color = Color.White.copy(alpha = 0.88f),
                            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    "✦",
                                    color = if (newTopicEnabled) TodayPalette.Primary else TodayPalette.Muted,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
                if (onSearch != null) {
                    HeaderCircleButton(
                        onClick = onSearch,
                        contentDescription = "搜索",
                    ) {
                        Icon(Icons.Default.Search, contentDescription = "搜索", tint = TodayPalette.Ink, modifier = Modifier.size(19.dp))
                    }
                }
            }
        } else {
            Spacer(Modifier.size(48.dp))
        }
    }
}

@Composable
private fun HeaderCircleButton(
    onClick: () -> Unit,
    contentDescription: String,
    icon: @Composable () -> Unit,
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp),
    ) {
        Surface(
            modifier = Modifier.size(36.dp).semantics { this.contentDescription = contentDescription },
            shape = CircleShape,
            color = Color.White.copy(alpha = 0.88f),
            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        ) {
            Box(contentAlignment = Alignment.Center) {
                icon()
            }
        }
    }
}

/** Original small face with a sprout; deliberately drawn without image assets. */
@Composable
private fun TodayAvatar() {
    Canvas(Modifier.size(30.dp).semantics { contentDescription = "个人助理头像" }) {
        val u = size.minDimension / 38f
        drawCircle(Color(0xFFE6F1EC), radius = 19f * u)
        drawRoundRect(
            color = Color(0xFFFFFBF3), topLeft = Offset(7f * u, 10f * u),
            size = Size(24f * u, 22f * u), cornerRadius = CornerRadius(10f * u),
        )
        val sprout = Path().apply {
            moveTo(19f * u, 11f * u)
            cubicTo(18f * u, 4f * u, 25f * u, 3f * u, 27f * u, 5f * u)
            cubicTo(26f * u, 10f * u, 22f * u, 12f * u, 19f * u, 11f * u)
            close()
        }
        drawPath(sprout, Color(0xFF6EA38B))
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
private fun ComposerQuickActionsPopup(
    onDismiss: () -> Unit,
    onSelect: (ComposerMode) -> Unit,
    onNewTopic: (() -> Unit)? = null,
) {
    val offsetY = with(LocalDensity.current) { (-64).dp.roundToPx() }
    Popup(
        offset = IntOffset(0, offsetY),
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            shape = RoundedCornerShape(22.dp),
            color = TodayPalette.CardPure,
            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
            shadowElevation = 8.dp,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(start = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    listOf(ComposerMode.TODO, ComposerMode.WEB_SEARCH, ComposerMode.PROFILE, ComposerMode.AWARDS, ComposerMode.WORD).forEach { mode ->
                        TextButton(
                            onClick = { onSelect(mode) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 44.dp)
                                .semantics { contentDescription = "设为${mode.label}状态" },
                        ) { Text(mode.label, color = TodayPalette.Primary, fontSize = 12.sp, maxLines = 1, softWrap = false) }
                    }
                    if (onNewTopic != null) {
                        TextButton(
                            onClick = {
                                onDismiss()
                                onNewTopic()
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 44.dp)
                                .semantics { contentDescription = "开启新对话段" },
                        ) { Text("✦ 换话题", color = TodayPalette.Primary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false) }
                    }
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp).semantics { contentDescription = "关闭快捷功能" }) {
                    Text("×", color = TodayPalette.Muted, fontSize = 22.sp)
                }
            }
        }
    }
}

/** One surface for composer and navigation; only the navigation-bar inset is applied here. */
@Composable
internal fun TodayDock(
    tab: Int,
    onTab: (Int) -> Unit,
    input: String,
    onInput: (String) -> Unit,
    onSend: () -> Unit,
    sendEnabled: Boolean,
    showComposer: Boolean,
    attachments: List<AttachmentAsset> = emptyList(),
    onAddAttachments: () -> Unit = {},
    onOpenAttachment: (AttachmentAsset) -> Unit = {},
    onRemoveAttachment: (String) -> Unit = {},
    actionsEnabled: Boolean = true,
    composerMode: ComposerMode = ComposerMode.CHAT,
    onComposerModeChange: (ComposerMode) -> Unit = {},
    replyQuote: String = "",
    onClearReplyQuote: () -> Unit = {},
    editingMessageActive: Boolean = false,
    onCancelEditingMessage: () -> Unit = {},
    onNewTopic: (() -> Unit)? = null,
) {
    val imeOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val compactTabs = imeOpen && showComposer
    var quickActionsOpen by remember(showComposer) { mutableStateOf(false) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(topStart = if (compactTabs) 18.dp else 24.dp, topEnd = if (compactTabs) 18.dp else 24.dp),
        color = TodayPalette.CardPure,
        shadowElevation = 3.dp,
    ) {
        Column(Modifier.navigationBarsPadding().padding(top = if (showComposer) 6.dp else 4.dp, bottom = 2.dp)) {
            if (showComposer) {
                Box(Modifier.fillMaxWidth()) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    shape = RoundedCornerShape(22.dp),
                    color = Color(0xFFF3F7FB),
                    border = BorderStroke(1.dp, TodayPalette.BorderInput),
                ) {
                    Column(modifier = Modifier.padding(start = 4.dp, end = 2.dp, top = 4.dp, bottom = 2.dp)) {
                        if(composerMode != ComposerMode.CHAT) {
                            Row(
                                Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Surface(
                                    color = TodayPalette.PrimaryContainer,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { onComposerModeChange(ComposerMode.CHAT) }
                                        .semantics { contentDescription = "取消${composerMode.label}状态" },
                                ) { Text("${composerMode.label}  ×", Modifier.padding(horizontal = 10.dp, vertical = 4.dp), color = TodayPalette.Primary, style = MaterialTheme.typography.labelLarge) }
                                Text(composerMode.hint, color = TodayPalette.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (replyQuote.isNotBlank()) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFFE7EFF8))
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    "引用：${replyQuote.replace('\n', ' ').take(48)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TodayPalette.InkSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    "×",
                                    color = TodayPalette.Muted,
                                    fontSize = 14.sp,
                                    modifier = Modifier.clickable(onClick = onClearReplyQuote).padding(horizontal = 4.dp),
                                )
                            }
                        }
                        if (editingMessageActive) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(TodayPalette.PrimaryContainer)
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    "正在编辑重发（发送后将刷新当前回答）",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TodayPalette.Primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    "取消",
                                    color = TodayPalette.Primary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.clickable(onClick = onCancelEditingMessage).padding(horizontal = 4.dp),
                                )
                            }
                        }
                        if(attachments.isNotEmpty()) {
                            AttachmentStrip(
                                assets = attachments,
                                onOpen = onOpenAttachment,
                                onRemove = if(actionsEnabled) onRemoveAttachment else null,
                                modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 4.dp),
                            )
                        }
                        Row(verticalAlignment = Alignment.Bottom) {
                            IconButton(
                                onClick = onAddAttachments,
                                enabled = actionsEnabled,
                                modifier = Modifier.size(40.dp),
                            ) {
                                Icon(Icons.Filled.Add, contentDescription = "添加图片或文件", tint = TodayPalette.Primary)
                            }
                            BasicTextField(
                                value = input,
                                onValueChange = onInput,
                                modifier = Modifier.weight(1f).heightIn(min = 40.dp)
                                    .pointerInput(actionsEnabled) {
                                        if(actionsEnabled) {
                                            var distance = 0f
                                            val threshold = 56.dp.toPx()
                                            detectHorizontalDragGestures(
                                                onDragStart = { distance = 0f },
                                                onDragEnd = { if(distance <= -threshold) quickActionsOpen = true },
                                                onDragCancel = { distance = 0f },
                                                onHorizontalDrag = { change, amount -> distance += amount; change.consume() },
                                            )
                                        }
                                    }
                                    .semantics { contentDescription = "消息输入，左滑打开快捷功能" },
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = TodayPalette.Ink),
                                cursorBrush = SolidColor(TodayPalette.Primary),
                                maxLines = 4,
                                decorationBox = { innerTextField ->
                                    Box(Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                                        if (input.isEmpty()) Text(if(attachments.isEmpty()) "发消息…" else "问问这些图片或文件…", color = TodayPalette.Muted, style = MaterialTheme.typography.bodyLarge)
                                        innerTextField()
                                    }
                                },
                            )
                            Spacer(Modifier.width(4.dp))
                            IconButton(
                                onClick = onSend,
                                enabled = sendEnabled,
                                modifier = Modifier.size(48.dp),
                            ) {
                                Box(
                                    modifier = Modifier.size(36.dp)
                                        .clip(CircleShape)
                                        .background(if (sendEnabled) TodayPalette.Primary else Color(0xFFDFE6EE)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Send,
                                        contentDescription = "发送消息",
                                        tint = if (sendEnabled) Color.White else Color(0xFF93A1B0),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                if(quickActionsOpen) ComposerQuickActionsPopup(
                    onDismiss = { quickActionsOpen = false },
                    onSelect = { mode -> onComposerModeChange(mode); quickActionsOpen = false },
                    onNewTopic = onNewTopic,
                )
                }
                Spacer(Modifier.height(if (compactTabs) 3.dp else 6.dp))
            }
            Row(
                modifier = Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf("对话", "今日", "工作", "资料", "日记").forEachIndexed { index, title ->
                    val selected = tab == index
                    val tint = if (selected) TodayPalette.Primary else TodayPalette.Muted
                    if (compactTabs) {
                        Box(
                            modifier = Modifier.weight(1f).heightIn(min = 32.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) TodayPalette.PrimaryContainer else Color.Transparent)
                                .selectable(selected = selected, role = Role.Tab, onClick = { onTab(index) })
                                .padding(horizontal = 2.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                TodayNavIcon(index, tint, 15.dp)
                                Text(
                                    title,
                                    color = tint,
                                    fontSize = 11.sp,
                                    lineHeight = 14.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                                .selectable(selected = selected, role = Role.Tab, onClick = { onTab(index) })
                                .padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Box(
                                modifier = Modifier.size(width = 44.dp, height = 26.dp)
                                    .background(if (selected) TodayPalette.PrimaryContainer else Color.Transparent, RoundedCornerShape(13.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                TodayNavIcon(index, tint)
                            }
                            Text(
                                title,
                                color = tint,
                                fontSize = 11.sp,
                                lineHeight = 14.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TodayNavIcon(index: Int, tint: Color, iconSize: Dp = 20.dp) {
    Canvas(Modifier.size(iconSize)) {
        val u = size.minDimension / 24f
        val stroke = Stroke(width = 1.75f * u, cap = StrokeCap.Round)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(tint, Offset(x1 * u, y1 * u), Offset(x2 * u, y2 * u), strokeWidth = stroke.width, cap = StrokeCap.Round)
        }
        when (index) {
            0 -> {
                val bubble = Path().apply {
                    moveTo(6f * u, 4f * u); lineTo(18f * u, 4f * u)
                    quadraticTo(21f * u, 4f * u, 21f * u, 7f * u)
                    lineTo(21f * u, 14f * u); quadraticTo(21f * u, 17f * u, 18f * u, 17f * u)
                    lineTo(10f * u, 17f * u); lineTo(5f * u, 21f * u); lineTo(5f * u, 17f * u)
                    quadraticTo(3f * u, 17f * u, 3f * u, 14f * u)
                    lineTo(3f * u, 7f * u); quadraticTo(3f * u, 4f * u, 6f * u, 4f * u)
                    close()
                }
                drawPath(bubble, tint, style = stroke)
                line(7f, 9f, 17f, 9f); line(7f, 13f, 14f, 13f)
            }
            1 -> {
                drawCircle(tint, radius = 4f * u, center = center, style = stroke)
                repeat(8) { ray ->
                    val angle = ray * Math.PI / 4.0
                    line(12f + cos(angle).toFloat() * 7f, 12f + sin(angle).toFloat() * 7f,
                        12f + cos(angle).toFloat() * 9.5f, 12f + sin(angle).toFloat() * 9.5f)
                }
            }
            2 -> {
                drawRoundRect(tint, Offset(3f * u, 7f * u), Size(18f * u, 14f * u), CornerRadius(3f * u), style = stroke)
                val handle = Path().apply {
                    moveTo(8f * u, 7f * u); lineTo(8f * u, 4f * u)
                    lineTo(16f * u, 4f * u); lineTo(16f * u, 7f * u)
                }
                drawPath(handle, tint, style = stroke)
                line(3f, 12f, 21f, 12f); line(10f, 12f, 14f, 12f)
            }
            3 -> {
                val folder = Path().apply {
                    moveTo(3f * u, 8f * u); lineTo(3f * u, 5f * u)
                    lineTo(10f * u, 5f * u); lineTo(12f * u, 8f * u)
                    lineTo(21f * u, 8f * u); lineTo(21f * u, 20f * u)
                    lineTo(3f * u, 20f * u); close()
                }
                drawPath(folder, tint, style = stroke)
                line(7f, 12f, 17f, 12f); line(7f, 16f, 14f, 16f)
            }
            else -> {
                drawRoundRect(tint, Offset(5f * u, 3f * u), Size(15f * u, 18f * u), CornerRadius(2f * u), style = stroke)
                line(9f, 3f, 9f, 21f); line(3f, 7f, 6f, 7f); line(3f, 12f, 6f, 12f)
                line(3f, 17f, 6f, 17f); line(12f, 8f, 17f, 8f); line(12f, 12f, 17f, 12f)
            }
        }
    }
}

internal val ScheduleTone = StatusTone(
    text = Color(0xFF3A4D85),
    container = Color(0xFFEEF2FA),
    border = Color(0xFFCBD5EC),
    dot = Color(0xFF4F64A6),
)

private fun groupTone(group: AttachedOperationGroup): StatusTone {
    val latestResult = group.operations.lastOrNull { it.notice.kind == ChatNoticeKind.RESULT }?.notice
    val combined = group.operations.joinToString("\n") { it.notice.detail }
    return when (group.category) {
        ChatBadgeCategory.MEMORY -> when {
            combined.contains("尚未保存记忆") || combined.contains("未保存") || combined.contains("已撤销") -> TodayPalette.Neutral
            combined.contains("记忆待确认") -> TodayPalette.Warning
            combined.contains("记忆已保存") || combined.contains("记忆已更新") -> TodayPalette.Success
            else -> TodayPalette.Running
        }
        ChatBadgeCategory.TODO -> TodayPalette.Success
        ChatBadgeCategory.TASK -> if (latestResult != null) TodayPalette.noticeTone(latestResult.statusBadge ?: latestResult.title) else TodayPalette.Running
        ChatBadgeCategory.SCHEDULE -> ScheduleTone
        ChatBadgeCategory.RESULT -> if (latestResult != null) TodayPalette.noticeTone(latestResult.statusBadge ?: latestResult.title) else TodayPalette.Running
        ChatBadgeCategory.OTHER -> TodayPalette.Neutral
    }
}

private fun badgeAccessibilityLabel(category: ChatBadgeCategory, expanded: Boolean): String {
    val action = if (expanded) "收起" else "展开"
    val subject = when (category) {
        ChatBadgeCategory.MEMORY -> "资料记录"
        ChatBadgeCategory.TODO -> "待办记录"
        ChatBadgeCategory.TASK -> "任务记录"
        ChatBadgeCategory.SCHEDULE -> "定时任务记录"
        ChatBadgeCategory.RESULT -> "任务状态记录"
        ChatBadgeCategory.OTHER -> "处理记录"
    }
    return "$action$subject"
}

private fun compactReceiptSummary(groups: List<AttachedOperationGroup>): String {
    if (groups.isEmpty()) return "处理记录"
    return groups.take(2).joinToString(" · ") { group ->
        val ops = group.operations
        val combined = ops.joinToString("\n") { it.notice.detail }
        when (group.category) {
            ChatBadgeCategory.TODO -> when {
                combined.contains("已删除待办") -> "已删除待办"
                combined.contains("已完成待办") -> "已完成待办"
                combined.contains("已修改待办") -> "已更新待办"
                combined.contains("已重新打开") -> "已恢复待办"
                else -> {
                    val count = Regex("待办已保存\\s+(\\d+)\\s*项").find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    val head = if (count != null) "已记 $count 项待办" else "已记待办"
                    when {
                        combined.contains("已安排本地提醒") || combined.contains("已按截止时间安排本地提醒") -> "$head · 提醒已排期"
                        combined.contains("当前提醒未生效") -> "$head · 待补提醒"
                        else -> head
                    }
                }
            }
            ChatBadgeCategory.MEMORY -> when {
                combined.contains("尚未保存记忆") || combined.contains("未保存") -> "未保存长期资料"
                combined.contains("已撤销") -> "记忆操作已撤销"
                combined.contains("无需重复追加") || combined.contains("资料已包含") -> "资料已存在 · 未重复写入"
                combined.contains("记忆已更新") -> "已更新个人资料"
                combined.contains("记忆待确认") -> "有资料待确认"
                combined.contains("记忆已保存") -> "已写入个人资料"
                else -> "资料处理记录"
            }
            ChatBadgeCategory.SCHEDULE -> "已建定时计划"
            ChatBadgeCategory.TASK -> "已派发任务"
            ChatBadgeCategory.RESULT -> ops.lastOrNull()?.notice?.title?.take(20) ?: "任务状态更新"
            ChatBadgeCategory.OTHER -> "处理回执 (${ops.size})"
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TodayMessage(
    type: String,
    content: String,
    notice: ChatNotice? = null,
    onOpenTask: ((String) -> Unit)? = null,
    onOpenSchedules: (() -> Unit)? = null,
    attachedGroups: List<AttachedOperationGroup> = emptyList(),
    isGroupExpanded: ((String) -> Boolean)? = null,
    onToggleGroup: ((String, Boolean) -> Unit)? = null,
    onPreviewHtml: ((String) -> Unit)? = null,
    onQuoteReply: ((String) -> Unit)? = null,
    onTriggerAlarmAction: ((ChatAlarmAction) -> Unit)? = null,
    replyOperationId: String = "",
    onUndoOperation: ((String, ChatNoticeKind) -> Unit)? = null,
    onOpenToday: (() -> Unit)? = null,
    pendingProposals: List<JsonObject> = emptyList(),
    onResolveProposal: ((String, Boolean) -> Unit)? = null,
    actionsEnabled: Boolean = true,
    onRegenerate: (() -> Unit)? = null,
    onEditResend: (() -> Unit)? = null,
    onDeleteMessage: (() -> Unit)? = null,
    onExportBubble: ((ExportDocFormat) -> Unit)? = null,
) {
    val isUser = type == "user"
    val isProgress = type == "state" || type == "tool_start" || type == "tool_end"
    val msgCtx = LocalContext.current
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (isProgress) 3.dp else 5.dp),
        horizontalArrangement = when {
            isUser -> Arrangement.End
            else -> Arrangement.Start
        },
    ) {
        if (isProgress) {
            val info = notice ?: chatNotice(content, emptyList())
            Box(Modifier.fillMaxWidth(0.94f).widthIn(max = 560.dp)) {
                AttachedOperationCard(notice = info, rawContent = content, onOpenTask = onOpenTask, onOpenSchedules = onOpenSchedules, onTriggerAlarmAction = onTriggerAlarmAction)
            }
        } else {
            val isError = type == "error"
            val localExpanded = remember { mutableStateMapOf<String, Boolean>() }
            val hasAttachments = !isUser && !isError && attachedGroups.isNotEmpty()
            var bubbleMenuOpen by remember { mutableStateOf(false) }
            var freeSelectOpen by remember { mutableStateOf(false) }
            var exportPickerOpen by remember { mutableStateOf(false) }
            val copyBody = remember(content, isUser) {
                if (isUser) content else DeepSeekWebTools.splitSourcesFooter(content).body
            }
            val interactionSource = remember { MutableInteractionSource() }
            val pressed by interactionSource.collectIsPressedAsState()
            val bubbleScale by animateFloatAsState(
                targetValue = if (pressed) 0.985f else 1f,
                animationSpec = spring(dampingRatio = 0.65f, stiffness = 500f),
                label = "bubblePressScale",
            )
            Column(
                modifier = Modifier.fillMaxWidth(if (isUser) 0.84f else 0.92f).widthIn(max = 560.dp),
                horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box {
                    Surface(
                        modifier = (if (hasAttachments) Modifier.fillMaxWidth() else Modifier)
                            .graphicsLayer { scaleX = bubbleScale; scaleY = bubbleScale }
                            .clip(
                                if (isUser) RoundedCornerShape(topStart = 18.dp, topEnd = 6.dp, bottomStart = 18.dp, bottomEnd = 18.dp)
                                else RoundedCornerShape(topStart = 6.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp)
                            )
                            .combinedClickable(
                                interactionSource = interactionSource,
                                indication = null,
                                onClick = {},
                                onLongClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    bubbleMenuOpen = true
                                },
                            ),
                        shape = if (isUser) {
                            RoundedCornerShape(topStart = 18.dp, topEnd = 6.dp, bottomStart = 18.dp, bottomEnd = 18.dp)
                        } else {
                            RoundedCornerShape(topStart = 6.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp)
                        },
                        color = when {
                            isUser -> TodayPalette.UserBubble
                            isError -> TodayPalette.Danger.container
                            else -> TodayPalette.CardPure
                        },
                        border = BorderStroke(
                            width = if (bubbleMenuOpen) 1.5.dp else 1.dp,
                            color = when {
                                bubbleMenuOpen -> TodayPalette.Primary
                                isUser -> Color(0xFFCDE2F8)
                                isError -> TodayPalette.Danger.border
                                else -> TodayPalette.BorderSoft
                            },
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(
                                start = if (isUser) 14.dp else 15.dp,
                                end = if (isUser) 14.dp else 15.dp,
                                top = if (isUser) 10.dp else 11.dp,
                                bottom = if (isUser) 10.dp else 11.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (isError) {
                                Text(
                                    "提示",
                                    color = TodayPalette.Danger.text,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (isUser) {
                                Text(content, color = TodayPalette.Ink, style = MaterialTheme.typography.bodyLarge)
                            } else {
                                val parsedWeb = remember(content) { DeepSeekWebTools.splitSourcesFooter(content) }
                                var sourcesExpanded by remember(content) { mutableStateOf(false) }
                                ReadableMarkdown(parsedWeb.body)
                                if (parsedWeb.hasFooter) {
                                    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
                                    val shortTime = parsedWeb.fetchedAt.substringAfter(' ', parsedWeb.fetchedAt).take(5)
                                    val engineText = parsedWeb.engineLabel.ifBlank { "联网来源" }
                                    val chipLabel = if (parsedWeb.sources.isNotEmpty()) {
                                        "$engineText · ${parsedWeb.sources.size} 条" + (if (shortTime.isNotBlank()) " · $shortTime" else "")
                                    } else {
                                        engineText + (if (shortTime.isNotBlank()) " · $shortTime" else "")
                                    }
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color(0xFFF3F6FA))
                                            .clickable(enabled = parsedWeb.sources.isNotEmpty()) { sourcesExpanded = !sourcesExpanded }
                                            .padding(horizontal = 9.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            chipLabel,
                                            color = TodayPalette.InkSecondary,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        if (parsedWeb.sources.isNotEmpty()) {
                                            Text(
                                                if (sourcesExpanded) "⌃" else "⌄",
                                                color = TodayPalette.InkSecondary,
                                                fontSize = 11.sp,
                                            )
                                        }
                                    }
                                    AnimatedVisibility(
                                        visible = sourcesExpanded && parsedWeb.sources.isNotEmpty(),
                                        enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                                        exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(Color(0xFFF3F6FA))
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            parsedWeb.sources.forEachIndexed { idx, src ->
                                                val host = src.url.substringAfter("://").substringBefore('/')
                                                Column(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .clickable { runCatching { uriHandler.openUri(src.url) } },
                                                ) {
                                                    Text(
                                                        "${idx + 1}. ${src.title}",
                                                        color = TodayPalette.Ink,
                                                        fontSize = 12.sp,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Text(
                                                        host.ifBlank { src.url },
                                                        color = TodayPalette.Primary,
                                                        fontSize = 11.sp,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                val inlineCard = remember(content) { if (!isError) InteractiveCardExtractor.extractPrimaryCard(content) else null }
                                if (inlineCard != null && onPreviewHtml != null) {
                                    Surface(
                                        color = TodayPalette.PrimaryContainer,
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.padding(top = 2.dp).clip(RoundedCornerShape(8.dp)).clickable { onPreviewHtml(content) },
                                    ) {
                                        Text(
                                            if (inlineCard.kind == "a2ui") "🧩 打开交互卡片" else "🌐 预览交互页面",
                                            color = TodayPalette.Primary,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                            if (hasAttachments) {
                                val alarmAction = attachedGroups.asSequence()
                                    .flatMap { it.operations.asSequence() }
                                    .mapNotNull { it.notice.alarmAction }
                                    .firstOrNull()
                                if (alarmAction != null && onTriggerAlarmAction != null) {
                                    val actionLabel = when {
                                        alarmAction.needsEnable && alarmAction.isTimer ->
                                            "⏱ 开启并启动 ${SystemAlarmConnector.formatDuration(alarmAction.seconds)} 倒计时"
                                        alarmAction.needsEnable ->
                                            "⏰ 开启并设置 %02d:%02d 系统闹钟".format(alarmAction.hour, alarmAction.minute)
                                        alarmAction.isTimer ->
                                            "⏱ 打开系统计时器"
                                        else ->
                                            "⏰ 在系统时钟查看 %02d:%02d 闹钟".format(alarmAction.hour, alarmAction.minute)
                                    }
                                    FilledTonalButton(
                                        onClick = { onTriggerAlarmAction(alarmAction) },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                        modifier = Modifier.padding(top = 4.dp).defaultMinSize(minHeight = 34.dp),
                                    ) {
                                        Text(actionLabel, style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }
                        }
                    }
                    if (bubbleMenuOpen) {
                        val yOff = with(density) { -48.dp.roundToPx() }
                        Popup(
                            alignment = Alignment.TopCenter,
                            offset = IntOffset(0, yOff),
                            onDismissRequest = { bubbleMenuOpen = false },
                            properties = PopupProperties(focusable = true),
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Surface(
                                    color = Color(0xFF1F242D),
                                    contentColor = Color.White,
                                    shape = RoundedCornerShape(12.dp),
                                    shadowElevation = 8.dp,
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .horizontalScroll(rememberScrollState())
                                            .height(IntrinsicSize.Min)
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        TextButton(
                                            onClick = {
                                                val cm = msgCtx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                                cm?.setPrimaryClip(android.content.ClipData.newPlainText("PersonalAssistant", copyBody))
                                                bubbleMenuOpen = false
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                        ) {
                                            Text("复制", color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                                        }
                                        if (onQuoteReply != null && content.length >= 2) {
                                            Box(Modifier.width(1.dp).height(15.dp).background(Color.White.copy(alpha = 0.16f)))
                                            TextButton(
                                                onClick = {
                                                    onQuoteReply(content.take(120))
                                                    bubbleMenuOpen = false
                                                },
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                            ) {
                                                Text("引用", color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                                            }
                                        }
                                        if (isUser && onEditResend != null && actionsEnabled) {
                                            Box(Modifier.width(1.dp).height(15.dp).background(Color.White.copy(alpha = 0.16f)))
                                            TextButton(
                                                onClick = {
                                                    bubbleMenuOpen = false
                                                    onEditResend()
                                                },
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                            ) {
                                                Text("编辑重发", color = Color(0xFFA8D5FF), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                                            }
                                        }
                                        if (!isUser && onRegenerate != null && actionsEnabled) {
                                            Box(Modifier.width(1.dp).height(15.dp).background(Color.White.copy(alpha = 0.16f)))
                                            TextButton(
                                                onClick = {
                                                    bubbleMenuOpen = false
                                                    onRegenerate()
                                                },
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                            ) {
                                                Text("重新生成", color = Color(0xFFA8D5FF), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                                            }
                                        }
                                        if (!isUser && onExportBubble != null && copyBody.isNotBlank()) {
                                            Box(Modifier.width(1.dp).height(15.dp).background(Color.White.copy(alpha = 0.16f)))
                                            TextButton(
                                                onClick = {
                                                    bubbleMenuOpen = false
                                                    exportPickerOpen = true
                                                },
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                            ) {
                                                Text("导出文件", color = Color(0xFF9EF0C8), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                                            }
                                        }
                                        Box(Modifier.width(1.dp).height(15.dp).background(Color.White.copy(alpha = 0.16f)))
                                        TextButton(
                                            onClick = {
                                                bubbleMenuOpen = false
                                                freeSelectOpen = true
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                        ) {
                                            Text("自由选词", color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                                        }
                                        if (onDeleteMessage != null && actionsEnabled) {
                                            Box(Modifier.width(1.dp).height(15.dp).background(Color.White.copy(alpha = 0.16f)))
                                            TextButton(
                                                onClick = {
                                                    bubbleMenuOpen = false
                                                    onDeleteMessage()
                                                },
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                            ) {
                                                Text("删除", color = Color(0xFFFFB4AB), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                                            }
                                        }
                                    }
                                }
                                Canvas(Modifier.size(width = 10.dp, height = 5.dp)) {
                                    val tri = Path().apply {
                                        moveTo(0f, 0f)
                                        lineTo(size.width, 0f)
                                        lineTo(size.width / 2f, size.height)
                                        close()
                                    }
                                    drawPath(tri, Color(0xFF1F242D))
                                }
                            }
                        }
                    }
                    if (freeSelectOpen) {
                        AlertDialog(
                            onDismissRequest = { freeSelectOpen = false },
                            title = { Text("自由选择文字") },
                            text = {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 360.dp)
                                        .verticalScroll(rememberScrollState()),
                                ) {
                                    SelectionContainer {
                                        Text(copyBody, style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    val cm = msgCtx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("PersonalAssistant", copyBody))
                                    freeSelectOpen = false
                                }) { Text("复制全部") }
                            },
                            dismissButton = {
                                TextButton(onClick = { freeSelectOpen = false }) { Text("关闭") }
                            },
                        )
                    }
                    if (exportPickerOpen && onExportBubble != null) {
                        val hasTables = remember(copyBody) { DocumentExportSupport.extractMarkdownTables(copyBody).isNotEmpty() }
                        AlertDialog(
                            onDismissRequest = { exportPickerOpen = false },
                            title = { Text("本地导出为文件（0 Token）") },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        if (hasTables) "已检测到回复中包含表格，推荐导出为 Excel（自动分工作表与冻结表头）或 Word 文档；导出后可直接转发微信或用 WPS 打开。"
                                        else "将这条回复本地排版为独立文件，自动归档到助理文件夹与系统下载目录，导出后可一键转发微信。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TodayPalette.Muted,
                                    )
                                    val options = listOf(
                                        ExportDocFormat.XLSX to if (hasTables) "自动提取表格并分工作表（推荐）" else "整理为带表头的工作簿",
                                        ExportDocFormat.DOCX to if (!hasTables) "保留标题层级与表格排版（推荐）" else "完整正文与原生 Word 表格",
                                        ExportDocFormat.CSV to "带 UTF-8 BOM 防 Excel/WPS 乱码",
                                        ExportDocFormat.MARKDOWN to "保留原始 Markdown 格式",
                                        ExportDocFormat.TEXT to "简洁纯文本文件",
                                    )
                                    options.forEach { (fmt, desc) ->
                                        Surface(
                                            color = TodayPalette.CardSoft,
                                            shape = RoundedCornerShape(10.dp),
                                            border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                                            modifier = Modifier.fillMaxWidth().clickable {
                                                exportPickerOpen = false
                                                onExportBubble(fmt)
                                            },
                                        ) {
                                            Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(fmt.label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                                Text(desc, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                                            }
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = { exportPickerOpen = false }) { Text("取消") }
                            },
                        )
                    }
                }
                if (hasAttachments) {
                    val primaryTone = groupTone(attachedGroups.first())
                    val anyExpanded = attachedGroups.any { g -> isGroupExpanded?.invoke(g.id) ?: (localExpanded[g.id] == true) }
                    val summaryLabel = remember(attachedGroups) { compactReceiptSummary(attachedGroups) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFFF3F7FC))
                            .border(1.dp, TodayPalette.BorderSoft, RoundedCornerShape(10.dp))
                            .clickable {
                                val targetExpanded = !anyExpanded
                                attachedGroups.forEach { g ->
                                    if (onToggleGroup != null) onToggleGroup(g.id, targetExpanded) else localExpanded[g.id] = targetExpanded
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Box(Modifier.size(6.5.dp).background(primaryTone.dot, CircleShape))
                        Text(
                            text = summaryLabel,
                            color = TodayPalette.InkSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = if (anyExpanded) "收起 ▴" else "详情 ▾",
                            color = TodayPalette.Primary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    attachedGroups.forEach { group ->
                        val expanded = isGroupExpanded?.invoke(group.id) ?: (localExpanded[group.id] == true)
                        AnimatedVisibility(
                            visible = expanded,
                            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                group.operations.forEach { op ->
                                    AttachedOperationCard(
                                        notice = op.notice,
                                        rawContent = op.rawContent,
                                        onOpenTask = onOpenTask,
                                        onOpenSchedules = onOpenSchedules,
                                        onTriggerAlarmAction = onTriggerAlarmAction,
                                        canUndoTodo = op.notice.kind == ChatNoticeKind.TODO &&
                                            replyOperationId.isNotBlank() &&
                                            onUndoOperation != null &&
                                            op.notice.detail.contains("待办已保存"),
                                        canUndoMemory = op.notice.kind == ChatNoticeKind.MEMORY &&
                                            replyOperationId.isNotBlank() &&
                                            onUndoOperation != null &&
                                            (op.notice.detail.contains("记忆已保存") || op.notice.detail.contains("记忆已更新")),
                                        onUndo = if (onUndoOperation != null && replyOperationId.isNotBlank()) {
                                            { onUndoOperation(replyOperationId, op.notice.kind) }
                                        } else null,
                                        onOpenToday = onOpenToday,
                                    )
                                }
                            }
                        }
                    }
                }
                if (!isUser && pendingProposals.isNotEmpty() && onResolveProposal != null) {
                    pendingProposals.forEach { proposal ->
                        val propId = proposal.str("id")
                        val rawPreview = proposal.str("input_content").ifBlank { proposal.str("content") }
                            .lineSequence()
                            .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
                            .take(3)
                            .joinToString(" · ")
                            .take(120)
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = TodayPalette.Warning.container,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, TodayPalette.Warning.border),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "待确认写入「${proposal.str("path")}」：$rawPreview",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TodayPalette.Warning.text,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TextButton(
                                        onClick = { onResolveProposal(propId, false) },
                                        enabled = actionsEnabled,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                        modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                                    ) { Text("忽略", fontSize = 12.sp, color = TodayPalette.Muted) }
                                    FilledTonalButton(
                                        onClick = { onResolveProposal(propId, true) },
                                        enabled = actionsEnabled,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                                        modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                                    ) { Text("确认写入", fontSize = 12.sp) }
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
private fun AttachedCategoryBadge(
    group: AttachedOperationGroup,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val tone = groupTone(group)
    val bg by animateColorAsState(if (expanded) tone.container else Color.Transparent, label = "badgeBg")
    val borderColor by animateColorAsState(if (expanded) tone.border else Color.Transparent, label = "badgeBorder")
    val label = badgeAccessibilityLabel(group.category, expanded)
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 34.dp, minHeight = 30.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClick = onToggle)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 26.dp, height = 24.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(bg)
                .border(1.dp, borderColor, RoundedCornerShape(7.dp)),
            contentAlignment = Alignment.Center,
        ) {
            OperationVectorIcon(category = group.category, tint = tone.dot, iconSize = 17.dp)
        }
    }
}

@Composable
private fun OperationVectorIcon(category: ChatBadgeCategory, tint: Color, iconSize: Dp = 17.dp) {
    Canvas(Modifier.size(iconSize)) {
        val u = size.minDimension / 24f
        val stroke = Stroke(width = 1.85f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(tint, Offset(x1 * u, y1 * u), Offset(x2 * u, y2 * u), strokeWidth = stroke.width, cap = StrokeCap.Round)
        }
        when (category) {
            ChatBadgeCategory.MEMORY -> {
                drawRoundRect(tint, Offset(4f * u, 3f * u), Size(16f * u, 18f * u), CornerRadius(3f * u), style = stroke)
                line(8f, 8.5f, 16f, 8.5f)
                line(8f, 12.5f, 16f, 12.5f)
                line(8f, 16.5f, 13.5f, 16.5f)
            }
            ChatBadgeCategory.TODO -> {
                drawRoundRect(tint, Offset(3.5f * u, 3.5f * u), Size(17f * u, 17f * u), CornerRadius(4.5f * u), style = stroke)
                val check = Path().apply {
                    moveTo(7.5f * u, 12.2f * u)
                    lineTo(10.8f * u, 15.5f * u)
                    lineTo(16.6f * u, 8.8f * u)
                }
                drawPath(check, tint, style = stroke)
            }
            ChatBadgeCategory.TASK -> {
                drawRoundRect(tint, Offset(3.5f * u, 3.5f * u), Size(17f * u, 17f * u), CornerRadius(3.5f * u), style = stroke)
                drawRoundRect(tint, Offset(8.5f * u, 8.5f * u), Size(7f * u, 7f * u), CornerRadius(1.4f * u))
            }
            ChatBadgeCategory.SCHEDULE -> {
                drawCircle(tint, radius = 8.5f * u, center = center, style = stroke)
                line(12f, 7.2f, 12f, 12f)
                line(12f, 12f, 15.6f, 13.8f)
            }
            ChatBadgeCategory.RESULT -> {
                val diamond = Path().apply {
                    moveTo(12f * u, 3.5f * u)
                    lineTo(20.5f * u, 12f * u)
                    lineTo(12f * u, 20.5f * u)
                    lineTo(3.5f * u, 12f * u)
                    close()
                }
                drawPath(diamond, tint, style = stroke)
                drawCircle(tint, radius = 2.5f * u, center = center)
            }
            ChatBadgeCategory.OTHER -> {
                drawCircle(tint, radius = 8.5f * u, center = center, style = stroke)
                drawCircle(tint, radius = 2.4f * u, center = center)
            }
        }
    }
}

@Composable
private fun AttachedOperationCard(
    notice: ChatNotice,
    rawContent: String,
    onOpenTask: ((String) -> Unit)?,
    onOpenSchedules: (() -> Unit)? = null,
    onTriggerAlarmAction: ((ChatAlarmAction) -> Unit)? = null,
    canUndoTodo: Boolean = false,
    canUndoMemory: Boolean = false,
    onUndo: (() -> Unit)? = null,
    onOpenToday: (() -> Unit)? = null,
) {
    when (notice.kind) {
        ChatNoticeKind.RESULT -> {
            val tone = TodayPalette.noticeTone(notice.statusBadge ?: notice.title)
            val isCompleted = notice.statusBadge == "已完成" || "完成" in notice.title
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = TodayPalette.CardPure,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, tone.border),
            ) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    Box(Modifier.width(3.5.dp).fillMaxHeight().background(tone.dot))
                    Column(
                        modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(Modifier.size(7.dp).background(tone.dot, CircleShape))
                            Text(
                                text = notice.displayTitle ?: notice.title,
                                style = MaterialTheme.typography.titleSmall,
                                color = TodayPalette.Ink,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            notice.statusBadge?.let { StatusBadge(it, tone) }
                        }
                        if (notice.taskId != null && onOpenTask != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = notice.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TodayPalette.InkSecondary,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = { onOpenTask(notice.taskId) },
                                    contentPadding = PaddingValues(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                                    modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                ) {
                                    Text(
                                        text = if (isCompleted) "查看完整结果" else "查看任务",
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        } else if (notice.detail.isNotBlank()) {
                            Text(
                                text = notice.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.InkSecondary,
                            )
                        }
                    }
                }
            }
        }
        ChatNoticeKind.TASK -> {
            val tone = TodayPalette.Running
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = TodayPalette.CardPure,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, tone.border),
            ) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    Box(Modifier.width(3.5.dp).fillMaxHeight().background(tone.dot))
                    Column(
                        modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(Modifier.size(7.dp).background(tone.dot, CircleShape))
                            Text(
                                text = "任务已创建",
                                style = MaterialTheme.typography.labelLarge,
                                color = TodayPalette.Ink,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Text(
                            text = notice.detail.ifBlank { rawContent },
                            style = MaterialTheme.typography.bodySmall,
                            color = TodayPalette.InkSecondary,
                        )
                    }
                }
            }
        }
        ChatNoticeKind.SCHEDULE -> {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = TodayPalette.CardPure,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, ScheduleTone.border),
            ) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    Box(Modifier.width(3.5.dp).fillMaxHeight().background(ScheduleTone.dot))
                    Column(
                        modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OperationVectorIcon(ChatBadgeCategory.SCHEDULE, ScheduleTone.dot, 14.dp)
                            Text(
                                text = notice.displayTitle ?: "定时任务",
                                style = MaterialTheme.typography.titleSmall,
                                color = TodayPalette.Ink,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            StatusBadge(notice.statusBadge ?: "草稿 · 待接通", ScheduleTone)
                        }
                        if (onOpenSchedules != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = notice.detail.ifBlank { rawContent },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TodayPalette.InkSecondary,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = onOpenSchedules,
                                    contentPadding = PaddingValues(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                                    modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                ) {
                                    Text(
                                        text = "查看定时",
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        } else {
                            Text(
                                text = notice.detail.ifBlank { rawContent },
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.InkSecondary,
                            )
                        }
                    }
                }
            }
        }
        ChatNoticeKind.MEMORY, ChatNoticeKind.TODO, ChatNoticeKind.OTHER -> {
            val dotColor = when (notice.kind) {
                ChatNoticeKind.TODO -> TodayPalette.Success.dot
                ChatNoticeKind.MEMORY -> TodayPalette.Primary
                else -> TodayPalette.Muted
            }
            val headerTitle = when (notice.kind) {
                ChatNoticeKind.MEMORY -> "处理记录 · 资料"
                ChatNoticeKind.TODO -> "处理记录 · 待办"
                else -> "处理记录"
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = TodayPalette.NoticeSurface,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, TodayPalette.BorderSoft),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.size(7.dp).background(dotColor, CircleShape))
                        Text(
                            text = headerTitle,
                            style = MaterialTheme.typography.labelLarge,
                            color = TodayPalette.InkSecondary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    HorizontalDivider(color = TodayPalette.BorderSoft)
                    ReadableMarkdown(notice.detail.ifBlank { rawContent })
                    notice.alarmAction?.let { act ->
                        if (onTriggerAlarmAction != null) {
                            val btnText = when {
                                act.needsEnable && act.isTimer -> "⏱ 开启并启动 ${SystemAlarmConnector.formatDuration(act.seconds)} 倒计时"
                                act.needsEnable -> "⏰ 开启并设置 %02d:%02d 系统闹钟".format(act.hour, act.minute)
                                act.isTimer -> "⏱ 打开系统计时器"
                                else -> "⏰ 在系统时钟查看 %02d:%02d 闹钟".format(act.hour, act.minute)
                            }
                            FilledTonalButton(
                                onClick = { onTriggerAlarmAction(act) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier.defaultMinSize(minHeight = 34.dp),
                            ) {
                                Text(btnText, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    if ((canUndoTodo || canUndoMemory) && onUndo != null || (notice.kind == ChatNoticeKind.TODO && onOpenToday != null)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (notice.kind == ChatNoticeKind.TODO && onOpenToday != null) {
                                TextButton(
                                    onClick = onOpenToday,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(30.dp),
                                ) { Text("查看今日页", fontSize = 12.sp) }
                            }
                            if ((canUndoTodo || canUndoMemory) && onUndo != null) {
                                TextButton(
                                    onClick = onUndo,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(30.dp),
                                ) { Text("撤销本次写入", fontSize = 12.sp, color = TodayPalette.Danger.text) }
                            }
                        }
                    }
                }
            }
        }
    }
}
