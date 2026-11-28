package ai.pa.android.local

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.time.Instant
import java.util.UUID

/** Unified A2UI / HTML interactive card model matching PC `cards.py`. */
@Serializable
internal data class InteractiveCard(
    val id: String,
    val title: String,
    val kind: String = "a2ui",
    val specJson: String = "{}",
    val html: String = "",
    val stateJson: String = "{}",
    val source: String = "android",
    val pinned: Boolean = true,
    val updatedAt: String = "",
    val lastEvent: String = "",
)

internal data class CardBridgeEvent(
    val type: String,
    val eventName: String = "",
    val payloadJson: String = "{}",
    val prompt: String = "",
    val todoTitle: String = "",
    val todoDue: String = "",
    val text: String = "",
    val message: String = "",
    val stateJson: String = "",
)

internal class InteractiveCardStore(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): List<InteractiveCard> {
        val raw = prefs.getString(KEY_CARDS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<InteractiveCard>>(raw) }
            .getOrDefault(emptyList())
            .sortedByDescending { it.updatedAt }
    }

    fun save(items: List<InteractiveCard>) {
        val sorted = items.sortedByDescending { it.updatedAt }.take(40)
        prefs.edit().putString(KEY_CARDS, json.encodeToString(sorted)).apply()
    }

    fun upsert(card: InteractiveCard): List<InteractiveCard> {
        val now = card.updatedAt.ifBlank { Instant.now().toString() }
        val normalized = card.copy(updatedAt = now, pinned = true)
        val next = listOf(normalized) + load().filterNot { it.id == card.id }
        save(next)
        return load()
    }

    fun updateState(cardId: String, statePatchJson: String, lastEvent: String = ""): List<InteractiveCard> {
        val patchObj = runCatching { json.parseToJsonElement(statePatchJson) as? JsonObject }.getOrNull()
        val now = Instant.now().toString()
        val next = load().map { c ->
            if (c.id != cardId) c
            else {
                val baseObj = runCatching { json.parseToJsonElement(c.stateJson) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
                val merged = if (patchObj != null) JsonObject(baseObj + patchObj).toString() else c.stateJson
                c.copy(stateJson = merged, updatedAt = now, lastEvent = lastEvent.ifBlank { c.lastEvent })
            }
        }
        save(next)
        return load()
    }

    fun remove(cardId: String): List<InteractiveCard> {
        val next = load().filterNot { it.id == cardId }
        save(next)
        return next
    }

    companion object {
        private const val PREFS_NAME = "pa_interactive_cards_v1"
        private const val KEY_CARDS = "cards_json"

        fun templates(): List<Pair<String, String>> = listOf(
            "habit_board" to "每日习惯打卡板",
            "weekly_chart" to "本周专注时间分布",
            "project_kanban" to "项目推进看板",
        )

        fun createFromTemplate(templateId: String): InteractiveCard {
            val id = "card_${UUID.randomUUID().toString().replace("-", "").take(10)}"
            val now = Instant.now().toString()
            return when (templateId) {
                "weekly_chart" -> InteractiveCard(
                    id = id,
                    title = "本周专注时间分布",
                    kind = "a2ui",
                    specJson = """{"type":"chart","title":"本周专注时间分布（小时）","subtitle":"支持就地微调各模块投入并回传助理分析","unit":"h","series":[{"id":"coding","label":"工程开发","value":14,"max":25,"color":"#2b5d88"},{"id":"research","label":"阅读检索","value":8,"max":25,"color":"#4caf6a"},{"id":"writing","label":"文档总结","value":5,"max":25,"color":"#e08b28"},{"id":"fitness","label":"运动健康","value":4,"max":25,"color":"#6d62b5"}],"actions":[{"id":"analyze","label":"请助理分析本周时间配比","style":"primary","intent":"send_to_assistant","prompt":"请根据我当前交互图表中的本周时间分布数据，指出过载项并给出下周优化建议。"}]}""",
                    stateJson = """{"series_values":{"coding":14,"research":8,"writing":5,"fitness":4}}""",
                    source = "template",
                    updatedAt = now,
                )
                "project_kanban" -> InteractiveCard(
                    id = id,
                    title = "项目推进看板",
                    kind = "a2ui",
                    specJson = """{"type":"board","title":"项目推进看板","subtitle":"点击卡片可切换「待做 → 进行中 → 已完成」","columns":[{"id":"todo","label":"待做"},{"id":"doing","label":"进行中"},{"id":"done","label":"已完成"}],"cards":[{"id":"c1","title":"受控个人连接器上线","tag":"0.16","default_col":"done"},{"id":"c2","title":"混合语义 RAG 知识库","tag":"0.17","default_col":"done"},{"id":"c3","title":"交互卡片双端沙盒联调","tag":"A2UI","default_col":"doing"},{"id":"c4","title":"整理本周复盘报告","tag":"文档","default_col":"todo"}],"actions":[{"id":"sync_board","label":"同步看板状态给助理","style":"primary","intent":"send_to_assistant","prompt":"这是我更新后的项目看板状态，请帮我识别下一步最关键的阻塞项。"}]}""",
                    stateJson = """{"card_columns":{"c1":"done","c2":"done","c3":"doing","c4":"todo"}}""",
                    source = "template",
                    updatedAt = now,
                )
                else -> InteractiveCard(
                    id = id,
                    title = "每日习惯打卡板",
                    kind = "a2ui",
                    specJson = """{"type":"checklist","title":"每日习惯打卡板","subtitle":"点击完成今日打卡，支持一键汇报给个人助理","items":[{"id":"water","label":"早起喝温水 300ml","hint":"唤醒代谢"},{"id":"reading","label":"深度阅读 / 论文精读 30 分钟","hint":"输出 3 条笔记"},{"id":"exercise","label":"运动拉伸 / 跑步 25 分钟","hint":"保持体能"},{"id":"review","label":"睡前复盘今日待办与明日计划","hint":"清空收件箱"}],"actions":[{"id":"report","label":"向助理汇报今日打卡进度","style":"primary","intent":"send_to_assistant","prompt":"请结合我今天的习惯打卡状态，帮我简短总结并给明天建议。"},{"id":"todo_missing","label":"把未完成项加待办","style":"ghost","intent":"add_todo","todo_title":"睡前完成今日剩余习惯打卡","todo_due":"今晚 21:30"}]}""",
                    stateJson = """{"checked":{},"streak":3}""",
                    source = "template",
                    updatedAt = now,
                )
            }
        }
    }
}

internal object InteractiveCardExtractor {
    private val A2UI_RE = Regex("```(?:a2ui|pa-card)[ \\t]*\\r?\\n([\\s\\S]*?)\\r?\\n```", RegexOption.IGNORE_CASE)
    private val HTML_RE = Regex("```html[ \\t]*\\r?\\n([\\s\\S]*?)\\r?\\n```", RegexOption.IGNORE_CASE)
    private val TITLE_RE = Regex("<title>([^<]{1,80})</title>", RegexOption.IGNORE_CASE)
    private val json = Json { ignoreUnknownKeys = true }

    fun extractCards(text: String): List<InteractiveCard> {
        val src = text.trim()
        if (src.isEmpty()) return emptyList()
        val out = mutableListOf<InteractiveCard>()
        A2UI_RE.findAll(src).forEachIndexed { idx, m ->
            val raw = m.groupValues[1].trim()
            if (raw.isNotEmpty() && raw.length <= 65_536) {
                val spec = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                if (spec != null) {
                    val title = spec.str("title").ifBlank { spec.str("type") }.ifBlank { "交互卡片 ${idx + 1}" }.take(120)
                    val cid = spec.str("id").ifBlank { "chat_a2ui_${Math.abs(raw.hashCode())}" }
                    val st = (spec["state"] as? JsonObject)?.toString() ?: "{}"
                    out += InteractiveCard(
                        id = cid,
                        title = title,
                        kind = "a2ui",
                        specJson = spec.toString(),
                        stateJson = st,
                        source = "chat",
                        pinned = false,
                        updatedAt = Instant.now().toString(),
                    )
                }
            }
        }
        HTML_RE.findAll(src).forEachIndexed { idx, m ->
            val html = m.groupValues[1].trim()
            if (html.length in 24..131_072) {
                val t = TITLE_RE.find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty().ifBlank { "交互页面 ${idx + 1}" }
                out += InteractiveCard(
                    id = "chat_html_${Math.abs(html.hashCode())}",
                    title = t.take(120),
                    kind = "html",
                    html = html,
                    source = "chat",
                    pinned = false,
                    updatedAt = Instant.now().toString(),
                )
            }
        }
        val trimmed = src
        if (out.isEmpty() && (trimmed.startsWith("<!doctype html", true) || trimmed.startsWith("<html", true))) {
            val t = TITLE_RE.find(trimmed)?.groupValues?.getOrNull(1)?.trim().orEmpty().ifBlank { "交互页面" }
            out += InteractiveCard(
                id = "chat_html_${Math.abs(trimmed.hashCode())}",
                title = t.take(120),
                kind = "html",
                html = trimmed.take(131_072),
                source = "chat",
                pinned = false,
                updatedAt = Instant.now().toString(),
            )
        }
        return out
    }

    fun extractPrimaryCard(text: String): InteractiveCard? = extractCards(text).firstOrNull()
}

internal object CardSandboxRenderer {
    private val json = Json { ignoreUnknownKeys = true }
    private const val CSP_META =
        "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:;\">"

    private fun buildBridgeScript(card: InteractiveCard): String {
        val stateObj = runCatching { json.parseToJsonElement(card.stateJson) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val initObj = buildJsonObject {
            put("cardId", card.id)
            put("platform", "android")
            put("state", stateObj)
            put("context", buildJsonObject {
                put("title", card.title)
                put("source", card.source)
            })
        }
        val payload = initObj.toString().replace("</script", "<\\/script", ignoreCase = true)
        return """
<script>
(function(){
  var __init = $payload;
  var __listeners = [];
  function __post(type, data) {
    try {
      if (window.__PA_ANDROID_BRIDGE__ && window.__PA_ANDROID_BRIDGE__.post) {
        window.__PA_ANDROID_BRIDGE__.post(JSON.stringify({ cardId: __init.cardId, type: type, payload: data || {} }));
      }
    } catch (e) {}
  }
  window.PA_CARD = {
    cardId: __init.cardId,
    platform: 'android',
    state: Object.assign({}, __init.state || {}),
    context: Object.assign({}, __init.context || {}),
    saveState: function(patch) {
      if (patch && typeof patch === 'object') {
        this.state = Object.assign({}, this.state, patch);
        __post('save_state', { state: patch });
      }
    },
    emit: function(eventName, payload) {
      __post('emit', { event_name: String(eventName || 'emit'), payload: payload || {} });
    },
    addTodo: function(title, due) {
      __post('add_todo', { todo_title: String(title || ''), todo_due: String(due || '') });
    },
    sendToAssistant: function(prompt, opts) {
      __post('send_to_assistant', Object.assign({ prompt: String(prompt || '') }, opts || {}));
    },
    copyText: function(text) {
      __post('copy_text', { text: String(text || '') });
    },
    toast: function(message) {
      __post('toast', { message: String(message || '') });
    },
    onHostUpdate: function(fn) {
      if (typeof fn === 'function') __listeners.push(fn);
    }
  };
})();
</script>
""".trimIndent()
    }

    fun buildHtml(card: InteractiveCard): String {
        val bridge = buildBridgeScript(card)
        if (card.kind == "a2ui") {
            val safeSpec = (runCatching { json.parseToJsonElement(card.specJson) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap()))
                .toString()
                .replace("</script", "<\\/script", ignoreCase = true)
            return """<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
$CSP_META
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body { font: 14px/1.55 -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; color: #1b2735; background: #ffffff; padding: 14px 16px; }
  .hd { margin-bottom: 10px; }
  .title { font-size: 16px; font-weight: 700; }
  .sub { font-size: 12.5px; color: #5f7184; margin-top: 2px; }
  .pill { font-size: 12px; color: #2b5d88; background: #e8f1fa; padding: 3px 9px; border-radius: 99px; display: inline-block; margin-top: 6px; }
  .list { display: flex; flex-direction: column; gap: 8px; margin: 12px 0; }
  .chk-row { display: flex; align-items: center; gap: 10px; padding: 10px 12px; border-radius: 12px; border: 1px solid #d7e2ee; background: #f7fafd; }
  .chk-row.done { background: #eaf7ef; border-color: #9ed9b1; }
  .chk-box { width: 18px; height: 18px; border-radius: 6px; border: 1.5px solid #2b5d88; display: flex; align-items: center; justify-content: center; font-size: 12px; flex-shrink: 0; }
  .chk-row.done .chk-box { background: #2b5d88; color: #ffffff; }
  .chk-lbl { flex: 1; font-weight: 500; }
  .chk-row.done .chk-lbl { text-decoration: line-through; color: #5f7184; }
  .chk-hint { font-size: 11.5px; color: #5f7184; }
  .bar-row { display: flex; flex-direction: column; gap: 5px; padding: 6px 0; }
  .bar-top { display: flex; justify-content: space-between; align-items: center; font-size: 13px; }
  .bar-track { height: 11px; border-radius: 99px; background: #edf2f7; overflow: hidden; }
  .bar-fill { height: 100%; border-radius: 99px; transition: width 0.2s ease; }
  .bar-ctrl { display: flex; gap: 7px; align-items: center; }
  .mini-btn { border: 1px solid #cbd7e6; background: #ffffff; border-radius: 7px; padding: 2px 9px; font-size: 13px; }
  .board-cols { display: flex; flex-direction: column; gap: 10px; margin: 12px 0; }
  .board-col { background: #f4f7fb; border: 1px solid #d7e2ee; border-radius: 12px; padding: 10px; }
  .col-hd { font-size: 12.5px; font-weight: 700; color: #2b5d88; margin-bottom: 6px; }
  .kcard { background: #ffffff; border: 1px solid #d7e2ee; border-radius: 9px; padding: 9px 11px; margin-bottom: 6px; font-size: 13px; }
  .ktag { display: inline-block; font-size: 11px; background: #e8f1fa; color: #2b5d88; border-radius: 99px; padding: 1px 7px; margin-top: 4px; }
  .metrics-grid { display: grid; grid-template-columns: repeat(2, 1fr); gap: 8px; margin: 10px 0; }
  .metric-box { background: #f4f8fc; border: 1px solid #d7e2ee; border-radius: 10px; padding: 10px; }
  .metric-val { font-size: 20px; font-weight: 700; color: #2b5d88; }
  .metric-lbl { font-size: 12px; color: #5f7184; }
  .form-field { display: flex; flex-direction: column; gap: 4px; margin-bottom: 10px; }
  .form-field label { font-size: 12.5px; font-weight: 600; color: #3d4f60; }
  .form-field input, .form-field textarea { border: 1px solid #cbd7e6; border-radius: 9px; padding: 8px 10px; font: 13.5px inherit; width: 100%; }
  .actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 14px; }
  .btn { border: 1px solid #d7e2ee; border-radius: 10px; padding: 8px 14px; font: 13px inherit; font-weight: 600; background: #f3f7fb; color: #1b2735; }
  .btn.primary { background: #2b5d88; border-color: #2b5d88; color: #ffffff; }
</style>
</head>
<body>
<div id="root"></div>
$bridge
<script>
(function(){
  var spec = $safeSpec;
  var kind = String(spec.type || spec.kind || 'checklist').toLowerCase();
  var root = document.getElementById('root');
  function el(tag, cls, text) {
    var d = document.createElement(tag);
    if (cls) d.className = cls;
    if (text !== undefined) d.textContent = text;
    return d;
  }
  function render() {
    root.innerHTML = '';
    var st = window.PA_CARD ? window.PA_CARD.state : {};
    var hd = el('div', 'hd');
    hd.appendChild(el('div', 'title', spec.title || '动态交互卡片'));
    if (spec.subtitle) hd.appendChild(el('div', 'sub', spec.subtitle));
    root.appendChild(hd);
    if (kind === 'checklist' || kind === 'habit') {
      var checked = st.checked && typeof st.checked === 'object' ? st.checked : {};
      var items = Array.isArray(spec.items) ? spec.items : [];
      var doneCnt = items.filter(function(it){ return Boolean(checked[it.id]); }).length;
      root.appendChild(el('span', 'pill', '已完成 ' + doneCnt + ' / ' + items.length + (st.streak ? (' · 连续 ' + st.streak + ' 天') : '')));
      var list = el('div', 'list');
      items.forEach(function(it) {
        var isDone = Boolean(checked[it.id]);
        var row = el('div', 'chk-row' + (isDone ? ' done' : ''));
        row.appendChild(el('span', 'chk-box', isDone ? '✓' : ''));
        row.appendChild(el('span', 'chk-lbl', it.label || it.title || it.id));
        if (it.hint) row.appendChild(el('span', 'chk-hint', it.hint));
        row.addEventListener('click', function() {
          var next = Object.assign({}, checked);
          next[it.id] = !isDone;
          window.PA_CARD.saveState({ checked: next });
          render();
        });
        list.appendChild(row);
      });
      root.appendChild(list);
    } else if (kind === 'chart') {
      var vals = st.series_values && typeof st.series_values === 'object' ? st.series_values : {};
      var series = Array.isArray(spec.series) ? spec.series : [];
      var maxV = series.reduce(function(acc, s){ return Math.max(acc, Number(s.max || 0), Number(vals[s.id] !== undefined ? vals[s.id] : s.value || 0)); }, 10);
      var unit = spec.unit || '';
      var list = el('div', 'list');
      series.forEach(function(s) {
        var cur = Number(vals[s.id] !== undefined ? vals[s.id] : (s.value || 0));
        var box = el('div', 'bar-row');
        var top = el('div', 'bar-top');
        top.appendChild(el('strong', '', s.label || s.id));
        var ctrl = el('div', 'bar-ctrl');
        var minus = el('button', 'mini-btn', '−');
        var valTxt = el('span', '', cur + (unit ? ' ' + unit : ''));
        var plus = el('button', 'mini-btn', '+');
        minus.type = 'button'; plus.type = 'button';
        minus.addEventListener('click', function() {
          var nextV = Object.assign({}, vals); nextV[s.id] = Math.max(0, cur - 1);
          window.PA_CARD.saveState({ series_values: nextV }); render();
        });
        plus.addEventListener('click', function() {
          var nextV = Object.assign({}, vals); nextV[s.id] = cur + 1;
          window.PA_CARD.saveState({ series_values: nextV }); render();
        });
        ctrl.append(minus, valTxt, plus);
        top.appendChild(ctrl);
        var track = el('div', 'bar-track');
        var fill = el('div', 'bar-fill');
        fill.style.width = Math.min(100, Math.round((cur / maxV) * 100)) + '%';
        fill.style.background = s.color || '#2b5d88';
        track.appendChild(fill);
        box.append(top, track);
        list.appendChild(box);
      });
      root.appendChild(list);
    } else if (kind === 'board' || kind === 'kanban') {
      var cols = Array.isArray(spec.columns) ? spec.columns : [{ id: 'todo', label: '待做' }, { id: 'doing', label: '进行中' }, { id: 'done', label: '已完成' }];
      var cards = Array.isArray(spec.cards) ? spec.cards : [];
      var colMap = st.card_columns && typeof st.card_columns === 'object' ? st.card_columns : {};
      var grid = el('div', 'board-cols');
      cols.forEach(function(col, ci) {
        var colBox = el('div', 'board-col');
        var itemsInCol = cards.filter(function(c){ return (colMap[c.id] || c.default_col || cols[0].id) === col.id; });
        colBox.appendChild(el('div', 'col-hd', col.label + ' (' + itemsInCol.length + ')'));
        itemsInCol.forEach(function(c) {
          var kc = el('div', 'kcard');
          kc.appendChild(el('div', '', c.title || c.id));
          if (c.tag) kc.appendChild(el('span', 'ktag', c.tag));
          kc.addEventListener('click', function() {
            var nextCol = cols[(ci + 1) % cols.length].id;
            var nextMap = Object.assign({}, colMap); nextMap[c.id] = nextCol;
            window.PA_CARD.saveState({ card_columns: nextMap }); render();
          });
          colBox.appendChild(kc);
        });
        grid.appendChild(colBox);
      });
      root.appendChild(grid);
    } else if (kind === 'metrics' || kind === 'dashboard') {
      var metrics = Array.isArray(spec.metrics) ? spec.metrics : [];
      var grid = el('div', 'metrics-grid');
      metrics.forEach(function(m) {
        var box = el('div', 'metric-box');
        box.appendChild(el('div', 'metric-val', String(m.value || '-')));
        box.appendChild(el('div', 'metric-lbl', String(m.label || '')));
        grid.appendChild(box);
      });
      root.appendChild(grid);
    } else if (kind === 'form' || kind === 'poll') {
      var formVals = st.form_values && typeof st.form_values === 'object' ? st.form_values : {};
      var fields = Array.isArray(spec.fields) ? spec.fields : [];
      fields.forEach(function(f) {
        var wrap = el('div', 'form-field');
        wrap.appendChild(el('label', '', f.label || f.id));
        var inp = el(f.multiline ? 'textarea' : 'input');
        inp.value = formVals[f.id] !== undefined ? String(formVals[f.id]) : (f.default || '');
        inp.addEventListener('change', function() {
          var nextF = Object.assign({}, formVals); nextF[f.id] = inp.value;
          window.PA_CARD.saveState({ form_values: nextF });
        });
        wrap.appendChild(inp);
        root.appendChild(wrap);
      });
    }
    var actions = Array.isArray(spec.actions) ? spec.actions : [];
    if (actions.length) {
      var bar = el('div', 'actions');
      actions.forEach(function(act) {
        var b = el('button', 'btn' + (act.style === 'primary' ? ' primary' : ''), act.label || act.id);
        b.type = 'button';
        b.addEventListener('click', function() {
          var intent = act.intent || 'emit';
          if (intent === 'send_to_assistant') {
            window.PA_CARD.sendToAssistant(act.prompt || act.label || '请结合当前卡片状态给出建议');
          } else if (intent === 'add_todo') {
            window.PA_CARD.addTodo(act.todo_title || act.label, act.todo_due || '');
          } else if (intent === 'copy_text') {
            window.PA_CARD.copyText(act.text || JSON.stringify(window.PA_CARD.state));
          } else {
            window.PA_CARD.emit(act.id || 'action', act.payload || { state: window.PA_CARD.state });
          }
        });
        bar.appendChild(b);
      });
      root.appendChild(bar);
    }
  }
  render();
})();
</script>
</body>
</html>"""
        }
        var raw = card.html.trim()
        if (!Regex("<html[\\s>]", RegexOption.IGNORE_CASE).containsMatchIn(raw)) {
            raw = "<!doctype html><html><head><meta charset=\"utf-8\">$CSP_META</head><body>$raw</body></html>"
        } else if (Regex("<head[^>]*>", RegexOption.IGNORE_CASE).containsMatchIn(raw)) {
            raw = raw.replaceFirst(Regex("<head([^>]*)>", RegexOption.IGNORE_CASE), "<head$1>$CSP_META")
        } else {
            raw = raw.replaceFirst(Regex("<html([^>]*)>", RegexOption.IGNORE_CASE), "<html$1><head>$CSP_META</head>")
        }
        return if (Regex("</body>", RegexOption.IGNORE_CASE).containsMatchIn(raw)) {
            raw.replaceFirst(Regex("</body>", RegexOption.IGNORE_CASE), "$bridge\n</body>")
        } else {
            "$raw\n$bridge"
        }
    }
}

private class AndroidCardBridgeInterface(
    private val onEvent: (CardBridgeEvent) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val json = Json { ignoreUnknownKeys = true }

    @JavascriptInterface
    fun post(raw: String?) {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty() || clean.length > 16_384) return
        val root = runCatching { json.parseToJsonElement(clean) as? JsonObject }.getOrNull() ?: return
        val type = root.str("type").trim().lowercase()
        val payload = (root["payload"] as? JsonObject) ?: JsonObject(emptyMap())
        val ev = CardBridgeEvent(
            type = type,
            eventName = payload.str("event_name").ifBlank { type },
            payloadJson = payload.toString(),
            prompt = payload.str("prompt").ifBlank { payload.str("message") },
            todoTitle = payload.str("todo_title").ifBlank { payload.str("title") },
            todoDue = payload.str("todo_due").ifBlank { payload.str("due") },
            text = payload.str("text"),
            message = payload.str("message"),
            stateJson = (payload["state"] as? JsonObject)?.toString().orEmpty(),
        )
        mainHandler.post { onEvent(ev) }
    }
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
internal fun InteractiveCardDialog(
    card: InteractiveCard,
    bridgeNotice: String,
    canSyncCloud: Boolean,
    syncBusy: Boolean,
    onEvent: (InteractiveCard, CardBridgeEvent) -> Unit,
    onPin: (InteractiveCard) -> Unit,
    onSyncCloud: () -> Unit,
    onSaveHtml: ((String) -> Unit)?,
    onDismiss: () -> Unit,
) {
    val renderedHtml = remember(card.id, card.kind, card.specJson, card.html) { CardSandboxRenderer.buildHtml(card) }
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
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(onClick = onDismiss) { Text("‹ 关闭") }
                    Text(
                        card.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = TodayPalette.Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (!card.pinned) {
                            TextButton(onClick = { onPin(card) }) { Text("📌 固定") }
                        }
                        if (canSyncCloud) {
                            TextButton(onClick = onSyncCloud, enabled = !syncBusy) { Text("☁ 同步") }
                        }
                        if (card.kind == "html" && onSaveHtml != null) {
                            TextButton(onClick = { onSaveHtml(card.html) }) { Text("保存") }
                        }
                    }
                }
                if (bridgeNotice.isNotBlank()) {
                    Surface(
                        color = TodayPalette.PrimaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            bridgeNotice,
                            style = MaterialTheme.typography.labelMedium,
                            color = TodayPalette.Primary,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        )
                    }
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
                            settings.setSupportMultipleWindows(false)
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                                    val scheme = request?.url?.scheme?.lowercase().orEmpty()
                                    val host = request?.url?.host?.lowercase().orEmpty()
                                    return if ((scheme == "http" || scheme == "https") && host != "local.pa.card") {
                                        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                    } else null
                                }
                            }
                            addJavascriptInterface(AndroidCardBridgeInterface { ev -> onEvent(card, ev) }, "__PA_ANDROID_BRIDGE__")
                            loadDataWithBaseURL("https://local.pa.card/", renderedHtml, "text/html", "UTF-8", null)
                        }
                    },
                    update = { web ->
                        if (web.tag != "${card.id}:${renderedHtml.hashCode()}") {
                            web.tag = "${card.id}:${renderedHtml.hashCode()}"
                            web.loadDataWithBaseURL("https://local.pa.card/", renderedHtml, "text/html", "UTF-8", null)
                        }
                    },
                )
            }
        }
    }
}

@Composable
internal fun TodayInteractiveCardsSection(
    cards: List<InteractiveCard>,
    expanded: Boolean,
    canSyncCloud: Boolean,
    syncBusy: Boolean,
    onToggleExpanded: () -> Unit,
    onOpenCard: (InteractiveCard) -> Unit,
    onAddTemplate: (String) -> Unit,
    onSyncCloud: () -> Unit,
    onRemoveCard: (String) -> Unit,
) {
    var templateMenu by remember { mutableStateOf(false) }
    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onToggleExpanded),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("🧩 动态交互卡片", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                    Text(
                        if (cards.isEmpty()) "支持打卡板、交互图表、看板，可跨电脑/手机同步" else "已固定 ${cards.size} 张交互卡片（点击展开交互）",
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    Box {
                        TextButton(onClick = { templateMenu = true }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("+ 模板")
                        }
                        DropdownMenu(expanded = templateMenu, onDismissRequest = { templateMenu = false }) {
                            InteractiveCardStore.templates().forEach { (tplId, label) ->
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = { templateMenu = false; onAddTemplate(tplId) },
                                )
                            }
                        }
                    }
                    if (canSyncCloud) {
                        TextButton(onClick = onSyncCloud, enabled = !syncBusy, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                            Text(if (syncBusy) "…" else "☁ 同步")
                        }
                    }
                    Text(if (expanded) "收起" else "展开", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Primary)
                }
            }
            AnimatedVisibility(visible = expanded && cards.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    cards.take(6).forEach { card ->
                        Surface(
                            color = TodayPalette.CardSoft,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                            modifier = Modifier.fillMaxWidth().clickable { onOpenCard(card) },
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(card.title, style = MaterialTheme.typography.titleSmall, color = TodayPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val sub = listOfNotNull(
                                        if (card.kind == "a2ui") "A2UI 交互卡片" else "HTML 沙盒",
                                        card.lastEvent.takeIf { it.isNotBlank() },
                                    ).joinToString(" · ")
                                    Text(sub, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(onClick = { onOpenCard(card) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) { Text("打开") }
                                    TextButton(onClick = { onRemoveCard(card.id) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                                        Text("✕", color = TodayPalette.Muted)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
