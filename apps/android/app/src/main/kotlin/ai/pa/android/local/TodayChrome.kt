package ai.pa.android.local

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin

private val todayInk = Color(0xFF28394B)
private val todayMuted = Color(0xFF758294)
private val todayBlue = Color(0xFF3F76A7)
private val todaySelected = Color(0xFFE8F1FA)

/** Normal-flow top bar. The host owns status-bar insets and the page background. */
@Composable
internal fun TodayHeader(status: String, onSettings: () -> Unit, onSearch: (() -> Unit)?) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onSettings,
            modifier = Modifier.size(48.dp).clip(CircleShape),
            colors = IconButtonDefaults.iconButtonColors(
                containerColor = Color.White.copy(alpha = 0.78f), contentColor = todayInk,
            ),
        ) {
            Icon(Icons.Default.Settings, contentDescription = "设置", modifier = Modifier.size(22.dp))
        }
        Box(Modifier.weight(1f).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
            Row(
                modifier = Modifier.widthIn(max = 320.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                TodayAvatar()
                Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "个人助理", color = todayInk, fontSize = 14.sp,
                        fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        status, color = todayMuted, fontSize = 12.sp, lineHeight = 16.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (onSearch != null) {
            IconButton(
                onClick = onSearch,
                modifier = Modifier.size(48.dp).clip(CircleShape),
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = Color.White.copy(alpha = 0.78f), contentColor = todayInk,
                ),
            ) {
                Icon(Icons.Default.Search, contentDescription = "搜索", modifier = Modifier.size(22.dp))
            }
        } else {
            Spacer(Modifier.size(48.dp))
        }
    }
}

/** Original small face with a sprout; deliberately drawn without image assets. */
@Composable
private fun TodayAvatar() {
    Canvas(Modifier.size(38.dp).semantics { contentDescription = "个人助理头像" }) {
        val u = size.minDimension / 38f
        drawCircle(Color(0xFFE8F2ED), radius = 19f * u)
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
        drawPath(sprout, Color(0xFF78A993))
        drawCircle(todayInk, 1.1f * u, Offset(14f * u, 20f * u))
        drawCircle(todayInk, 1.1f * u, Offset(24f * u, 20f * u))
        drawArc(
            color = todayInk, startAngle = 15f, sweepAngle = 150f, useCenter = false,
            topLeft = Offset(16f * u, 21f * u), size = Size(6f * u, 5f * u),
            style = Stroke(width = 1.2f * u, cap = StrokeCap.Round),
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
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        color = Color.White,
    ) {
        Column(Modifier.navigationBarsPadding().padding(top = 6.dp, bottom = 2.dp)) {
            if (showComposer) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                    shape = RoundedCornerShape(24.dp), color = Color(0xFFF3F6FA),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        BasicTextField(
                            value = input,
                            onValueChange = onInput,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                .semantics { contentDescription = "消息输入" },
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = todayInk),
                            cursorBrush = SolidColor(todayBlue),
                            maxLines = 4,
                            decorationBox = { innerTextField ->
                                Box(Modifier.padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                                    if (input.isEmpty()) Text("发消息…", color = todayMuted, fontSize = 16.sp, lineHeight = 24.sp)
                                    innerTextField()
                                }
                            },
                        )
                        Spacer(Modifier.width(8.dp))
                        IconButton(
                            onClick = onSend,
                            enabled = sendEnabled,
                            modifier = Modifier.size(48.dp).clip(CircleShape),
                            colors = IconButtonDefaults.iconButtonColors(
                                containerColor = todayBlue, contentColor = Color.White,
                                disabledContainerColor = Color(0xFFE1E7EE),
                                disabledContentColor = Color(0xFF9CA9B7),
                            ),
                        ) {
                            Icon(Icons.Default.Send, contentDescription = "发送消息", modifier = Modifier.size(21.dp))
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            Row(
                modifier = Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf("对话", "今日", "工作", "资料", "日记").forEachIndexed { index, title ->
                    val selected = tab == index
                    val tint = if (selected) todayBlue else todayMuted
                    Column(
                        modifier = Modifier.weight(1f).clip(RoundedCornerShape(18.dp))
                            .selectable(selected = selected, role = Role.Tab, onClick = { onTab(index) })
                            .padding(vertical = 5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Box(
                            modifier = Modifier.size(width = 48.dp, height = 29.dp)
                                .background(if (selected) todaySelected else Color.Transparent, RoundedCornerShape(14.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            TodayNavIcon(index, tint)
                        }
                        Text(
                            title, color = tint, fontSize = 11.sp, lineHeight = 15.sp,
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
    Canvas(Modifier.size(22.dp)) {
        val u = size.minDimension / 24f
        val stroke = Stroke(width = 1.65f * u, cap = StrokeCap.Round)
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
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = if(isProgress) 4.dp else 8.dp),
        horizontalArrangement = when {
            isProgress -> Arrangement.Center
            isUser -> Arrangement.End
            else -> Arrangement.Start
        },
    ) {
        if (isProgress) {
            var expanded by rememberSaveable(content) { mutableStateOf(false) }
            val info = notice ?: chatNotice(content, emptyList())
            Surface(modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth(), color = Color(0xFFF0F4F8), shape = RoundedCornerShape(12.dp)) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(info.title, style = MaterialTheme.typography.labelLarge, color = todayInk, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if(info.taskId != null && onOpenTask != null) {
                        TextButton(onClick = { onOpenTask(info.taskId) }, modifier = Modifier.align(Alignment.End)) { Text("查看完整结果") }
                    } else {
                        TextButton(onClick = { expanded = !expanded }, modifier = Modifier.align(Alignment.End)) { Text(if(expanded) "收起记录" else "查看记录") }
                        if(expanded) ReadableMarkdown(if(info.detail.isNotBlank()) info.detail else content)
                    }
                }
            }
        } else {
            Surface(
                modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth(if (isUser) 0.86f else 0.92f),
                shape = RoundedCornerShape(24.dp),
                color = if (isUser) Color(0xFFE6F1FD) else Color.White,
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (type == "error") {
                        Text("提示", color = MaterialTheme.colorScheme.error, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                    if(isUser) SelectionContainer { Text(content, color = todayInk, style = MaterialTheme.typography.bodyLarge) }
                    else ReadableMarkdown(content)
                }
            }
        }
    }
}
