package ai.pa.android.local

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

internal data class BriefingPreference(
    val content: String = "",
    val notificationRequested: Boolean = false,
    val time: String = "",
)

/** Local user intent only. This store never starts generation, scheduling or notifications. */
internal class BriefingPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("briefing_preferences", Context.MODE_PRIVATE)

    fun load(period: String): BriefingPreference {
        validatePeriod(period)
        return synchronized(prefs) {
            BriefingPreference(
                content = prefs.getString("${period}_content", "") ?: "",
                notificationRequested = prefs.getBoolean("${period}_notification_requested", false),
                time = prefs.getString("${period}_time", "") ?: "",
            )
        }
    }

    fun save(period: String, value: BriefingPreference) {
        validatePeriod(period)
        require(value.content.length <= 2000) { "内容偏好最多 2000 字" }
        require(validBriefingTime(value.time)) { "时间请使用 HH:mm（00:00 至 23:59），或留空" }
        synchronized(prefs) {
            check(
                prefs.edit()
                    .putString("${period}_content", value.content)
                    .putBoolean("${period}_notification_requested", value.notificationRequested)
                    .putString("${period}_time", value.time)
                    .commit(),
            ) { "早晚报偏好保存失败，请检查设备存储空间后重试" }
        }
    }

    private fun validatePeriod(period: String) {
        require(period == "morning" || period == "evening") { "早晚报时段仅支持 morning 或 evening" }
    }
}

private fun validBriefingTime(time: String): Boolean =
    time.isEmpty() || Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]").matches(time)

private val briefingPreferenceSaver = listSaver<BriefingPreference, Any>(
    save = { listOf(it.content, it.notificationRequested, it.time) },
    restore = { BriefingPreference(it[0] as String, it[1] as Boolean, it[2] as String) },
)

/** The caller owns visibility. A successful save keeps this sheet open for the other period. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun BriefingPreferencesSheet(onDismiss: () -> Unit, onSaved: () -> Unit = {}) {
    val context = LocalContext.current
    val store = remember(context) { BriefingPreferences(context) }
    var period by rememberSaveable { mutableStateOf("morning") }
    var morningSaved by rememberSaveable(stateSaver = briefingPreferenceSaver) {
        mutableStateOf(store.load("morning"))
    }
    var eveningSaved by rememberSaveable(stateSaver = briefingPreferenceSaver) {
        mutableStateOf(store.load("evening"))
    }
    var morningDraft by rememberSaveable(stateSaver = briefingPreferenceSaver) { mutableStateOf(morningSaved) }
    var eveningDraft by rememberSaveable(stateSaver = briefingPreferenceSaver) { mutableStateOf(eveningSaved) }
    var showDiscard by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var savedMessage by rememberSaveable { mutableStateOf<String?>(null) }
    val dirty = morningDraft != morningSaved || eveningDraft != eveningSaved
    val hasUnsavedChanges by rememberUpdatedState(dirty)
    val draft = if (period == "morning") morningDraft else eveningDraft
    val updateDraft: (BriefingPreference) -> Unit = {
        if (period == "morning") morningDraft = it else eveningDraft = it
        error = null
        savedMessage = null
    }
    val requestDismiss: () -> Unit = {
        if (dirty) showDiscard = true else onDismiss()
    }
    // Let Material3 own system back and sheet gestures; gate every attempt to hide a dirty sheet.
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { next ->
            if (next == SheetValue.Hidden && hasUnsavedChanges) {
                showDiscard = true
                false
            } else true
        },
    )

    ModalBottomSheet(
        onDismissRequest = requestDismiss,
        sheetState = sheetState,
        containerColor = TodayPalette.CardPure,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "编辑早晚报", modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge, color = TodayPalette.Ink,
                )
                IconButton(onClick = requestDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "关闭早晚报偏好", tint = TodayPalette.Ink)
                }
            }
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(100.dp))
                    .background(TodayPalette.SegmentTrack).padding(3.dp).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf("morning" to "早间", "evening" to "晚间").forEach { (key, label) ->
                    val selected = period == key
                    Text(
                        label,
                        modifier = Modifier.weight(1f).clip(RoundedCornerShape(100.dp))
                            .background(if (selected) TodayPalette.CardPure else TodayPalette.SegmentTrack)
                            .selectable(selected = selected, role = Role.Tab, onClick = {
                                period = key
                                error = null
                                savedMessage = null
                            }).padding(vertical = 10.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        color = if (selected) TodayPalette.Ink else TodayPalette.InkSecondary,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("内容偏好", style = MaterialTheme.typography.titleMedium)
                Text(
                    "写下你希望早晚报关注的内容。这里仅记录偏好，不代表实时抓取或自动生成承诺。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedTextField(
                value = draft.content,
                onValueChange = { updateDraft(draft.copy(content = it.take(2000))) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 150.dp),
                placeholder = { Text("例如：关注科技资讯、行业动态，顺便学一点英语") },
                minLines = 4,
                maxLines = 7,
                supportingText = { Text("${draft.content.length}/2000") },
                shape = RoundedCornerShape(18.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("添加偏好建议", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("科技资讯", "行业动态", "学英语", "长知识").forEach { topic ->
                        AssistChip(onClick = {
                            val content = if (draft.content.isEmpty()) topic else "${draft.content}\n$topic"
                            if (content.length <= 2000) updateDraft(draft.copy(content = content))
                            else error = "内容已接近 2000 字，请精简后再添加"
                        }, label = { Text(topic) })
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("开启该时段提醒", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "勾选并填写时间后，当早晚报功能总开关与系统通知权限开启时按时提醒。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = draft.notificationRequested,
                    onCheckedChange = { updateDraft(draft.copy(notificationRequested = it)) },
                )
            }
            OutlinedTextField(
                value = draft.time,
                onValueChange = { updateDraft(draft.copy(time = it)) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("提醒时间（可留空）") },
                placeholder = { Text("HH:mm") },
                supportingText = { Text("使用 24 小时制，00:00 至 23:59；留空则不安排该时段提醒。") },
                isError = !validBriefingTime(draft.time),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                shape = RoundedCornerShape(16.dp),
            )
            Text(
                "默认仅发送本地提醒（不消耗模型额度）；早晚报总开关、可选自动生成与安静时段可在今日页展开卡片或「设置 → 通知与提醒」调整。",
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer).padding(14.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            savedMessage?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }
            Button(
                onClick = {
                    val result = runCatching { store.save(period, draft) }
                    if (result.isSuccess) {
                        if (period == "morning") morningSaved = draft else eveningSaved = draft
                        error = null
                        savedMessage = "已保存${if (period == "morning") "早间" else "晚间"}偏好"
                        onSaved()
                    } else {
                        error = result.exceptionOrNull()?.message ?: "早晚报偏好保存失败，请重试"
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("保存${if (period == "morning") "早间" else "晚间"}偏好") }
        }
    }
    if (showDiscard) {
        AlertDialog(
            onDismissRequest = { showDiscard = false },
            title = { Text("丢弃未保存的修改？") },
            text = { Text("早间或晚间仍有未保存的偏好。关闭后会丢弃这些修改，已保存的内容会保留。") },
            confirmButton = {
                TextButton(onClick = {
                    showDiscard = false
                    onDismiss()
                }) { Text("丢弃并关闭") }
            },
            dismissButton = { TextButton(onClick = { showDiscard = false }) { Text("继续编辑") } },
        )
    }
}
