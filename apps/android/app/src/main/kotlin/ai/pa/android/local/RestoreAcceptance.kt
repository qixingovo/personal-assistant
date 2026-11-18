package ai.pa.android.local

import ai.pa.android.BuildConfig
import android.content.Context

internal fun restoreAcceptanceEnabled(context: Context): Boolean =
    BuildConfig.RESTORE_ACCEPTANCE && context.packageName == "ai.pa.android.cowork.restoretest"

internal fun restoreFailureMessage(error: Exception): String = when ((error as? LocalStore.StoreException)?.code) {
    "RESTORE_TARGET_NOT_BLANK", "RESTORE_TARGET_CHANGED" -> "本机数据已变化，恢复已停止。请重新选择备份并核对预览。"
    "RESTORE_PENDING_PLAN" -> "备份中有待处理计划需要核对，未开始恢复。"
    "RESTORE_ARCHIVE_CHANGED" -> "备份文件已变化，恢复已停止。请重新选择文件。"
    else -> if(error is BackupArchive.Invalid) "备份重新校验未通过，未开始恢复。" else
        "恢复未能确认完成。请退出并重新打开应用，让它检查未完成的事务；保留原备份。"
}
