(() => {
  const A2UI_RE = /```(?:a2ui|pa-card)[ \t]*\r?\n([\s\S]*?)\r?\n```/gi;
  const HTML_RE = /```html[ \t]*\r?\n([\s\S]*?)\r?\n```/gi;

  function escHtml(str) {
    return String(str == null ? '' : str)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function extractFromMarkdown(text) {
    const src = String(text || '').trim();
    if (!src) return [];
    const cards = [];
    let m;
    A2UI_RE.lastIndex = 0;
    while ((m = A2UI_RE.exec(src)) !== null) {
      try {
        const spec = JSON.parse(m[1].trim());
        if (spec && typeof spec === 'object') {
          cards.push({
            id: String(spec.id || `inline_a2ui_${cards.length + 1}`),
            title: String(spec.title || spec.type || `交互卡片 ${cards.length + 1}`).slice(0, 120),
            kind: 'a2ui',
            spec,
            html: '',
            state: spec.state && typeof spec.state === 'object' ? spec.state : {},
          });
        }
      } catch {}
    }
    HTML_RE.lastIndex = 0;
    while ((m = HTML_RE.exec(src)) !== null) {
      const html = m[1].trim();
      if (html.length >= 24 && html.length <= 130000) {
        const tm = /<title>([^<]{1,80})<\/title>/i.exec(html);
        cards.push({
          id: `inline_html_${cards.length + 1}`,
          title: (tm ? tm[1].trim() : `交互页面 ${cards.length + 1}`).slice(0, 120),
          kind: 'html',
          spec: {},
          html,
          state: {},
        });
      }
    }
    return cards;
  }

  function buildBridgeScript(card, nonce, platform = 'desktop') {
    const payload = JSON.stringify({
      cardId: String(card.id || ''),
      platform,
      state: card.state && typeof card.state === 'object' ? card.state : {},
      context: { title: String(card.title || ''), source: String(card.source || '') },
    }).replace(/<\/script/gi, '<\\/script');
    const safeNonce = JSON.stringify(String(nonce || ''));

    return `<script>
(function(){
  var __init = ${payload};
  var __nonce = ${safeNonce};
  var __listeners = [];
  function __post(type, data) {
    try {
      window.parent.postMessage({ __paCard: true, nonce: __nonce, cardId: __init.cardId, type: type, payload: data || {} }, '*');
    } catch (e) {}
  }
  window.PA_CARD = {
    cardId: __init.cardId,
    platform: __init.platform,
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
      var body = Object.assign({ prompt: String(prompt || '') }, opts || {});
      __post('send_to_assistant', body);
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
  window.addEventListener('message', function(ev) {
    var d = ev && ev.data;
    if (!d || d.__paHost !== true || d.nonce !== __nonce) return;
    if (d.state && typeof d.state === 'object') window.PA_CARD.state = d.state;
    __listeners.forEach(function(fn) { try { fn(d); } catch(e) {} });
  });
  function reportHeight() {
    var h = Math.max(160, Math.min(820, (document.body ? document.body.scrollHeight : 220) + 12));
    __post('resize', { height: h });
  }
  window.addEventListener('load', function() {
    reportHeight();
    if (typeof ResizeObserver !== 'undefined' && document.body) {
      new ResizeObserver(reportHeight).observe(document.body);
    }
  });
})();
<\/script>`;
  }

  function renderA2uiInnerHtml(card) {
    const specJson = JSON.stringify(card.spec || {}).replace(/<\/script/gi, '<\\/script');
    return `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:;">
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body {
    font: 13.5px/1.5 -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif;
    color: #1b2735; background: #ffffff; padding: 14px 16px;
  }
  .hd { margin-bottom: 10px; }
  .title { font-size: 15.5px; font-weight: 700; color: #1b2735; }
  .sub { font-size: 12px; color: #5f7184; margin-top: 2px; }
  .list { display: flex; flex-direction: column; gap: 7px; margin: 10px 0; }
  .chk-row {
    display: flex; align-items: center; gap: 9px; padding: 8px 10px; border-radius: 10px;
    border: 1px solid #d7e2ee; background: #f7fafd; cursor: pointer; user-select: none;
  }
  .chk-row.done { background: #eaf7ef; border-color: #9ed9b1; }
  .chk-box {
    width: 17px; height: 17px; border-radius: 5px; border: 1.5px solid #2b5d88;
    display: flex; align-items: center; justify-content: center; font-size: 11px; flex-shrink: 0;
  }
  .chk-row.done .chk-box { background: #2b5d88; color: #ffffff; }
  .chk-lbl { flex: 1; font-weight: 500; }
  .chk-row.done .chk-lbl { text-decoration: line-through; color: #5f7184; }
  .chk-hint { font-size: 11.5px; color: #5f7184; }
  .bar-row { display: flex; flex-direction: column; gap: 4px; padding: 6px 0; }
  .bar-top { display: flex; justify-content: space-between; align-items: center; font-size: 12.5px; }
  .bar-track { height: 10px; border-radius: 99px; background: #edf2f7; overflow: hidden; }
  .bar-fill { height: 100%; border-radius: 99px; transition: width 0.2s ease; }
  .bar-ctrl { display: flex; gap: 6px; align-items: center; }
  .mini-btn {
    border: 1px solid #cbd7e6; background: #ffffff; color: #1b2735; border-radius: 6px;
    padding: 1px 7px; font-size: 12px; cursor: pointer;
  }
  .board-cols { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 8px; margin: 10px 0; }
  .board-col { background: #f4f7fb; border: 1px solid #d7e2ee; border-radius: 10px; padding: 8px; }
  .col-hd { font-size: 12px; font-weight: 700; color: #2b5d88; margin-bottom: 6px; }
  .kcard {
    background: #ffffff; border: 1px solid #d7e2ee; border-radius: 8px; padding: 7px 9px;
    margin-bottom: 6px; cursor: pointer; font-size: 12.5px;
  }
  .kcard:hover { border-color: #2b5d88; }
  .ktag { display: inline-block; font-size: 10.5px; background: #e8f1fa; color: #2b5d88; border-radius: 99px; padding: 1px 6px; margin-top: 3px; }
  .metrics-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(120px, 1fr)); gap: 8px; margin: 10px 0; }
  .metric-box { background: #f4f8fc; border: 1px solid #d7e2ee; border-radius: 10px; padding: 10px; }
  .metric-val { font-size: 19px; font-weight: 700; color: #2b5d88; }
  .metric-lbl { font-size: 11.5px; color: #5f7184; margin-top: 2px; }
  .form-field { display: flex; flex-direction: column; gap: 4px; margin-bottom: 8px; }
  .form-field label { font-size: 12px; font-weight: 600; color: #3d4f60; }
  .form-field input, .form-field select, .form-field textarea {
    border: 1px solid #cbd7e6; border-radius: 8px; padding: 6px 8px; font: 13px inherit; width: 100%;
  }
  .actions { display: flex; flex-wrap: wrap; gap: 7px; margin-top: 12px; }
  .btn {
    border: 1px solid #d7e2ee; border-radius: 9px; padding: 6px 12px; font: 12.5px inherit;
    font-weight: 600; cursor: pointer; background: #f3f7fb; color: #1b2735;
  }
  .btn.primary { background: #2b5d88; border-color: #2b5d88; color: #ffffff; }
  .pill { font-size: 11.5px; color: #2b5d88; background: #e8f1fa; padding: 2px 8px; border-radius: 99px; display: inline-block; margin-top: 4px; }
</style>
</head>
<body>
<div id="root"></div>
<script>
(function(){
  var spec = ${specJson};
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
          var nextV = Object.assign({}, vals);
          nextV[s.id] = Math.max(0, cur - 1);
          window.PA_CARD.saveState({ series_values: nextV });
          render();
        });
        plus.addEventListener('click', function() {
          var nextV = Object.assign({}, vals);
          nextV[s.id] = cur + 1;
          window.PA_CARD.saveState({ series_values: nextV });
          render();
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
          kc.title = '点击流转到下一列';
          kc.addEventListener('click', function() {
            var nextCol = cols[(ci + 1) % cols.length].id;
            var nextMap = Object.assign({}, colMap);
            nextMap[c.id] = nextCol;
            window.PA_CARD.saveState({ card_columns: nextMap });
            render();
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
        inp.placeholder = f.placeholder || '';
        inp.addEventListener('change', function() {
          var nextF = Object.assign({}, formVals);
          nextF[f.id] = inp.value;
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

  window.addEventListener('DOMContentLoaded', render);
  if (document.readyState !== 'loading') render();
})();
<\/script>
</body>
</html>`;
  }

  function buildSrcdoc(card, nonce) {
    const bridge = buildBridgeScript(card, nonce, 'desktop');
    if (card.kind === 'a2ui') {
      const base = renderA2uiInnerHtml(card);
      return base.replace('<div id="root"></div>', `<div id="root"></div>\n${bridge}`);
    }
    const cspMeta = `<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:;">`;
    let raw = String(card.html || '').trim();
    if (!/<html[\s>]/i.test(raw)) {
      raw = `<!doctype html><html><head><meta charset="utf-8">${cspMeta}</head><body>${raw}</body></html>`;
    } else if (/<head[^>]*>/i.test(raw)) {
      raw = raw.replace(/<head([^>]*)>/i, `<head$1>${cspMeta}`);
    } else {
      raw = raw.replace(/<html([^>]*)>/i, `<html$1><head>${cspMeta}</head>`);
    }
    if (/<\/body>/i.test(raw)) {
      return raw.replace(/<\/body>/i, `${bridge}\n</body>`);
    }
    return raw + '\n' + bridge;
  }

  const activeMounts = new WeakMap();

  function mount(container, card, handlers = {}) {
    if (!container || !card) return;
    const prevCleanup = activeMounts.get(container);
    if (typeof prevCleanup === 'function') prevCleanup();

    container.innerHTML = '';
    const nonce = Math.random().toString(36).slice(2) + Date.now().toString(36);
    const frame = document.createElement('iframe');
    frame.className = 'pa-card-frame';
    frame.setAttribute('sandbox', 'allow-scripts');
    frame.style.width = '100%';
    frame.style.minHeight = '220px';
    frame.style.border = '1px solid #d7e2ee';
    frame.style.borderRadius = '12px';
    frame.style.background = '#ffffff';
    frame.srcdoc = buildSrcdoc(card, nonce);

    const onMsg = (ev) => {
      if (ev.source !== frame.contentWindow) return;
      const d = ev.data;
      if (!d || d.__paCard !== true || d.nonce !== nonce) return;
      const payload = d.payload && typeof d.payload === 'object' ? d.payload : {};
      if (d.type === 'resize' && Number.isFinite(Number(payload.height))) {
        frame.style.height = `${Math.max(180, Math.min(820, Number(payload.height)))}px`;
        return;
      }
      if (typeof handlers.onEvent === 'function') {
        handlers.onEvent(String(d.type || 'emit'), payload, card);
      }
    };
    window.addEventListener('message', onMsg);
    container.appendChild(frame);

    activeMounts.set(container, () => {
      window.removeEventListener('message', onMsg);
    });
  }

  window.PACardSandbox = {
    extractFromMarkdown,
    buildSrcdoc,
    mount,
  };
})();
