package ai.pa.android.local

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** No normal screen can initialize its ViewModel until recovery has finished. */
@Composable
internal fun RestoreStartup() {
    val context = LocalContext.current.applicationContext
    var attempt by remember { mutableIntStateOf(0) }
    var outcome by remember { mutableStateOf<Result<BlankRestoreTransaction.Outcome>?>(null) }
    var dismissed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(attempt) {
        outcome = try {
            Result.success(withContext(Dispatchers.IO) { LocalRuntime.get(context).store.startupRestoreOutcome })
        } catch(e: CancellationException) {
            throw e
        } catch(e: Exception) {
            Result.failure(e)
        }
    }
    val current = outcome
    if(current == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    } else if(current.isFailure) {
        MaterialTheme {
            AlertDialog(onDismissRequest = {}, title = { Text("恢复状态需要检查") },
                text = { Text("应用尚未打开资料。请保留备份和现有数据，不要清空应用数据。可以重试检查。") },
                confirmButton = { TextButton(onClick = { outcome = null; attempt++ }) { Text("重试检查") } })
        }
    } else {
        LocalApp()
        val message = when(current.getOrThrow()) {
            BlankRestoreTransaction.Outcome.NONE -> null
            BlankRestoreTransaction.Outcome.STAGING_DISCARDED -> "上次恢复在写入前中断，原有资料保持不变。"
            BlankRestoreTransaction.Outcome.ROLLED_BACK -> "上次恢复未提交，已回滚到恢复前的资料。"
            BlankRestoreTransaction.Outcome.COMMITTED -> "上次恢复已提交，已保留导入的资料。"
        }
        if(message != null && !dismissed) MaterialTheme {
            AlertDialog(onDismissRequest = { dismissed = true }, title = { Text("上次备份恢复") },
                text = { Text(message) },
                confirmButton = { TextButton(onClick = { dismissed = true }) { Text("知道了") } })
        }
    }
}
