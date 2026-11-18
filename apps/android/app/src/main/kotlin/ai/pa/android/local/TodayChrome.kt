package ai.pa.android.local

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
internal fun TodayHeader(status: String, onSettings: () -> Unit, onSearch: (() -> Unit)?) {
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
                modifier = Modifier.widthIn(max = 320.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TodayAvatar()
                Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        "个人助理",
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
        if (onSearch != null) {
            HeaderCircleButton(
                onClick = onSearch,
                contentDescription = "搜索",
            ) {
                Icon(Icons.Default.Search, contentDescription = "搜索", tint = TodayPalette.Ink, modifier = Modifier.size(19.dp))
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
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        color = TodayPalette.CardPure,
        shadowElevation = 3.dp,
    ) {
        Column(Modifier.navigationBarsPadding().padding(top = if (showComposer) 8.dp else 4.dp, bottom = 2.dp)) {
            if (showComposer) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    shape = RoundedCornerShape(22.dp),
                    color = Color(0xFFF3F7FB),
                    border = BorderStroke(1.dp, TodayPalette.BorderInput),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 14.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        BasicTextField(
                            value = input,
                            onValueChange = onInput,
                            modifier = Modifier.weight(1f).heightIn(min = 40.dp)
                                .semantics { contentDescription = "消息输入" },
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = TodayPalette.Ink),
                            cursorBrush = SolidColor(TodayPalette.Primary),
                            maxLines = 4,
                            decorationBox = { innerTextField ->
                                Box(Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                                    if (input.isEmpty()) Text("发消息…", color = TodayPalette.Muted, style = MaterialTheme.typography.bodyLarge)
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
                Spacer(Modifier.height(6.dp))
            }
            Row(
                modifier = Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf("对话", "今日", "工作", "资料", "日记").forEachIndexed { index, title ->
                    val selected = tab == index
                    val tint = if (selected) TodayPalette.Primary else TodayPalette.Muted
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
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TodayNavIcon(index: Int, tint: Color) {
    Canvas(Modifier.size(20.dp)) {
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

@Composable
internal fun TodayMessage(type: String, content: String, notice: ChatNotice? = null, onOpenTask: ((String) -> Unit)? = null) {
    val isUser = type == "user"
    val isProgress = type == "state" || type == "tool_start" || type == "tool_end"
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (isProgress) 4.dp else 6.dp),
        horizontalArrangement = when {
            isProgress -> Arrangement.Center
            isUser -> Arrangement.End
            else -> Arrangement.Start
        },
    ) {
        if (isProgress) {
            var expanded by rememberSaveable(content) { mutableStateOf(false) }
            val info = notice ?: chatNotice(content, emptyList())
            val isTaskStatus = info.taskId != null ||
                info.title.startsWith("任务完成") ||
                info.title == "任务已创建" ||
                info.title.startsWith("任务「")
            if (isTaskStatus) {
                val tone = TodayPalette.noticeTone(info.title)
                Surface(
                    modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth(),
                    color = TodayPalette.CardPure,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, tone.border),
                ) {
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                        Box(Modifier.width(4.dp).fillMaxHeight().background(tone.dot))
                        Column(
                            modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(Modifier.size(7.dp).background(tone.dot, CircleShape))
                                Text(
                                    info.title,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = TodayPalette.Ink,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (info.taskId != null && onOpenTask != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        info.detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TodayPalette.Muted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        onClick = { onOpenTask(info.taskId) },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                    ) {
                                        Text("查看完整结果", fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        if (!expanded) info.detail.lineSequence().firstOrNull().orEmpty() else "状态说明",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TodayPalette.Muted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        onClick = { expanded = !expanded },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                    ) {
                                        Text(if (expanded) "收起记录" else "查看记录")
                                    }
                                }
                                if (expanded) {
                                    HorizontalDivider(color = TodayPalette.BorderSoft)
                                    ReadableMarkdown(if (info.detail.isNotBlank()) info.detail else content)
                                }
                            }
                        }
                    }
                }
            } else {
                Surface(
                    modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth(),
                    color = TodayPalette.NoticeSurface,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(Modifier.size(6.dp).background(TodayPalette.Muted, CircleShape))
                            Text(
                                info.title,
                                style = MaterialTheme.typography.labelMedium,
                                color = TodayPalette.InkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { expanded = !expanded },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                            ) {
                                Text(if (expanded) "收起记录" else "查看记录", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (expanded) {
                            HorizontalDivider(color = TodayPalette.BorderSoft)
                            ReadableMarkdown(if (info.detail.isNotBlank()) info.detail else content)
                        }
                    }
                }
            }
        } else {
            val isError = type == "error"
            Box(
                modifier = Modifier.fillMaxWidth(if (isUser) 0.85f else 0.94f),
                contentAlignment = if (isUser) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                Surface(
                    modifier = Modifier.widthIn(max = 560.dp),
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
                        width = 1.dp,
                        color = when {
                            isUser -> Color(0xFFCDE2F8)
                            isError -> TodayPalette.Danger.border
                            else -> TodayPalette.BorderSubtle
                        },
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(
                            horizontal = if (isUser) 14.dp else 15.dp,
                            vertical = if (isUser) 10.dp else 12.dp,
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
                            SelectionContainer {
                                Text(content, color = TodayPalette.Ink, style = MaterialTheme.typography.bodyLarge)
                            }
                        } else {
                            ReadableMarkdown(content)
                        }
                    }
                }
            }
        }
    }
}
