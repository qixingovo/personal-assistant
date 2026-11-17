package ai.pa.android.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.pa.android.data.ChatMessage
import ai.pa.android.data.ChatStreamEvent
import ai.pa.android.data.PaAuthException
import ai.pa.android.data.PaClient
import ai.pa.android.ui.theme.PaColors
import ai.pa.android.ui.theme.PaDimens
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 聊天条目：用户直接展示；assistant 流式累积 streamingText。 */
private data class ChatEntry(
    val id: String,
    val role: String,
    val text: String,
    val streamingText: String = "",
    val isStreaming: Boolean = false,
)

/**
 * 聊天屏。对齐 web ChatView：
 *  - 用户消息近黑气泡、圆角；assistant 无气泡、纯文本
 *  - 底部 pill 输入框 + 圆形发送按钮
 *  - SSE 流式增量累积（textDelta）
 */
@Composable
fun ChatScreen(client: PaClient) {
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf(listOf<ChatEntry>()) }
    var input by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var streamJob by remember { mutableStateOf<Job?>(null) }

    fun append(entry: ChatEntry) {
        entries = entries + entry
    }

    fun patch(id: String, transform: (ChatEntry) -> ChatEntry) {
        entries = entries.map { if (it.id == id) transform(it) else it }
    }

    fun handleSend() {
        val text = input.trim()
        if (text.isEmpty() || sending) return
        sending = true
        error = null
        input = ""

        val userEntry = ChatEntry(id = "user-${System.currentTimeMillis()}", role = "user", text = text)
        append(userEntry)

        val assistantId = "assistant-${System.currentTimeMillis()}"
        append(ChatEntry(id = assistantId, role = "assistant", text = "", streamingText = "", isStreaming = true))

        scope.launch {
            try {
                val resp = client.sendMessage(text)
                streamJob = scope.launch {
                    client.streamChat(resp.conversationId, text).collect { evt ->
                        when (evt) {
                            is ChatStreamEvent.TextDelta -> {
                                patch(assistantId) { it.copy(streamingText = it.streamingText + evt.delta) }
                            }
                            is ChatStreamEvent.Done -> {
                                patch(assistantId) { it.copy(isStreaming = false) }
                            }
                            is ChatStreamEvent.StreamError -> {
                                patch(assistantId) { it.copy(isStreaming = false) }
                                error = evt.message
                            }
                            else -> {}
                        }
                    }
                }
            } catch (e: PaAuthException) {
                error = e.message
                patch(assistantId) { it.copy(isStreaming = false) }
            } catch (e: Exception) {
                android.util.Log.e("PaChat", "streamChat 失败", e)
                error = "发送失败，请重试"
                patch(assistantId) { it.copy(isStreaming = false) }
            } finally {
                sending = false
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 消息列表
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                horizontal = PaDimens.PagePadding,
                vertical = 12.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            if (entries.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("暂无文字消息", fontSize = 13.sp, color = PaColors.Muted)
                    }
                }
            }
            items(entries, key = { it.id }) { entry ->
                if (entry.role == "user") {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Column(
                            modifier = Modifier
                                .clip(RoundedCornerShape(24.dp))
                                .background(PaColors.Ink)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                        ) {
                            Text(entry.text, fontSize = 14.sp, color = Color.White)
                        }
                    }
                } else {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (entry.streamingText.isNotEmpty()) {
                            Row(verticalAlignment = Alignment.Top) {
                                Text(
                                    text = entry.streamingText,
                                    fontSize = 14.sp,
                                    lineHeight = 20.sp,
                                    color = PaColors.Ink,
                                    modifier = Modifier.weight(1f),
                                )
                                if (entry.isStreaming) {
                                    Text(
                                        text = "▍",
                                        fontSize = 14.sp,
                                        color = PaColors.Faint,
                                        modifier = Modifier.padding(start = 4.dp),
                                    )
                                }
                            }
                        }
                        if (entry.isStreaming && entry.streamingText.isEmpty()) {
                            Text("…", fontSize = 14.sp, color = PaColors.Faint)
                        }
                    }
                }
            }
        }

        // 错误条
        if (error != null) {
            Text(
                text = error!!,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PaDimens.PagePadding, vertical = 4.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(PaColors.DangerSoft)
                    .padding(14.dp),
                fontSize = 13.sp,
                color = PaColors.Danger,
            )
        }

        // 输入区：不铺底色，让页面渐变透上来
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PaDimens.PagePadding, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            IconButton(onClick = { /* 添加附件：web 端同为空实现 */ }) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = "添加附件",
                    tint = PaColors.Muted,
                )
            }
            TextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(PaColors.Surface)
                    .heightIn(min = 48.dp),
                placeholder = { Text("点击输入或按住说话…", color = PaColors.Faint) },
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp, color = PaColors.Ink),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = PaColors.Surface,
                    unfocusedContainerColor = PaColors.Surface,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { handleSend() }),
                singleLine = true,
            )
            Spacer(modifier = Modifier.width(4.dp))
            IconButton(
                onClick = { handleSend() },
                enabled = !sending && input.trim().isNotEmpty(),
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(PaColors.Ink),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Send,
                    contentDescription = "发送",
                    tint = Color.White,
                )
            }
        }
    }
}
