package ai.pa.android.local

import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PhoneGuardrailsCard(
    onStatusBanner: (String) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { PhoneGuardrailPrefs(context) }

    var popupSkipEnabled by remember { mutableStateOf(prefs.isPopupSkipEnabled()) }
    var touchVisualEnabled by remember { mutableStateOf(prefs.isTouchVisualEnabled()) }
    var volumeStopEnabled by remember { mutableStateOf(prefs.isVolumeStopEnabled()) }
    var appFenceEnabled by remember { mutableStateOf(prefs.isAppFenceEnabled()) }
    var showFenceDialog by remember { mutableStateOf(false) }
    var fenceRefreshToken by remember { mutableIntStateOf(0) }

    val customCount = remember(fenceRefreshToken) { prefs.customBlockedPackages().size }
    val overrideCount = remember(fenceRefreshToken) { prefs.allowedOverridePackages().size }
    val builtInCount = PhoneAppSafetyFence.BUILT_IN_PROTECTED_PACKAGES.size

    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "执行可靠性与安全围栏",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = TodayPalette.Ink,
            )

            GuardrailToggleRow(
                title = "自动跳过开屏广告与无害弹窗",
                subtitle = "遇到开屏广告、青少年模式或暂不更新时自动跳过；含隐私协议/权限/付费词条绝不误点。",
                checked = popupSkipEnabled,
                onCheckedChange = { next ->
                    popupSkipEnabled = next
                    prefs.setPopupSkipEnabled(next)
                    onStatusBanner(if (next) "已开启安全白名单弹窗自动跳过。" else "已关闭弹窗自动跳过。")
                },
            )
            HorizontalDivider(color = TodayPalette.BorderSoft)

            GuardrailToggleRow(
                title = "执行轨迹可视化高亮",
                subtitle = "点击、长按与滑动时短暂显示透明波纹光圈与方向线（不拦截触摸，截屏前自动清除）。",
                checked = touchVisualEnabled,
                onCheckedChange = { next ->
                    touchVisualEnabled = next
                    prefs.setTouchVisualEnabled(next)
                    onStatusBanner(if (next) "已开启操作轨迹可视化高亮。" else "已关闭操作轨迹可视化高亮。")
                },
            )
            HorizontalDivider(color = TodayPalette.BorderSoft)

            GuardrailToggleRow(
                title = "双击音量减键物理急停",
                subtitle = "仅自动化运行期间监听；800ms 内连按两次音量减键立即中止全部操作并震动反馈。",
                checked = volumeStopEnabled,
                onCheckedChange = { next ->
                    volumeStopEnabled = next
                    prefs.setVolumeStopEnabled(next)
                    onStatusBanner(if (next) "已开启双击音量减键物理急停。" else "已关闭音量键物理急停。")
                },
            )
            HorizontalDivider(color = TodayPalette.BorderSoft)

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("金融 / 支付 / 敏感 App 安全围栏", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = TodayPalette.Ink)
                    Text(
                        "默认拦截银行/支付宝/云闪付/钱包/系统设置（已配内置 $builtInCount 项、自定义 $customCount 项、长期放行 $overrideCount 项）；支持单次临时放行。",
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                    )
                }
                Switch(
                    checked = appFenceEnabled,
                    onCheckedChange = { next ->
                        appFenceEnabled = next
                        prefs.setAppFenceEnabled(next)
                        onStatusBanner(if (next) "已开启金融/支付 App 安全围栏。" else "⚠️ 已关闭 App 安全围栏（高风险动作仍需确认）。")
                    },
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                OutlinedButton(
                    onClick = { showFenceDialog = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.height(30.dp),
                ) {
                    Text("管理围栏 App ›", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }

    if (showFenceDialog) {
        PhoneSafetyFenceDialog(
            prefs = prefs,
            onDismiss = { showFenceDialog = false },
            onChanged = { msg ->
                fenceRefreshToken++
                onStatusBanner(msg)
            },
        )
    }
}

@Composable
private fun GuardrailToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = TodayPalette.Ink)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private data class FenceAppRow(
    val packageName: String,
    val appLabel: String,
    val installed: Boolean,
)

@Composable
internal fun PhoneSafetyFenceDialog(
    prefs: PhoneGuardrailPrefs,
    onDismiss: () -> Unit,
    onChanged: (String) -> Unit,
) {
    val context = LocalContext.current
    var search by remember { mutableStateOf("") }
    var filterMode by remember { mutableIntStateOf(0) } // 0 = protected/custom, 1 = all
    var token by remember { mutableIntStateOf(0) }
    var apps by remember { mutableStateOf<List<FenceAppRow>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = runCatching { pm.queryIntentActivities(intent, PackageManager.MATCH_ALL) }.getOrDefault(emptyList())
            val byPkg = LinkedHashMap<String, FenceAppRow>()
            resolved.forEach { ri ->
                val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                if (pkg.isBlank() || pkg == context.packageName) return@forEach
                val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
                if (!byPkg.containsKey(pkg)) {
                    byPkg[pkg] = FenceAppRow(packageName = pkg, appLabel = label, installed = true)
                }
            }
            PhoneAppSafetyFence.BUILT_IN_PROTECTED_PACKAGES.forEach { (pkg, label) ->
                if (!byPkg.containsKey(pkg)) {
                    byPkg[pkg] = FenceAppRow(packageName = pkg, appLabel = label, installed = false)
                }
            }
            byPkg.values.sortedWith(compareByDescending<FenceAppRow> { it.installed }.thenBy { it.appLabel })
        }
        loading = false
    }

    val customBlocked = remember(token) { prefs.customBlockedPackages() }
    val allowedOverrides = remember(token) { prefs.allowedOverridePackages() }

    val visibleRows = remember(apps, search, filterMode, customBlocked, allowedOverrides) {
        val q = search.trim().lowercase()
        apps.filter { row ->
            val verdict = PhoneAppSafetyFence.evaluate(
                packageName = row.packageName,
                appLabel = row.appLabel,
                fenceEnabled = true,
                customBlocked = customBlocked,
                allowedOverrides = allowedOverrides,
            )
            val matchesFilter = if (filterMode == 0) {
                verdict.blocked || row.packageName in allowedOverrides
            } else true
            val matchesSearch = q.isBlank() ||
                row.appLabel.lowercase().contains(q) ||
                row.packageName.lowercase().contains(q)
            matchesFilter && matchesSearch
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("安全围栏 App 管理", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text("搜索应用名称或包名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = filterMode == 0,
                        onClick = { filterMode = 0 },
                        label = { Text("围栏/例外", fontSize = 12.sp) },
                    )
                    FilterChip(
                        selected = filterMode == 1,
                        onClick = { filterMode = 1 },
                        label = { Text("全部已安装应用", fontSize = 12.sp) },
                    )
                }
                if (loading) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    }
                } else if (visibleRows.isEmpty()) {
                    Text("没有匹配的应用。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                } else {
                    LazyColumn(
                        Modifier.fillMaxWidth().weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(visibleRows, key = { it.packageName }) { row ->
                            val isBuiltIn = row.packageName in PhoneAppSafetyFence.BUILT_IN_PROTECTED_PACKAGES
                            val isCustom = row.packageName in customBlocked
                            val isOverridden = row.packageName in allowedOverrides
                            val verdict = PhoneAppSafetyFence.evaluate(
                                packageName = row.packageName,
                                appLabel = row.appLabel,
                                fenceEnabled = true,
                                customBlocked = customBlocked,
                                allowedOverrides = allowedOverrides,
                            )
                            Surface(
                                color = TodayPalette.CardSoft,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            row.appLabel,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = TodayPalette.Ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            row.packageName,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TodayPalette.Muted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val tag = when {
                                            isOverridden -> "已设为长期放行"
                                            isCustom -> "自定义围栏"
                                            isBuiltIn -> "内置金融/系统保护"
                                            verdict.blocked -> "金融关键词识别"
                                            else -> "未受限制"
                                        }
                                        Text(
                                            tag,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (verdict.blocked) TodayPalette.Danger.text else TodayPalette.Success.text,
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            if (verdict.blocked) {
                                                if (isCustom) {
                                                    prefs.removeCustomBlocked(row.packageName)
                                                } else {
                                                    prefs.addAllowedOverride(row.packageName)
                                                }
                                                token++
                                                onChanged("已将「${row.appLabel}」移出安全围栏。")
                                            } else {
                                                if (isOverridden) {
                                                    prefs.removeAllowedOverride(row.packageName)
                                                } else {
                                                    prefs.addCustomBlocked(row.packageName)
                                                }
                                                token++
                                                onChanged("已将「${row.appLabel}」加入安全围栏。")
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    ) {
                                        Text(
                                            if (verdict.blocked) "移出围栏" else "加入围栏",
                                            color = if (verdict.blocked) TodayPalette.Primary else TodayPalette.Danger.text,
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    prefs.resetAppFenceDefaults()
                    token++
                    onChanged("已恢复默认金融与系统安全围栏。")
                },
            ) { Text("恢复默认") }
        },
    )
}
