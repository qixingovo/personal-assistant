package ai.pa.android.local

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Only working actions and accurate capability status, not a simulated subscription screen. */
@Composable
internal fun SettingsHome(m: LocalViewModel, back: () -> Unit, model: () -> Unit, export: () -> Unit, previewBackup: () -> Unit) {
    val context = LocalContext.current
    val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    BackHandler(onBack = back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = back, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 返回") }
            Text("设置", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 6.dp))
        }
        SettingsSection("模型服务") {
            Text("当前模型：${m.modelName.ifBlank { "尚未配置" }}", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text("使用你配置的云端服务。额度与费用以服务商账单为准，本应用暂未统计。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            TextButton(onClick = model, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("配置模型与电脑地址 ›") }
        }
        SettingsSection("数据与隐私") {
            TextButton(onClick = export, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("导出 Markdown 与状态备份 ZIP ›") }
            TextButton(onClick = previewBackup, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("校验并预览备份（只读） ›") }
            Text("个人资料、记忆、待办和聊天保存在手机应用存储中，可离线查看和编辑。", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text("调用模型时会发送当前聊天上下文，以及相关领域资料摘要；独立任务使用自己的上下文。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            Text("API Key 在手机通过 Android Keystore 加密保存。备份包含活动 Markdown 与助理状态、版本清单和校验值，排除凭据、偏好及归档原文。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            Text(if(restoreAcceptanceEnabled(context)) "恢复验收版：预览后可确认恢复到空白应用。已有个人数据时停止。" else "当前只校验与预览，不覆盖资料；实际恢复尚未开放。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
        }
        SettingsSection("能力与连接") {
            Text("已具备：云端文字对话、本地记忆与待办、独立文本任务。", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text("电脑执行端：可选配置，任务页可手动发送及读取结果；连接状态以实际请求结果为准。手机不执行 Shell。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            Text("应用连接、微信通道、技能管理、图片与文件理解：尚未接入。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
        }
        SettingsSection("通知与后台") {
            Text("系统提醒与定时执行尚未接入。填写提醒要求只保存记录。", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text("当前没有常驻后台服务，系统可能终止运行；已中断任务需显式重试。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            TextButton(onClick = {
                runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }
                    .onFailure { m.error = "打开系统应用设置失败，请从手机系统设置进入" }
            }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("打开系统应用设置 ›") }
        }
        SettingsSection("关于个人助理") {
            Text("版本 $version · 手机本地优先", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text("电脑可选，模型可在云端运行。当前为测试版本，功能状态以实际页面说明为准。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
            content()
        }
    }
}
