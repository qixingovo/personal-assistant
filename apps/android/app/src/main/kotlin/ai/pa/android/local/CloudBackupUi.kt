package ai.pa.android.local

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

/**
 * R2 / CR-028 / CR-029 Cloud Backup & Safe Restore section embedded in SettingsHome.
 * Account login automatically binds a per-account Bearer token (server-issued) and a
 * zero-knowledge locally derived AES-256-GCM encryption key (never leaves the phone).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CloudBackupSection(m: LocalViewModel) {
    val view = m.cloudBackupView
    var showAuth by remember { mutableStateOf(false) }
    var showManualConfig by remember { mutableStateOf(false) }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    var showSnapshots by remember { mutableStateOf(false) }
    var promptPassForUpload by remember { mutableStateOf(false) }
    var promptPassForSnapshot by remember { mutableStateOf<CloudBackupSnapshot?>(null) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("账号与云端备份", style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
                StatusBadge(
                    when {
                        view.loggedIn -> "已登录 · ${view.username}"
                        view.configured -> "手动配置"
                        else -> "未登录"
                    },
                    if (view.configured) TodayPalette.Success else TodayPalette.Neutral,
                )
            }
            Text(
                if (view.loggedIn) {
                    "已自动绑定专属访问 Token 与本机 AES-256 加密密钥（服务器只存密文并保留最近 10 份，不存密码与密钥）；换新机登录同一账号即可恢复。"
                } else {
                    "登录或注册账号后，自动签发专属访问 Token 并按账号密码在手机本地派生 AES-256 加密密钥，无需手动复制 Token 或另记口令；备份含个人资料、待办、聊天与任务，不含 API Key。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = TodayPalette.InkSecondary,
            )
            if (view.lastBackupAt.isNotBlank() || view.lastBackupStatus.isNotBlank()) {
                val timeLabel = LibraryPresentation.formatCompactTime(view.lastBackupAt)
                Text(
                    buildString {
                        if (timeLabel.isNotBlank()) append("最近成功：$timeLabel")
                        if (view.lastBackupStatus.isNotBlank()) {
                            if (isNotEmpty()) append(" · ")
                            append(view.lastBackupStatus)
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.Muted,
                )
            }
            if (m.cloudBackupMessage.isNotBlank()) {
                Surface(
                    color = TodayPalette.CardSoft,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(m.cloudBackupMessage, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                        TextButton(onClick = m::clearCloudBackupMessage, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                            Text("知道了")
                        }
                    }
                }
            }
            if (m.cloudBackupBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (view.configured) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Wi-Fi 每日自动备份", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                        Text("默认关闭；开启后仅在连接 Wi-Fi 时每日自动加密上传", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                    Switch(
                        checked = view.autoWifiEnabled,
                        onCheckedChange = m::setCloudAutoWifi,
                        enabled = !m.cloudBackupBusy,
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!view.loggedIn) {
                    TextButton(
                        onClick = { showAuth = true },
                        enabled = !m.cloudBackupBusy,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) { Text("账号登录 / 注册 ›") }
                }
                if (view.configured) {
                    TextButton(
                        onClick = {
                            if (!view.hasPassphrase) promptPassForUpload = true else m.runCloudBackupNow()
                        },
                        enabled = !m.cloudBackupBusy,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) { Text("立即加密备份 ›") }
                    TextButton(
                        onClick = { m.loadCloudSnapshots { showSnapshots = true } },
                        enabled = !m.cloudBackupBusy,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) { Text("云端快照与恢复 ›") }
                    TextButton(
                        onClick = { showLogoutConfirm = true },
                        enabled = !m.cloudBackupBusy,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) { Text("退出账号", color = TodayPalette.Danger.text) }
                }
            }
        }
    }

    if (showAuth) {
        CloudAccountAuthDialog(
            defaultEndpoint = view.endpoint,
            busy = m.cloudBackupBusy,
            onDismiss = { showAuth = false },
            onSubmit = { isRegister, endpoint, username, password ->
                m.authenticateCloudAccount(isRegister, endpoint, username, password) {
                    showAuth = false
                }
            },
            onOpenManual = {
                showAuth = false
                showManualConfig = true
            },
        )
    }

    if (showManualConfig) {
        CloudBackupManualConfigDialog(
            view = view,
            busy = m.cloudBackupBusy,
            onDismiss = { showManualConfig = false },
            onSave = { endpoint, token, clearToken, pass, clearPass ->
                m.saveCloudBackupConfig(endpoint, token, clearToken, pass, clearPass) {
                    showManualConfig = false
                }
            },
        )
    }

    if (showLogoutConfirm) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirm = false },
            title = { Text("退出云备份账号？") },
            text = {
                Text(
                    "退出后会撤销本机访问 Token、清除本机 KeyStore 中的加密密钥并关闭 Wi-Fi 自动备份；手机上已有的个人资料、待办、聊天与云端已有快照都不会被删除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = TodayPalette.InkSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { showLogoutConfirm = false; m.logoutCloudAccount() },
                    enabled = !m.cloudBackupBusy,
                ) { Text("确认退出", color = TodayPalette.Danger.text) }
            },
            dismissButton = { TextButton(onClick = { showLogoutConfirm = false }) { Text("取消") } },
        )
    }

    if (promptPassForUpload) {
        CloudPassphrasePromptDialog(
            title = "输入本次加密口令",
            hint = "本次口令仅用于本次本地 AES-256-GCM 加密，不会保存。恢复时必须输入相同口令。",
            confirmLabel = "加密并上传",
            onDismiss = { promptPassForUpload = false },
            onConfirm = { pass ->
                promptPassForUpload = false
                m.runCloudBackupNow(passphraseOverride = pass)
            },
        )
    }

    promptPassForSnapshot?.let { snap ->
        CloudPassphrasePromptDialog(
            title = "输入备份解密口令",
            hint = "请输入创建这份云端备份时使用的加密口令；解密校验通过后会先展示预览差异，不会直接覆盖本机数据。",
            confirmLabel = "下载并解密预览",
            onDismiss = { promptPassForSnapshot = null },
            onConfirm = { pass ->
                promptPassForSnapshot = null
                m.prepareCloudRestore(snap, passphraseOverride = pass)
            },
        )
    }

    if (showSnapshots) {
        CloudSnapshotsDialog(
            snapshots = m.cloudSnapshots,
            retention = m.cloudRetention,
            busy = m.cloudBackupBusy,
            onDismiss = { showSnapshots = false },
            onRefresh = { m.loadCloudSnapshots() },
            onPreviewRestore = { snap ->
                showSnapshots = false
                if (view.hasPassphrase) {
                    m.prepareCloudRestore(snap)
                } else {
                    promptPassForSnapshot = snap
                }
            },
            onDelete = { snap -> m.deleteCloudSnapshot(snap.id) },
        )
    }

    m.cloudRestoreCandidate?.let { candidate ->
        CloudRestoreConfirmDialog(
            candidate = candidate,
            busy = m.cloudBackupBusy || m.busy,
            onDismiss = m::dismissCloudRestore,
            onConfirm = { allowOverwrite -> m.confirmCloudRestore(allowOverwrite) },
        )
    }
}

@Composable
private fun CloudAccountAuthDialog(
    defaultEndpoint: String,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (Boolean, String, String, String) -> Unit,
    onOpenManual: () -> Unit,
) {
    var isRegister by remember { mutableStateOf(false) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var showAdvanced by remember { mutableStateOf(false) }
    var endpoint by remember(defaultEndpoint) { mutableStateOf(defaultEndpoint) }
    var localError by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isRegister) "注册云备份账号" else "登录云备份账号") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !isRegister,
                        onClick = { isRegister = false; localError = "" },
                        label = { Text("登录已有账号") },
                    )
                    FilterChip(
                        selected = isRegister,
                        onClick = { isRegister = true; localError = "" },
                        label = { Text("注册新账号") },
                    )
                }
                Text(
                    "账号密码仅在手机本地拆分派生：登录校验值发往服务器自动签发专属 Token，加密密钥留在手机 KeyStore 从不上传；请牢记你的账号密码（遗忘无法解密云端备份）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = TodayPalette.InkSecondary,
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it; localError = "" },
                    label = { Text("用户名（3～40 位字母/数字/._@-）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it; localError = "" },
                    label = { Text("密码（至少 6 位，建议 8 位以上）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                )
                if (isRegister) {
                    OutlinedTextField(
                        value = confirmPassword,
                        onValueChange = { confirmPassword = it; localError = "" },
                        label = { Text("再次确认密码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    )
                }
                if (localError.isNotBlank()) {
                    Text(localError, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Danger.text)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { showAdvanced = !showAdvanced },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) { Text(if (showAdvanced) "收起服务器设置" else "自定义服务器") }
                    TextButton(
                        onClick = onOpenManual,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) { Text("手动 Token 模式") }
                }
                if (showAdvanced) {
                    OutlinedTextField(
                        value = endpoint,
                        onValueChange = { endpoint = it },
                        label = { Text("云备份服务地址（HTTPS）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val u = username.trim()
                    val p = password.trim()
                    when {
                        u.length < 3 -> localError = "请输入至少 3 位用户名"
                        p.length < CloudBackupCrypto.MIN_PASSPHRASE_LENGTH -> localError = "密码至少需要 ${CloudBackupCrypto.MIN_PASSPHRASE_LENGTH} 位"
                        isRegister && p != confirmPassword.trim() -> localError = "两次输入的密码不一致"
                        else -> {
                            localError = ""
                            onSubmit(isRegister, endpoint, u, p)
                        }
                    }
                },
                enabled = !busy,
            ) { Text(if (isRegister) "注册并登录" else "登录") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun CloudBackupManualConfigDialog(
    view: CloudBackupSettingsView,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (String, String, Boolean, String, Boolean) -> Unit,
) {
    var endpoint by remember(view.endpoint) { mutableStateOf(view.endpoint) }
    var token by remember { mutableStateOf("") }
    var clearToken by remember { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var clearPassphrase by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("高级：手动 Token 配置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "一般直接用账号登录即可自动绑定 Token 与加密密钥；仅在使用自管静态 Token 时需要手动填写。",
                    style = MaterialTheme.typography.bodySmall,
                    color = TodayPalette.InkSecondary,
                )
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = { endpoint = it },
                    label = { Text("云备份服务地址（HTTPS）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it; if (it.isNotEmpty()) clearToken = false },
                    label = { Text(if (view.hasToken) "访问 Token（留空保持已保存）" else "访问 Token") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                )
                if (view.hasToken) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = clearToken, onCheckedChange = { clearToken = it; if (it) token = "" })
                        Text("清除已保存 Token", style = MaterialTheme.typography.bodySmall)
                    }
                }
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it; if (it.isNotEmpty()) clearPassphrase = false },
                    label = { Text(if (view.hasPassphrase) "AES-256 加密口令（留空保持已保存）" else "AES-256 加密口令（至少 6 位）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                )
                if (view.hasPassphrase) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = clearPassphrase, onCheckedChange = { clearPassphrase = it; if (it) passphrase = "" })
                        Text("清除本机保存的加密口令", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(endpoint, token, clearToken, passphrase, clearPassphrase) },
                enabled = !busy && endpoint.isNotBlank(),
            ) { Text("保存配置") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("返回") } },
    )
}

@Composable
private fun CloudPassphrasePromptDialog(
    title: String,
    hint: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var pass by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(hint, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    label = { Text("备份加密口令") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(pass) }, enabled = pass.trim().length >= CloudBackupCrypto.MIN_PASSPHRASE_LENGTH) {
                Text(confirmLabel)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun CloudSnapshotsDialog(
    snapshots: List<CloudBackupSnapshot>,
    retention: Int,
    busy: Boolean,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onPreviewRestore: (CloudBackupSnapshot) -> Unit,
    onDelete: (CloudBackupSnapshot) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("云端加密快照（${snapshots.size}/$retention）") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (snapshots.isEmpty()) {
                    Text("云端还没有备份快照。点击「立即加密备份」即可上传第一份。", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Muted)
                } else {
                    snapshots.forEach { snap ->
                        val timeText = LibraryPresentation.formatCompactTime(snap.createdAt).ifBlank { snap.createdAt }
                        val triggerLabel = when (snap.trigger) {
                            "auto_wifi" -> "Wi-Fi 自动"
                            "pre_restore_safety" -> "恢复前保护"
                            else -> "手动备份"
                        }
                        val kb = "%.1f".format(snap.cipherBytes / 1024.0)
                        Surface(
                            color = TodayPalette.CardSoft,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("$timeText · $triggerLabel", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                Text(
                                    "版本 ${snap.appVersion.ifBlank { "-" }} · 文档 ${snap.documents} · 待办 ${snap.todos} · 消息 ${snap.events} · 密文 $kb KB",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TodayPalette.InkSecondary,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(
                                        onClick = { onPreviewRestore(snap) },
                                        enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                                    ) { Text("校验并预览恢复") }
                                    TextButton(
                                        onClick = { onDelete(snap) },
                                        enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                                    ) { Text("删除", color = TodayPalette.Danger.text) }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onRefresh, enabled = !busy) { Text("刷新列表") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun CloudRestoreConfirmDialog(
    candidate: LocalViewModel.CloudRestoreCandidate,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (Boolean) -> Unit,
) {
    val preview = candidate.preview
    val isBlank = candidate.target.blank
    val blockedPending = preview.planInspection?.blockedPending ?: 0
    var showDiff by remember { mutableStateOf(false) }
    var confirmOverwriteChecked by remember(candidate.snapshot.id) { mutableStateOf(false) }
    val counts = preview.comparisons.orEmpty().groupingBy { it.difference }.eachCount()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isBlank) "云端快照校验预览（空白整包恢复）" else "云端快照校验预览（覆盖恢复）") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("解密与 SHA-256 校验已全部通过。", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Success.text)
                Text(
                    "备份时间：${LibraryPresentation.formatCompactTime(preview.createdAt)}\n" +
                        "应用版本：${preview.appVersion}\n" +
                        "文档 ${preview.documents} 篇（含日记 ${preview.diaryDocuments} 篇）· 待办 ${preview.todos} 项 · 聊天 ${preview.events} 条 · 任务 ${preview.tasks} 个",
                    style = MaterialTheme.typography.bodySmall,
                    color = TodayPalette.Ink,
                )
                if (!isBlank) {
                    Surface(
                        color = TodayPalette.Warning.container,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, TodayPalette.Warning.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("本机已有个人数据", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Warning.text, fontWeight = FontWeight.SemiBold)
                            Text(
                                "差异统计：备份独有 ${counts[BackupDifference.NEW] ?: 0} · 相同 ${counts[BackupDifference.SAME] ?: 0} · 同名不同 ${counts[BackupDifference.CONFLICT] ?: 0} · 仅本机现有 ${counts[BackupDifference.LOCAL_ONLY] ?: 0}",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.Warning.text,
                            )
                            Text(
                                "执行覆盖恢复前，系统会自动把当前本机数据打包校验为一份本地保护快照；若中途发生异常，原子事务会自动回滚到恢复前状态。",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.InkSecondary,
                            )
                        }
                    }
                    if (!preview.comparisons.isNullOrEmpty()) {
                        TextButton(onClick = { showDiff = !showDiff }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                            Text(if (showDiff) "收起差异明细" else "查看逐项差异（${preview.comparisons.size}）")
                        }
                        if (showDiff) {
                            preview.comparisons.take(40).forEach { row ->
                                Text("${row.difference.label} · ${row.path}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                            }
                        }
                    }
                }
                if (blockedPending > 0) {
                    Text("该备份包含 $blockedPending 条待处理计划，按安全规则暂不允许自动恢复。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Danger.text)
                } else if (!isBlank) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = confirmOverwriteChecked, onCheckedChange = { confirmOverwriteChecked = it })
                        Text("我已核对预览差异，同意先自动留本机保护快照再覆盖恢复", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(!isBlank) },
                enabled = !busy && blockedPending == 0 && (isBlank || confirmOverwriteChecked),
            ) {
                Text(if (isBlank) "确认整包恢复" else "确认覆盖恢复")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
