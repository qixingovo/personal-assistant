package ai.pa.android.local

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.webkit.WebView
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/** #1 System Share Target payload extracted from ACTION_SEND / ACTION_SEND_MULTIPLE. */
internal data class IncomingSharePayload(
    val text: String = "",
    val uris: List<Uri> = emptyList(),
) {
    val isNotEmpty: Boolean get() = text.isNotBlank() || uris.isNotEmpty()
}

internal object ShareIntentExtractor {
    fun extract(intent: Intent?): IncomingSharePayload? {
        if (intent == null) return null
        val action = intent.action ?: return null
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty().trim()
        val extraText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
        val text = listOf(subject, extraText).filter { it.isNotBlank() }.distinct().joinToString("\n")
        val uris = mutableListOf<Uri>()
        if (action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val single = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (single != null) uris += single
        } else {
            @Suppress("DEPRECATION")
            val multi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (multi != null) uris.addAll(multi)
        }
        val payload = IncomingSharePayload(text = text, uris = uris.distinct())
        return payload.takeIf { it.isNotEmpty }
    }
}

/** #3 Native Android speech-to-text helper (Activity or inline RecognitionService). */
internal object VoiceSpeechHelper {
    fun buildIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.CHINA.toLanguageTag())
        putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出你的需求…")
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    }

    fun isAvailable(context: Context): Boolean =
        runCatching { buildIntent().resolveActivity(context.packageManager) != null }.getOrDefault(false)

    fun isInlineServiceAvailable(context: Context): Boolean =
        runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)

    fun extractTranscript(data: Intent?): String =
        data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty()
}

internal class InlineVoiceRecognizer(
    private val context: Context,
    private val onTranscript: (String) -> Unit,
    private val onStatusHint: (String) -> Unit,
    private val onListeningChanged: (Boolean) -> Unit,
) {
    private var recognizer: SpeechRecognizer? = null

    fun start() {
        stop()
        val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (sr == null) {
            onListeningChanged(false)
            onStatusHint("已唤起输入法，可直接点击键盘上的语音键说话")
            return
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                onListeningChanged(true)
                onStatusHint("正在聆听，请说话…（再点一次结束）")
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { onListeningChanged(false) }
            override fun onError(error: Int) {
                onListeningChanged(false)
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "未识别到清晰语音，可重试或使用输入法语音键"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "需要录音权限才能语音转文字"
                    else -> "语音识别暂不可用，可直接点击键盘上的语音键说话"
                }
                onStatusHint(msg)
                destroy()
            }
            override fun onResults(results: Bundle?) {
                onListeningChanged(false)
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) onTranscript(text)
                destroy()
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer = sr
        val started = runCatching {
            sr.startListening(VoiceSpeechHelper.buildIntent())
            true
        }.getOrDefault(false)
        if (!started) {
            onListeningChanged(false)
            onStatusHint("已唤起输入法，可直接点击键盘上的语音键说话")
            destroy()
        }
    }

    fun stop() {
        runCatching { recognizer?.stopListening() }
        onListeningChanged(false)
    }

    fun destroy() {
        runCatching { recognizer?.destroy() }
        recognizer = null
        onListeningChanged(false)
    }
}

/** #5 Interactive HTML block detector & sandboxed WebView previewer. */
internal object HtmlBlockExtractor {
    private val FENCE_RE = Regex("```html\\s*\\r?\\n([\\s\\S]*?)\\r?\\n```", RegexOption.IGNORE_CASE)

    fun extractHtml(text: String): String? {
        val fenced = FENCE_RE.find(text)?.groupValues?.getOrNull(1)?.trim()
        if (!fenced.isNullOrBlank() && fenced.length >= 24) return fenced
        val trimmed = text.trim()
        if (trimmed.startsWith("<!doctype html", ignoreCase = true) || trimmed.startsWith("<html", ignoreCase = true)) {
            return trimmed
        }
        return null
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun HtmlPreviewDialog(
    html: String,
    onSaveToAssistantFolder: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(
            color = TodayPalette.CardPure,
            modifier = Modifier.fillMaxSize().systemBarsPadding(),
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(onClick = onDismiss) { Text("‹ 关闭") }
                    Text("交互页面预览", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                    TextButton(onClick = { onSaveToAssistantFolder(html) }) { Text("保存 HTML") }
                }
                HorizontalDivider(color = TodayPalette.BorderSoft)
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = false
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            loadDataWithBaseURL("https://local.pa.preview/", html, "text/html", "UTF-8", null)
                        }
                    },
                    update = { web ->
                        web.loadDataWithBaseURL("https://local.pa.preview/", html, "text/html", "UTF-8", null)
                    },
                )
            }
        }
    }
}

/** #6 Contextual next-step follow-up suggestion chips (zero extra tokens/latency). */
internal object FollowUpSuggester {
    fun suggest(replyText: String): List<String> {
        val t = replyText.trim()
        if (t.length < 18) return emptyList()
        return when {
            Regex("取件码|快递|包裹|驿站").containsMatchIn(t) ->
                listOf("只看今天新到的快递", "帮我记一条取快递待办")
            Regex("邮件|发件人|收件箱|网易邮箱").containsMatchIn(t) ->
                listOf("帮我读一下最相关那封邮件的正文", "把需要跟进的事项记成待办")
            Regex("步数|睡眠|心率|健康").containsMatchIn(t) ->
                listOf("给我一份本周作息改善建议", "对比最近几天的运动趋势")
            Regex("代码|函数|报错|bug|python|kotlin|html", RegexOption.IGNORE_CASE).containsMatchIn(t) ->
                listOf("给我一个可直接运行的完整示例", "帮我梳理潜在边界问题")
            Regex("设个提醒|设提醒|定个闹钟|设闹钟|提醒你|开赛|报名截止|几点提醒").containsMatchIn(t) ->
                listOf("好的，提前半小时设个闹钟", "记成待办并提前提醒我")
            Regex("待办|日程|安排|计划|闹钟").containsMatchIn(t) ->
                listOf("帮我按优先级排个顺序", "检查一下和系统日历有没有冲突")
            Regex("获奖|奖项|[一二三特]等奖|金奖|银奖|铜奖|奖学金|获奖名单|成绩（初稿）").containsMatchIn(t) ->
                listOf("记录下这个奖项到获奖与佐证", "提取其中的个人与获奖信息")
            Regex("论文|报告|总结|要点|大纲").containsMatchIn(t) ->
                listOf("提炼成 3 条核心结论", "转成结构化表格输出")
            else ->
                listOf("展开说说具体步骤", "精简成 3 条要点")
        }
    }
}

internal data class ChatLiveProgressState(
    val active: Boolean = false,
    val stageLabel: String = "",
    val streamingReply: String = "",
    val startedAtMillis: Long = 0L,
)

/** Process-wide UI telemetry for the active chat turn (thinking stage + streamed prose). */
internal object ChatLiveProgressBus {
    private val gate = Any()
    private val _state = MutableStateFlow(ChatLiveProgressState())
    val state: StateFlow<ChatLiveProgressState> = _state.asStateFlow()

    fun start(stage: String) = synchronized(gate) {
        _state.value = ChatLiveProgressState(
            active = true,
            stageLabel = stage,
            streamingReply = "",
            startedAtMillis = System.currentTimeMillis(),
        )
    }

    fun updateStage(stage: String) = synchronized(gate) {
        val current = _state.value
        if (!current.active) {
            _state.value = ChatLiveProgressState(
                active = true,
                stageLabel = stage,
                streamingReply = "",
                startedAtMillis = System.currentTimeMillis(),
            )
        } else {
            _state.value = current.copy(stageLabel = stage)
        }
    }

    fun appendChunk(delta: String) = synchronized(gate) {
        if (delta.isEmpty()) return@synchronized
        val current = _state.value
        val nextReply = current.streamingReply + delta
        val nextStage = if (current.streamingReply.isEmpty()) "正在生成回复…" else current.stageLabel
        _state.value = current.copy(
            active = true,
            stageLabel = nextStage,
            streamingReply = nextReply,
            startedAtMillis = if (current.startedAtMillis > 0L) current.startedAtMillis else System.currentTimeMillis(),
        )
    }

    fun clear() = synchronized(gate) {
        _state.value = ChatLiveProgressState()
    }
}

@Composable
internal fun LiveThinkingOrStreamingBubble(
    live: ChatLiveProgressState,
    onCancel: () -> Unit,
) {
    var elapsedMs by remember(live.startedAtMillis) { mutableLongStateOf(0L) }
    LaunchedEffect(live.startedAtMillis, live.active) {
        if (live.active) {
            val base = if (live.startedAtMillis > 0L) live.startedAtMillis else System.currentTimeMillis()
            while (true) {
                elapsedMs = (System.currentTimeMillis() - base).coerceAtLeast(0L)
                delay(120L)
            }
        }
    }
    val pulseTransition = rememberInfiniteTransition(label = "thinkingDotPulse")
    val dotAlpha by pulseTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "thinkingDotAlpha",
    )
    val secondsLabel = String.format(Locale.US, "%.1fs", elapsedMs / 1000.0)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.Start,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.92f).widthIn(max = 560.dp),
            shape = RoundedCornerShape(topStart = 6.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp),
            color = TodayPalette.CardPure,
            border = BorderStroke(1.dp, TodayPalette.BorderSoft),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 15.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .alpha(dotAlpha)
                            .background(TodayPalette.Primary, CircleShape),
                    )
                    Text(
                        text = live.stageLabel.ifBlank { "正在思考…" },
                        style = MaterialTheme.typography.labelLarge,
                        color = TodayPalette.Primary,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = secondsLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                    )
                    TextButton(
                        onClick = onCancel,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 28.dp),
                    ) {
                        Text("停止", fontSize = 12.sp, color = TodayPalette.Muted)
                    }
                }
                if (live.streamingReply.isNotBlank()) {
                    HorizontalDivider(color = TodayPalette.BorderSoft)
                    val body = remember(live.streamingReply) {
                        DeepSeekWebTools.splitSourcesFooter(live.streamingReply).body
                    }
                    ReadableMarkdown(body)
                }
            }
        }
    }
}

@Composable
internal fun FollowUpChipsBar(
    suggestions: List<String>,
    enabled: Boolean,
    onPick: (String) -> Unit,
) {
    if (suggestions.isEmpty()) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        suggestions.forEach { text ->
            Surface(
                color = TodayPalette.CardPure.copy(alpha = 0.92f),
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(1.dp, TodayPalette.Primary.copy(alpha = 0.25f)),
                modifier = Modifier.clickable(enabled = enabled) { onPick(text) },
            ) {
                Text(
                    text,
                    style = MaterialTheme.typography.labelMedium,
                    color = TodayPalette.Primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}
