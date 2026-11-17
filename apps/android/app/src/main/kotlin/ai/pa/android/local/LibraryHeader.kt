package ai.pa.android.local

import androidx.compose.material3.*
import androidx.compose.runtime.*

/** Page-owned header: one title, one menu; no assistant identity/status on the library. */
@Composable
internal fun LibraryHeader(title: String, onAdd: () -> Unit, onSearch: () -> Unit, onChat: () -> Unit, onExport: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var connections by remember { mutableStateOf(false) }
    PageTitleHeader(title, "资料操作菜单", "book", { expanded = true }) {
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("新建文档") }, onClick = { expanded = false; onAdd() })
            DropdownMenuItem(text = { Text("搜索资料") }, onClick = { expanded = false; onSearch() })
            DropdownMenuItem(text = { Text("连接应用 · 尚未接入") }, onClick = { expanded = false; connections = true })
            DropdownMenuItem(text = { Text("和助理聊聊") }, onClick = { expanded = false; onChat() })
            DropdownMenuItem(text = { Text("导出备份") }, onClick = { expanded = false; onExport() })
        }
    }
    if(connections) AlertDialog(onDismissRequest = { connections = false },
        title = { Text("连接应用") },
        text = { Text("应用连接尚未接入。当前资料保存在手机；这里没有读取其他应用，也没有建立连接。具体通道将在后续连接阶段逐项设置。") },
        confirmButton = { TextButton(onClick = { connections = false }) { Text("知道了") } })
}
