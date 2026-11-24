package ai.pa.android.local

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject

@Composable
internal fun TodoIndexView(m: LocalViewModel, navigate: (() -> Unit) -> Unit, modifier: Modifier = Modifier) {
    val todos = m.data.rows("todos")
    val current = TodoDates.currentTodos(todos)
    var modeName by rememberSaveable { mutableStateOf(TodoDates.Kind.CREATED.name) }
    var showSource by rememberSaveable { mutableStateOf(false) }
    val mode = TodoDates.Kind.valueOf(modeName)
    val groups = TodoDates.grouped(todos, mode)
    val dates = groups.keys.sortedWith(
        compareByDescending<String> { Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(it) }.thenByDescending { it }
    )

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "todo_wiki_header") {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("待办 Wiki 索引", style = MaterialTheme.typography.titleLarge, color = TodayPalette.Ink)
                Text("待办原文是唯一事实来源；三个日期视图只保存链接，方便检索，不复制正文。", color = TodayPalette.InkSecondary, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = m::rebuildTodoIndex, enabled = !m.busy && !m.dirty) { Text("重建索引") }
                    TextButton(onClick = { navigate { m.closeFile(); m.tab = 1 } }) { Text("今日待办") }
                }
            }
        }
        item(key = "todo_current_header") {
            Text("当前待办（${current.size}）", style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
            Text("包含全部未完成和今日完成；次日自动收起昨日完成，历史仍保留在按完成日期中。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
        }
        if(current.isEmpty()) item(key = "todo_current_empty") { Text("暂无当前事项", color = TodayPalette.Muted) }
        items(current, key = { "current:${it.str("id")}" }) { todo ->
            WikiTodoCard(todo, m.busy) { navigate { m.openFile(todo.str("path")) } }
        }
        item(key = "todo_date_modes") {
            Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("日期索引", style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
                Row(Modifier.fillMaxWidth()) {
                    listOf(
                        TodoDates.Kind.CREATED to "添加日期",
                        TodoDates.Kind.DUE to "截止日期",
                        TodoDates.Kind.COMPLETED to "完成日期",
                    ).forEach { (kind, label) ->
                        TextButton(onClick = { modeName = kind.name }, modifier = Modifier.weight(1f)) {
                            Text(label, fontWeight = if(mode == kind) FontWeight.Bold else FontWeight.Normal,
                                color = if(mode == kind) TodayPalette.Primary else TodayPalette.Muted)
                        }
                    }
                }
            }
        }
        if(dates.isEmpty()) item(key = "todo_dates_empty") { Text("此索引暂无事项", color = TodayPalette.Muted) }
        dates.forEach { date ->
            item(key = "date_header:${mode.name}:$date") {
                Text(date, style = MaterialTheme.typography.titleSmall, color = TodayPalette.InkSecondary,
                    modifier = Modifier.padding(top = 6.dp))
            }
            items(groups.getValue(date), key = { "date:${mode.name}:$date:${it.str("id")}" }) { todo ->
                WikiTodoCard(todo, m.busy) { navigate { m.openFile(todo.str("path")) } }
            }
        }
        item(key = "todo_source_toggle") {
            TextButton(onClick = { showSource = !showSource }) {
                Text(if(showSource || m.dirty) "收起 Wiki Markdown" else "查看 Wiki Markdown 与手写区")
            }
        }
        if(showSource || m.dirty) item(key = "todo_source") {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("标记之间由应用维护；个人笔记写在标记外。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                OutlinedTextField(m.content, { m.content = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
                    label = { Text("Markdown 内容") }, shape = RoundedCornerShape(14.dp))
                TextButton(onClick = m::saveFile, enabled = !m.busy && (m.dirty || m.revision == null)) { Text("保存手写区") }
            }
        }
    }
}

@Composable
private fun WikiTodoCard(todo: JsonObject, busy: Boolean, onClick: () -> Unit) {
    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth().clickable(enabled = !busy, onClick = onClick),
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(todo.str("title"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
            TodoTimeSummary(todo)
        }
    }
}
