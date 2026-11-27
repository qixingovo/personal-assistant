package ai.pa.android.local

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Compact reader header; task list keeps its own larger page title. */
@Composable
internal fun TaskReaderHeader(onBack: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = onBack,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Text("‹ 任务列表", fontWeight = FontWeight.Medium)
        }
        Text(
            "任务结果",
            style = MaterialTheme.typography.titleMedium,
            color = TodayPalette.Ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 6.dp),
        )
    }
}

/** Page-specific title instead of stacking a second heading below the chat identity bar. */
@Composable
internal fun PageTitleHeader(title: String, actionLabel: String, icon: String, onAction: () -> Unit, menu: @Composable () -> Unit = {}) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 18.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            fontSize = 24.sp,
            lineHeight = 30.sp,
            fontWeight = FontWeight.SemiBold,
            color = TodayPalette.Ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box {
            IconButton(
                onClick = onAction,
                modifier = Modifier.size(48.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    modifier = Modifier.size(40.dp).semantics { contentDescription = actionLabel },
                    color = Color.White.copy(alpha = 0.88f),
                    border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Canvas(Modifier.size(20.dp)) {
                            val ink = TodayPalette.Ink
                            val u = size.width / 24f
                            if (icon == "add") {
                                drawLine(ink, Offset(5 * u, 12 * u), Offset(19 * u, 12 * u), 2.1f * u, StrokeCap.Round)
                                drawLine(ink, Offset(12 * u, 5 * u), Offset(12 * u, 19 * u), 2.1f * u, StrokeCap.Round)
                            } else if (icon == "book") {
                                // Open book: center fold and short text lines, no extra icon dependency.
                                drawLine(ink, Offset(12 * u, 5 * u), Offset(12 * u, 21 * u), 1.8f * u, StrokeCap.Round)
                                drawLine(ink, Offset(3 * u, 4 * u), Offset(3 * u, 19 * u), 1.8f * u, StrokeCap.Round)
                                drawLine(ink, Offset(21 * u, 4 * u), Offset(21 * u, 19 * u), 1.8f * u, StrokeCap.Round)
                                drawLine(ink, Offset(3 * u, 4 * u), Offset(12 * u, 6 * u), 1.8f * u, StrokeCap.Round)
                                drawLine(ink, Offset(12 * u, 6 * u), Offset(21 * u, 4 * u), 1.8f * u, StrokeCap.Round)
                                drawLine(ink, Offset(3 * u, 19 * u), Offset(12 * u, 21 * u), 1.8f * u, StrokeCap.Round)
                                drawLine(ink, Offset(12 * u, 21 * u), Offset(21 * u, 19 * u), 1.8f * u, StrokeCap.Round)
                                listOf(9f, 12f, 15f).forEach { y ->
                                    drawLine(ink, Offset(15 * u, y * u), Offset(18 * u, (y - .5f) * u), 1.2f * u, StrokeCap.Round)
                                }
                            } else {
                                drawLine(ink, Offset(3 * u, 7 * u), Offset(21 * u, 7 * u), 2 * u, StrokeCap.Round)
                                drawLine(ink, Offset(3 * u, 17 * u), Offset(21 * u, 17 * u), 2 * u, StrokeCap.Round)
                                drawCircle(Color.White, 3 * u, Offset(8 * u, 7 * u))
                                drawCircle(ink, 3 * u, Offset(8 * u, 7 * u), style = Stroke(2 * u))
                                drawCircle(Color.White, 3 * u, Offset(16 * u, 17 * u))
                                drawCircle(ink, 3 * u, Offset(16 * u, 17 * u), style = Stroke(2 * u))
                            }
                        }
                    }
                }
            }
            menu()
        }
    }
}

@Composable
internal fun TaskModeSelector(selected: Int, onSelect: (Int) -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(100.dp),
        color = TodayPalette.SegmentTrack,
        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().selectableGroup().padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf("任务", "定时", "知识库", "调试").forEachIndexed { index, title ->
                val isSelected = selected == index
                Surface(
                    modifier = Modifier.weight(1f).heightIn(min = 38.dp)
                        .clip(RoundedCornerShape(100.dp))
                        .selectable(selected = isSelected, role = Role.Tab, onClick = { onSelect(index) }),
                    shape = RoundedCornerShape(100.dp),
                    color = if (isSelected) TodayPalette.CardPure else Color.Transparent,
                    shadowElevation = if (isSelected) 1.dp else 0.dp,
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 6.dp)) {
                        Text(
                            text = title,
                            fontSize = 13.5.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isSelected) TodayPalette.Ink else TodayPalette.InkSecondary,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}
