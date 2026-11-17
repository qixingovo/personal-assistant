package ai.pa.android.local

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Compact reader header; task list keeps its own larger page title. */
@Composable
internal fun TaskReaderHeader(onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onBack) { Text("‹ 任务列表") }
        Text("任务结果", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 12.dp))
    }
}

/** Page-specific title instead of stacking a second heading below the chat identity bar. */
@Composable
internal fun PageTitleHeader(title: String, actionLabel: String, icon: String, onAction: () -> Unit, menu: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 88.dp).padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontSize = 28.sp, color = Color(0xFF28394B), modifier = Modifier.weight(1f))
        Box {
            FilledIconButton(onClick = onAction, shape = CircleShape, modifier = Modifier.size(48.dp).semantics { contentDescription = actionLabel }, colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.White.copy(alpha = .85f), contentColor = Color(0xFF28394B))) {
                Canvas(Modifier.size(24.dp)) {
                    val ink = Color(0xFF28394B)
                    val u = size.width / 24f
                    if(icon == "add") {
                        drawLine(ink, Offset(5*u,12*u),Offset(19*u,12*u),2.2f*u,StrokeCap.Round)
                        drawLine(ink, Offset(12*u,5*u),Offset(12*u,19*u),2.2f*u,StrokeCap.Round)
                    } else if(icon == "book") {
                        // Open book: center fold and short text lines, no extra icon dependency.
                        drawLine(ink,Offset(12*u,5*u),Offset(12*u,21*u),1.8f*u,StrokeCap.Round)
                        drawLine(ink,Offset(3*u,4*u),Offset(3*u,19*u),1.8f*u,StrokeCap.Round)
                        drawLine(ink,Offset(21*u,4*u),Offset(21*u,19*u),1.8f*u,StrokeCap.Round)
                        drawLine(ink,Offset(3*u,4*u),Offset(12*u,6*u),1.8f*u,StrokeCap.Round)
                        drawLine(ink,Offset(12*u,6*u),Offset(21*u,4*u),1.8f*u,StrokeCap.Round)
                        drawLine(ink,Offset(3*u,19*u),Offset(12*u,21*u),1.8f*u,StrokeCap.Round)
                        drawLine(ink,Offset(12*u,21*u),Offset(21*u,19*u),1.8f*u,StrokeCap.Round)
                        listOf(9f,12f,15f).forEach { y -> drawLine(ink,Offset(15*u,y*u),Offset(18*u,(y-.5f)*u),1.2f*u,StrokeCap.Round) }
                    } else {
                        drawLine(ink,Offset(3*u,7*u),Offset(21*u,7*u),2*u,StrokeCap.Round)
                        drawLine(ink,Offset(3*u,17*u),Offset(21*u,17*u),2*u,StrokeCap.Round)
                        drawCircle(Color.White,3*u,Offset(8*u,7*u)); drawCircle(ink,3*u,Offset(8*u,7*u),style=Stroke(2*u))
                        drawCircle(Color.White,3*u,Offset(16*u,17*u)); drawCircle(ink,3*u,Offset(16*u,17*u),style=Stroke(2*u))
                    }
                }
            }
            menu()
        }
    }
}

@Composable
internal fun TaskModeSelector(selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf("任务", "定时").forEachIndexed { index, title ->
            FilterChip(selected = selected == index, onClick = { onSelect(index) }, label = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Text(title, fontSize = 17.sp) } }, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = CircleShape,
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Color.White, containerColor = Color(0xFF8EB1CC).copy(alpha = .5f)), border = null)
        }
    }
}
