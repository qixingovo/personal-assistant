package ai.pa.android.local

import androidx.compose.material3.*
import androidx.compose.runtime.*

/** Page-owned header: one title, one menu; no assistant identity/status on the library. */
@Composable
internal fun LibraryHeader(
    title: String,
    onAdd: () -> Unit,
    onSearch: () -> Unit,
    onChat: () -> Unit,
    onExport: () -> Unit,
    onOpenConnectors: () -> Unit = {},
) {
    var expanded by remember { mutableStateOf(false) }
    PageTitleHeader(title, "资料操作菜单", "book", { expanded = true }) {
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("新建文档") }, onClick = { expanded = false; onAdd() })
            DropdownMenuItem(text = { Text("搜索资料") }, onClick = { expanded = false; onSearch() })
            DropdownMenuItem(text = { Text("连接应用（日历/统计/小米健康）") }, onClick = { expanded = false; onOpenConnectors() })
            DropdownMenuItem(text = { Text("和助理聊聊") }, onClick = { expanded = false; onChat() })
            DropdownMenuItem(text = { Text("导出备份") }, onClick = { expanded = false; onExport() })
        }
    }
}
