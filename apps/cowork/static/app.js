(() => {
  const state = {
    view: 'tasks',
    showArchived: false,
    onlyOngoing: false,
    search: '',
    libSearch: '',
    tasks: [],
    selectedId: null,
    detail: null,
    tab: 'result',
    selectedFile: null,
    libFiles: [],
    libPath: null,
    libRev: null,
    libSavedContent: '',
    runners: [],
    activeRunner: 'dsh',
    taskDebugFilter: 'all',
    ragSourceFilter: '',
    ragDocFilter: '',
    ragDocs: [],
    debugCategory: 'all',
    debugKeyword: '',
    cards: [],
    selectedCardId: null,
    cardEvents: [],
    renderedTaskCardsKey: '',
  };

  const roleLabels = {
    implement: '开发',
    explore: '只读探索',
    plan: '方案规划',
    verification: '只读验收',
  };

  const $ = (id) => document.getElementById(id);
  const statusMap = {
    draft: '草稿', queued: '排队中', running: '执行中',
    completed: '已完成', failed: '失败', cancelled: '已停止',
    cancelling: '停止中', needs_review: '待核对',
  };

  function toast(msg) {
    const el = $('toast');
    el.textContent = msg;
    el.hidden = false;
    clearTimeout(toast._t);
    toast._t = setTimeout(() => { el.hidden = true; }, 2200);
  }

  function shortTime(iso) {
    if (!iso) return '';
    try {
      return new Date(iso).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' });
    } catch { return iso; }
  }

  function cleanTitle(t) {
    const raw = (t.title || '').trim();
    if (!raw) return '未命名任务';
    return raw.replace(/（wb_[a-f0-9]+）/i, '').trim() || raw;
  }

  async function api(url, opts = {}) {
    const init = { headers: { 'Content-Type': 'application/json' }, ...opts };
    if (init.body && typeof init.body !== 'string') init.body = JSON.stringify(init.body);
    const r = await fetch(url, init);
    const data = await r.json().catch(() => ({}));
    if (!r.ok) throw new Error(data.error || `HTTP ${r.status}`);
    return data;
  }

  /** Safe lightweight Markdown renderer using DOM nodes (no innerHTML injection). */
  function renderMarkdownInto(container, text) {
    container.innerHTML = '';
    const src = (text || '').replace(/\r\n/g, '\n');
    const blocks = src.split(/(```[\s\S]*?```)/g);

    function appendInline(parent, line) {
      const parts = line.split(/(`[^`]+`|\*\*[^*]+\*\*)/g);
      parts.forEach((p) => {
        if (!p) return;
        if (p.startsWith('`') && p.endsWith('`') && p.length >= 2) {
          const code = document.createElement('code');
          code.textContent = p.slice(1, -1);
          parent.appendChild(code);
        } else if (p.startsWith('**') && p.endsWith('**') && p.length >= 4) {
          const strong = document.createElement('strong');
          strong.textContent = p.slice(2, -2);
          parent.appendChild(strong);
        } else {
          parent.appendChild(document.createTextNode(p));
        }
      });
    }

    blocks.forEach((block) => {
      if (!block) return;
      if (block.startsWith('```') && block.endsWith('```')) {
        const inner = block.slice(3, -3).replace(/^[a-zA-Z0-9_-]*\n/, '');
        const pre = document.createElement('pre');
        const code = document.createElement('code');
        code.textContent = inner.trim();
        pre.appendChild(code);
        container.appendChild(pre);
        return;
      }
      let ul = null;
      block.split('\n').forEach((rawLine) => {
        const line = rawLine.trimEnd();
        if (!line.trim()) { ul = null; return; }
        const h = line.match(/^(#{1,3})\s+(.+)$/);
        if (h) {
          ul = null;
          const el = document.createElement(h[1].length <= 2 ? 'h2' : 'h3');
          appendInline(el, h[2]);
          container.appendChild(el);
          return;
        }
        const li = line.match(/^\s*[-*•]\s+(.+)$/);
        if (li) {
          if (!ul) { ul = document.createElement('ul'); container.appendChild(ul); }
          const item = document.createElement('li');
          appendInline(item, li[1]);
          ul.appendChild(item);
          return;
        }
        ul = null;
        const p = document.createElement('p');
        appendInline(p, line);
        container.appendChild(p);
      });
    });
  }

  function renderRunners() {
    const list = $('runner-list');
    const items = state.runners.length ? state.runners : [{ id: 'local', label: '内置' }];
    const shortNames = { dsh: 'DeepSeek DSH', claude: 'Claude Code', codex: 'Codex', local: '内置' };
    list.innerHTML = '';
    items.forEach((r) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = `engine-pill ${r.id === state.activeRunner ? 'active' : ''}`;
      btn.textContent = shortNames[r.id] || r.label;
      btn.title = r.path || r.label;
      btn.addEventListener('click', async () => {
        if (r.id === state.activeRunner) return;
        try {
          const res = await api('/api/runners', { method: 'POST', body: { runner: r.id } });
          state.activeRunner = res.active;
          renderRunners();
          toast(`已切换引擎：${shortNames[r.id] || r.id}`);
        } catch (err) { toast(err.message); }
      });
      list.appendChild(btn);
    });
  }

  async function loadHealthAndRunners() {
    try {
      const [h, rn] = await Promise.all([api('/api/health'), api('/api/runners')]);
      $('host-label').textContent = '在线';
      $('host-chip').title = `${h.host || '本机'} · 引擎 ${rn.active || h.coding_runner}`;
      state.runners = rn.available || [];
      state.activeRunner = rn.active || (state.runners[0]?.id || 'local');
      renderRunners();
    } catch {
      $('host-label').textContent = '离线';
    }
  }

  async function loadTasks() {
    try {
      const data = await api('/api/state');
      state.tasks = data.tasks || [];
      $('global-error').hidden = true;
      const activeCount = state.tasks.filter((t) => !t.archived).length;
      const archivedCount = state.tasks.length - activeCount;
      $('nav-task-count').textContent = String(activeCount);
      $('btn-toggle-archived').textContent = archivedCount > 0 ? `已归档 ${archivedCount}` : '已归档';
      renderTaskList();
      if (state.selectedId && state.tasks.some((t) => t.id === state.selectedId)) {
        await loadDetail(state.selectedId, true);
      } else if (!state.selectedId) {
        const first = visibleTasks()[0];
        if (first) await selectTask(first.id);
      }
    } catch (e) {
      $('global-error').textContent = e.message;
      $('global-error').hidden = false;
    }
  }

  function visibleTasks() {
    const q = state.search.trim().toLowerCase();
    const ongoingStatuses = new Set(['running', 'queued', 'cancelling']);
    const list = state.tasks.filter((t) => {
      const arch = Boolean(t.archived);
      if (state.showArchived ? !arch : arch) return false;
      if (state.onlyOngoing && !ongoingStatuses.has(t.status)) return false;
      if (q && !cleanTitle(t).toLowerCase().includes(q) && !(t.id || '').toLowerCase().includes(q)) return false;
      return true;
    });
    return list.sort((a, b) => {
      const ao = ongoingStatuses.has(a.status) ? 0 : 1;
      const bo = ongoingStatuses.has(b.status) ? 0 : 1;
      return ao - bo;
    });
  }

  function renderTaskList() {
    const rows = visibleTasks();
    const el = $('task-list');
    el.innerHTML = '';
    if (!rows.length) {
      const empty = document.createElement('div');
      empty.className = 'empty-inline';
      empty.textContent = state.showArchived ? '暂无已归档任务' : '暂无任务';
      el.appendChild(empty);
      return;
    }
    rows.forEach((t) => {
      const row = document.createElement('div');
      row.className = `task-row ${t.id === state.selectedId ? 'active' : ''}`;
      row.innerHTML = `<span class="task-dot ${t.status}"></span><div class="task-row-body"><div class="task-row-title"></div><div class="task-row-meta"></div></div>`;
      row.querySelector('.task-row-title').textContent = cleanTitle(t);
      row.querySelector('.task-row-meta').textContent = `${shortTime(t.updated_at || t.created_at)} · ${statusMap[t.status] || t.status}`;
      row.addEventListener('click', () => selectTask(t.id));
      el.appendChild(row);
    });
  }

  async function selectTask(id) {
    state.selectedId = id;
    state.selectedFile = null;
    renderTaskList();
    await loadDetail(id, false);
  }

  async function loadDetail(id, silent) {
    try {
      const d = await api(`/api/tasks/${encodeURIComponent(id)}`);
      state.detail = d;
      renderDetail(d);
    } catch (e) {
      if (!silent) toast(e.message);
    }
  }

  function renderDetail(d) {
    const t = d.task;
    $('detail-empty').hidden = true;
    $('detail-body').hidden = false;
    $('detail-title').textContent = cleanTitle(t);

    const st = $('detail-status');
    st.textContent = statusMap[t.status] || t.status;
    st.className = `status-pill ${t.status}`;

    const rolePill = $('detail-role-badge');
    const rText = t.pipeline ? '三阶段流水线' : (roleLabels[t.role] || t.role || '');
    if (t.kind === 'coding' && rText) {
      rolePill.hidden = false;
      rolePill.textContent = rText;
    } else {
      rolePill.hidden = true;
    }

    let scopesDesc = '';
    try {
      const sc = JSON.parse(t.scope_paths || '[]');
      if (Array.isArray(sc) && sc.length) scopesDesc = ` · 范围: ${sc.join(', ')}`;
    } catch {}
    $('detail-meta').textContent = `${shortTime(t.updated_at || t.created_at)} · ${t.kind === 'coding' ? '电脑任务' : '云端任务'}${scopesDesc}`;
    $('detail-meta').title = t.id;

    const active = ['running', 'queued', 'cancelling'].includes(t.status);
    $('btn-run').hidden = active || t.status === 'completed';
    $('btn-cancel').hidden = !active;
    $('btn-archive').hidden = active;
    $('btn-archive').textContent = t.archived ? '取消归档' : '归档';

    // Steer bar toggle during running/queued
    const canSteer = t.status === 'running' || t.status === 'queued';
    $('continue-input').placeholder = canSteer
      ? '输入实时纠偏指令（Steer）：支持排队或立即打断续跑…'
      : '补充要求，交由当前引擎继续执行…';
    $('btn-steer-queue').hidden = !canSteer;
    $('btn-steer-interrupt').hidden = !canSteer;
    $('btn-continue').hidden = canSteer;

    const events = d.events || [];
    const ob = $('ongoing-banner');
    if (active) {
      const lastEv = events.filter((e) => e.content).slice(-1)[0];
      ob.hidden = false;
      ob.textContent = `⏳ 正在执行${lastEv ? ` · ${lastEv.content}` : '…'}`;
    } else {
      ob.hidden = true;
    }

    // Pending approvals
    const pendingApprovals = (d.pending_approvals || []).filter((a) => a.status === 'pending');
    const apWrap = $('approvals-wrap');
    apWrap.innerHTML = '';
    apWrap.hidden = !pendingApprovals.length;
    pendingApprovals.forEach((ap) => {
      const card = document.createElement('div');
      card.className = 'approval-card';
      const title = document.createElement('div');
      title.className = 'approval-title';
      title.textContent = `需要一次性确认：${ap.tool}（${ap.reason || '高风险操作'}）`;
      const argsEl = document.createElement('div');
      argsEl.className = 'approval-args';
      argsEl.textContent = ap.args_summary || '{}';
      const ops = document.createElement('div');
      ops.className = 'approval-actions';
      const approveBtn = document.createElement('button');
      approveBtn.type = 'button';
      approveBtn.className = 'btn primary sm';
      approveBtn.textContent = '仅批准这一次';
      approveBtn.addEventListener('click', () => resolveTaskApproval(t.id, ap.token_id, 'approve'));
      const denyBtn = document.createElement('button');
      denyBtn.type = 'button';
      denyBtn.className = 'btn danger sm';
      denyBtn.textContent = '拒绝';
      denyBtn.addEventListener('click', () => resolveTaskApproval(t.id, ap.token_id, 'deny'));
      ops.append(approveBtn, denyBtn);
      card.append(title, argsEl, ops);
      apWrap.appendChild(card);
    });

    $('detail-error').hidden = !t.error;
    $('detail-error').textContent = t.error || '';

    const hasPrompt = Boolean((t.prompt || '').trim());
    $('prompt-fold').hidden = !hasPrompt;
    $('detail-prompt').textContent = t.prompt || '';

    renderMarkdownInto($('detail-final'), t.final || (active ? '正在由本机引擎执行中…' : '尚无执行结果。'));
    renderTaskInlineCards(t);

    $('events-wrap').hidden = !events.length;
    $('events-count').textContent = String(events.length);
    const evList = $('event-list');
    evList.innerHTML = '';
    events.slice(-40).forEach((e) => {
      const div = document.createElement('div');
      div.className = 'event-row';
      div.textContent = `[${e.type}] ${e.content || ''}`;
      evList.appendChild(div);
    });

    // Render Debug & Process panel
    renderDebugPanel(d);

    const files = d.files || [];
    $('files-count').textContent = String(files.length);
    const chips = $('file-chips');
    chips.innerHTML = '';
    if (!files.length) {
      $('btn-send-task-file').hidden = true;
      $('file-viewer').innerHTML = '<div class="empty-inline">该任务暂无产出文件</div>';
    } else {
      $('btn-send-task-file').hidden = false;
      files.forEach((f) => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = `file-chip ${f.path === state.selectedFile ? 'active' : ''}`;
        btn.textContent = f.path.replace(/^(workspace|outputs)\//, '');
        btn.title = `${f.path} (${f.size} B)`;
        btn.addEventListener('click', () => openTaskFile(t.id, f.path));
        chips.appendChild(btn);
      });
      if (!state.selectedFile || !files.some((f) => f.path === state.selectedFile)) {
        openTaskFile(t.id, files[0].path);
      }
    }
  }

  async function openTaskFile(taskId, path) {
    state.selectedFile = path;
    $('file-chips').querySelectorAll('.file-chip').forEach((btn) => {
      btn.classList.toggle('active', btn.title.startsWith(path + ' '));
    });
    try {
      const f = await api(`/api/tasks/${encodeURIComponent(taskId)}/file?path=${encodeURIComponent(path)}`);
      const viewer = $('file-viewer');
      viewer.innerHTML = '';
      const pre = document.createElement('pre');
      pre.textContent = f.content || '（空文件）';
      viewer.appendChild(pre);
    } catch (e) {
      $('file-viewer').innerHTML = `<div class="empty-inline">${e.message}</div>`;
    }
  }

  async function loadLibrary() {
    const d = await api('/api/library');
    state.libFiles = d.files || [];
    renderLibraryTree();
  }

  function renderLibraryTree() {
    const q = state.libSearch.trim().toLowerCase();
    const filtered = state.libFiles.filter((f) => !q || f.path.toLowerCase().includes(q));
    const userFiles = filtered.filter((f) => !f.path.startsWith('tasks/'));
    const mirrorFiles = filtered.filter((f) => f.path.startsWith('tasks/'));

    const tree = $('library-tree');
    tree.innerHTML = '';
    if (!filtered.length) {
      const emp = document.createElement('div');
      emp.className = 'empty-inline';
      emp.textContent = '暂无匹配资料';
      tree.appendChild(emp);
      return;
    }

    if (userFiles.length) {
      const lbl = document.createElement('div');
      lbl.className = 'lib-group-label';
      lbl.textContent = '个人资料';
      tree.appendChild(lbl);
      userFiles.forEach((f) => tree.appendChild(makeLibRow(f.path)));
    }
    if (mirrorFiles.length) {
      const det = document.createElement('details');
      det.className = 'lib-mirrors';
      const sum = document.createElement('summary');
      sum.textContent = `任务记录镜像（${mirrorFiles.length}）`;
      det.appendChild(sum);
      mirrorFiles.forEach((f) => det.appendChild(makeLibRow(f.path)));
      tree.appendChild(det);
    }
  }

  function makeLibRow(path) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `file-row ${path === state.libPath ? 'active' : ''}`;
    btn.textContent = path;
    btn.title = path;
    btn.addEventListener('click', () => openLibFile(path));
    return btn;
  }

  async function openLibFile(path) {
    try {
      const f = await api(`/api/library/file?path=${encodeURIComponent(path)}`);
      state.libPath = path;
      state.libRev = f.revision;
      state.libSavedContent = f.content || '';
      $('lib-empty').hidden = true;
      $('lib-body').hidden = false;
      $('lib-cur-path').textContent = path;
      $('lib-textarea').value = state.libSavedContent;
      $('lib-dirty').hidden = true;
      renderLibraryTree();
    } catch (e) { toast(e.message); }
  }

  async function saveLibFile() {
    if (!state.libPath) return;
    try {
      const content = $('lib-textarea').value;
      const res = await api('/api/library/file', {
        method: 'POST',
        body: { path: state.libPath, content, revision: state.libRev },
      });
      state.libRev = res.revision;
      state.libSavedContent = content;
      $('lib-dirty').hidden = true;
      toast('资料已保存');
      await loadLibrary();
    } catch (e) { toast(e.message); }
  }

  function switchView(nextView) {
    state.view = nextView;
    document.querySelectorAll('.mode-btn').forEach((b) => b.classList.toggle('active', b.dataset.view === nextView));
    $('sb-tasks').hidden = nextView !== 'tasks';
    $('sb-library').hidden = nextView !== 'library';
    $('sb-rag').hidden = nextView !== 'rag';
    $('sb-cards').hidden = nextView !== 'cards';
    $('stage-tasks').hidden = nextView !== 'tasks';
    $('stage-library').hidden = nextView !== 'library';
    $('stage-rag').hidden = nextView !== 'rag';
    $('stage-cards').hidden = nextView !== 'cards';
    $('btn-primary-add').title = nextView === 'library' ? '新建资料' : '新建任务';
    if (nextView === 'library') loadLibrary();
    if (nextView === 'rag') loadRagDocs();
    if (nextView === 'cards') loadCards();
  }

  document.querySelectorAll('.mode-btn').forEach((btn) => {
    btn.addEventListener('click', () => switchView(btn.dataset.view));
  });

  $('btn-primary-add').addEventListener('click', () => {
    if (state.view === 'library') $('doc-dialog').showModal();
    else $('task-dialog').showModal();
  });

  function renderDebugPanel(d) {
    if (!d) return;
    const allEvents = d.events || [];
    const filteredEvents = allEvents.filter((ev) => {
      if (state.taskDebugFilter === 'all') return true;
      if (state.taskDebugFilter === 'tool') return ev.type === 'tool_start' || ev.type === 'tool_end' || Boolean(ev.tool);
      if (state.taskDebugFilter === 'approval') return String(ev.type || '').includes('approval') || ['denied', 'blocked'].includes(ev.status);
      return ['steer', 'state', 'error'].includes(ev.type);
    });
    const art = d.artifacts || null;
    $('debug-count').textContent = String(allEvents.length);
    const sumEl = $('debug-summary');
    const lines = [];
    const t = d.task || {};
    lines.push(`任务角色：${t.pipeline ? '三阶段流水线 (explore → implement → verification)' : (roleLabels[t.role] || t.role || 'implement')}`);
    if (art) {
      const testTxt = art.tests_passed === true ? '通过' : (art.tests_passed === false ? '未通过' : '未运行');
      lines.push(`测试结论：${testTxt} · 变更文件：${(art.changed_files || []).length} 个 · 钩子触发：${art.hook_events_count || 0} 次`);
      const cs = art.compaction_stats || {};
      if (cs.tokens_before !== undefined) {
        lines.push(`Trident 压缩：${cs.tokens_before} → ${cs.tokens_after} tokens（Supersede ${cs.superseded_count || 0} / Collapse ${cs.collapsed_count || 0}）`);
      }
    } else {
      lines.push('产物统计：等待任务运行完成后生成。');
    }
    sumEl.innerHTML = '';
    lines.forEach((txt, idx) => {
      const div = document.createElement('div');
      div.textContent = txt;
      if (idx > 0) div.style.marginTop = '2px';
      sumEl.appendChild(div);
    });

    const tl = $('debug-timeline');
    tl.innerHTML = '';
    if (!filteredEvents.length) {
      tl.innerHTML = '<div class="empty-inline">当前筛选条件暂无执行记录</div>';
      return;
    }
    filteredEvents.slice(-60).forEach((ev) => {
      const card = document.createElement('div');
      card.className = 'debug-item';
      const head = document.createElement('div');
      head.className = 'debug-head';
      const left = document.createElement('span');
      left.textContent = ev.tool ? `${ev.type} · ${ev.tool}` : ev.type;
      const right = document.createElement('span');
      right.className = `debug-tag ${ev.status === 'error' || ev.status === 'denied' ? 'err' : (ev.status === 'ok' || ev.status === 'approved' ? 'ok' : '')}`;
      right.textContent = ev.status ? `${ev.status} · ${shortTime(ev.created_at)}` : shortTime(ev.created_at);
      head.append(left, right);
      card.appendChild(head);
      const detailParts = [];
      if (ev.arguments) detailParts.push(`args: ${ev.arguments}`);
      if (ev.content) detailParts.push(ev.content);
      if (detailParts.length) {
        const body = document.createElement('div');
        body.className = 'debug-body';
        body.textContent = detailParts.join('\n').slice(0, 1200);
        card.appendChild(body);
      }
      tl.appendChild(card);
    });
  }

  async function resolveTaskApproval(taskId, tokenId, decision) {
    try {
      await api(`/api/tasks/${encodeURIComponent(taskId)}/approvals/${encodeURIComponent(tokenId)}`, {
        method: 'POST',
        body: { decision },
      });
      toast(decision === 'approve' ? '已批准本次执行' : '已拒绝该操作');
      await loadDetail(taskId, true);
    } catch (e) { toast(e.message); }
  }

  async function sendSteer(mode) {
    const msg = $('continue-input').value.trim();
    if (!msg || !state.selectedId) return;
    try {
      await api(`/api/tasks/${encodeURIComponent(state.selectedId)}/steer`, {
        method: 'POST',
        body: { message: msg, mode },
      });
      $('continue-input').value = '';
      toast(mode === 'interrupt' ? '已发送打断纠偏，正带新指令续跑' : '纠偏指令已排队，将在下一步注入');
      await loadDetail(state.selectedId, true);
    } catch (err) { toast(err.message); }
  }

  $('btn-toggle-ongoing').addEventListener('click', () => {
    state.onlyOngoing = !state.onlyOngoing;
    $('btn-toggle-ongoing').classList.toggle('active', state.onlyOngoing);
    renderTaskList();
  });

  $('btn-toggle-archived').addEventListener('click', () => {
    state.showArchived = !state.showArchived;
    $('btn-toggle-archived').classList.toggle('active', state.showArchived);
    renderTaskList();
  });

  $('task-search').addEventListener('input', (e) => {
    state.search = e.target.value;
    renderTaskList();
  });
  $('lib-search').addEventListener('input', (e) => {
    state.libSearch = e.target.value;
    renderLibraryTree();
  });

  document.querySelectorAll('.sub-tab').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.tab = btn.dataset.tab;
      document.querySelectorAll('.sub-tab').forEach((b) => b.classList.toggle('active', b === btn));
      $('panel-result').hidden = state.tab !== 'result';
      $('panel-files').hidden = state.tab !== 'files';
      $('panel-debug').hidden = state.tab !== 'debug';
    });
  });

  $('btn-run').addEventListener('click', async () => {
    if (!state.selectedId) return;
    try {
      await api(`/api/tasks/${encodeURIComponent(state.selectedId)}/run`, { method: 'POST', body: {} });
      toast('已开始执行');
      await loadTasks();
    } catch (e) { toast(e.message); }
  });

  $('btn-cancel').addEventListener('click', async () => {
    if (!state.selectedId) return;
    try {
      await api(`/api/tasks/${encodeURIComponent(state.selectedId)}/cancel`, { method: 'POST', body: {} });
      toast('已请求停止');
      await loadTasks();
    } catch (e) { toast(e.message); }
  });

  $('btn-archive').addEventListener('click', async () => {
    if (!state.selectedId || !state.detail) return;
    const next = !state.detail.task.archived;
    try {
      await api(`/api/tasks/${encodeURIComponent(state.selectedId)}/archive`, { method: 'POST', body: { archived: next } });
      toast(next ? '已归档' : '已取消归档');
      await loadTasks();
    } catch (e) { toast(e.message); }
  });

  $('btn-open-folder').addEventListener('click', async () => {
    if (!state.selectedId) return;
    try {
      await api(`/api/tasks/${encodeURIComponent(state.selectedId)}/open-folder`, { method: 'POST', body: {} });
    } catch (e) { toast(e.message); }
  });

  $('btn-steer-queue').addEventListener('click', () => sendSteer('queue'));
  $('btn-steer-interrupt').addEventListener('click', () => sendSteer('interrupt'));

  $('continue-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    if (!$('btn-steer-queue').hidden) {
      await sendSteer('queue');
      return;
    }
    const msg = $('continue-input').value.trim();
    if (!msg || !state.selectedId) return;
    try {
      await api(`/api/tasks/${encodeURIComponent(state.selectedId)}/run`, { method: 'POST', body: { message: msg } });
      $('continue-input').value = '';
      toast('已提交继续执行');
      await loadTasks();
    } catch (err) { toast(err.message); }
  });

  $('btn-save-lib').addEventListener('click', saveLibFile);
  $('lib-textarea').addEventListener('input', () => {
    $('lib-dirty').hidden = $('lib-textarea').value === state.libSavedContent;
  });
  $('lib-textarea').addEventListener('keydown', (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 's') {
      e.preventDefault();
      saveLibFile();
    }
  });

  document.querySelectorAll('[data-close]').forEach((b) => {
    b.addEventListener('click', () => $(b.dataset.close).close());
  });

  $('create-task-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    try {
      const selMode = $('new-role-mode').value || 'implement';
      const isPipeline = selMode === 'pipeline';
      const roleVal = isPipeline ? 'implement' : selMode;
      const scopeRaw = $('new-scope-paths').value || '';
      const scopePaths = scopeRaw.split(/[\n,]+/).map((s) => s.trim()).filter(Boolean);
      const created = await api('/api/tasks', {
        method: 'POST',
        body: {
          title: $('new-title').value.trim(),
          prompt: $('new-prompt').value.trim(),
          kind: 'coding',
          domain: $('new-domain').value,
          role: roleVal,
          pipeline: isPipeline,
          scope_paths: scopePaths,
        },
      });
      if ($('new-autorun').value === '1') {
        await api(`/api/tasks/${encodeURIComponent(created.id)}/run`, { method: 'POST', body: {} });
      }
      $('task-dialog').close();
      $('new-title').value = '';
      $('new-prompt').value = '';
      $('new-scope-paths').value = '';
      await loadTasks();
      await selectTask(created.id);
      toast('任务已创建');
    } catch (err) { toast(err.message); }
  });

  const policyLabels = {
    run_command: '命令行测试与脚本 (run_command)',
    write_file: '新建/覆盖文件 (write_file)',
    edit_file: '精确编辑文件 (edit_file)',
    web_search: 'Firecrawl 网页检索 (web_search)',
    web_scrape: 'Firecrawl 网页读取 (web_scrape)',
    network_external: '外部网络命令 (curl/wget/ssh)',
    destructive_git: '高风险 Git 操作 (reset --hard/clean)',
  };

  async function loadToolsPolicies() {
    try {
      const res = await api('/api/tool-permissions');
      const policies = res.policies || {};
      const fc = res.firecrawl || {};
      $('firecrawl-badge').textContent = fc.has_key ? 'Firecrawl 已配' : '待配 Key';
      $('firecrawl-badge').classList.toggle('offline', !fc.has_key);
      $('fc-base-url').value = fc.base_url || 'https://api.firecrawl.dev';
      $('fc-api-key').value = '';
      $('fc-clear-key').checked = false;
      $('fc-key-status').textContent = fc.has_key ? '（已加密保存 Key）' : '（未填 Key，自建无需填）';

      const wrap = $('policy-rows');
      wrap.innerHTML = '';
      Object.entries(policyLabels).forEach(([key, label]) => {
        const row = document.createElement('div');
        row.className = 'policy-row';
        const span = document.createElement('span');
        span.textContent = label;
        const sel = document.createElement('select');
        sel.dataset.policyKey = key;
        [['auto', '自动允许'], ['ask', '每次确认'], ['deny', '禁止']].forEach(([val, txt]) => {
          const opt = document.createElement('option');
          opt.value = val;
          opt.textContent = txt;
          sel.appendChild(opt);
        });
        sel.value = policies[key] || 'auto';
        row.append(span, sel);
        wrap.appendChild(row);
      });
    } catch {}
  }

  $('btn-tools-policy').addEventListener('click', async () => {
    await loadToolsPolicies();
    $('tools-policy-dialog').showModal();
  });

  $('tools-policy-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    const policies = {};
    $('policy-rows').querySelectorAll('select[data-policy-key]').forEach((sel) => {
      policies[sel.dataset.policyKey] = sel.value;
    });
    try {
      await api('/api/tool-permissions', {
        method: 'POST',
        body: {
          policies,
          firecrawl_base_url: $('fc-base-url').value.trim(),
          firecrawl_api_key: $('fc-api-key').value.trim() || null,
          clear_firecrawl_key: $('fc-clear-key').checked,
        },
      });
      $('tools-policy-dialog').close();
      await loadToolsPolicies();
      toast('工具权限与 Firecrawl 配置已保存');
    } catch (err) { toast(err.message); }
  });

  $('create-doc-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    const path = $('new-doc-path').value.trim();
    if (!path.endsWith('.md')) { toast('路径须以 .md 结尾'); return; }
    $('doc-dialog').close();
    $('new-doc-path').value = '';
    state.libPath = path;
    state.libRev = null;
    state.libSavedContent = '';
    $('lib-empty').hidden = true;
    $('lib-body').hidden = false;
    $('lib-cur-path').textContent = path;
    $('lib-textarea').value = `# ${path.replace(/\.md$/, '')}\n\n`;
    $('lib-dirty').hidden = false;
  });

  function fmtSize(bytes) {
    if (!bytes) return '0 B';
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
  }

  async function loadPhoneFiles() {
    try {
      const res = await api('/api/phone-files');
      const files = res.files || [];
      const badge = $('phone-files-count');
      badge.textContent = String(files.length);
      badge.hidden = files.length === 0;
      const list = $('phone-files-list');
      list.innerHTML = '';
      if (!res.connected) {
        list.innerHTML = '<div class="empty-inline">尚未登录云账号，请先完成同账号登录。</div>';
        return;
      }
      if (!files.length) {
        list.innerHTML = '<div class="empty-inline">暂未传送文件到手机</div>';
        return;
      }
      files.forEach((f) => {
        const row = document.createElement('div');
        row.className = 'phone-file-row';
        const info = document.createElement('div');
        info.className = 'phone-file-info';
        const nameEl = document.createElement('div');
        nameEl.className = 'phone-file-name';
        nameEl.textContent = f.name;
        const metaEl = document.createElement('div');
        metaEl.className = 'phone-file-meta';
        metaEl.textContent = `${fmtSize(f.size)} · ${shortTime(f.createdAt)}`;
        info.append(nameEl, metaEl);
        const wxBtn = document.createElement('button');
        wxBtn.type = 'button';
        wxBtn.className = 'btn ghost sm';
        wxBtn.textContent = '发微信';
        wxBtn.title = '直接作为微信文件发给 ClawBot';
        wxBtn.addEventListener('click', async () => {
          wxBtn.disabled = true;
          try {
            await api('/api/weixin/send-file', { method: 'POST', body: { file_id: f.id } });
            toast(`已发送到微信：${f.name}`);
          } catch (e) { toast(e.message || '发送微信失败'); }
          finally { wxBtn.disabled = false; }
        });
        const del = document.createElement('button');
        del.type = 'button';
        del.className = 'btn ghost sm';
        del.textContent = '移除';
        del.addEventListener('click', async () => {
          try {
            const r = await fetch(`/api/phone-files/${encodeURIComponent(f.id)}`, { method: 'DELETE' });
            if (!r.ok) throw new Error('移除失败');
            toast('已从云端传送队列移除');
            await loadPhoneFiles();
          } catch (e) { toast(e.message); }
        });
        row.append(info, wxBtn, del);
        list.appendChild(row);
      });
    } catch {}
  }

  $('btn-send-phone').addEventListener('click', async () => {
    $('phone-files-dialog').showModal();
    await loadPhoneFiles();
  });

  $('btn-do-upload-phone').addEventListener('click', async () => {
    const input = $('phone-file-input');
    const file = input.files && input.files[0];
    if (!file) { toast('请先选择要传送的文件'); return; }
    if (file.size > 15 * 1024 * 1024) { toast('单文件不能超过 15 MB'); return; }
    const btn = $('btn-do-upload-phone');
    btn.disabled = true;
    btn.textContent = '发送中…';
    try {
      const url = `/api/phone-files/upload?name=${encodeURIComponent(file.name)}&mime=${encodeURIComponent(file.type || 'application/octet-stream')}`;
      const r = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: file });
      const data = await r.json().catch(() => ({}));
      if (!r.ok) throw new Error(data.error || data.message || `HTTP ${r.status}`);
      input.value = '';
      toast(`已发送到手机：${file.name}`);
      await loadPhoneFiles();
    } catch (e) {
      toast(e.message || '发送失败');
    } finally {
      btn.disabled = false;
      btn.textContent = '发送';
    }
  });

  $('btn-send-task-file').addEventListener('click', async () => {
    if (!state.selectedId || !state.selectedFile) return;
    try {
      await api('/api/phone-files/send-task-file', {
        method: 'POST',
        body: { task_id: state.selectedId, path: state.selectedFile },
      });
      toast(`已发送到手机「助理文件夹」：${state.selectedFile.split('/').pop()}`);
      await loadPhoneFiles();
    } catch (e) { toast(e.message); }
  });

  // --- Official WeChat iLink (OpenClaw ClawBot) ---
  let wxSessionId = '';
  let wxPollTimer = null;

  function stopWeixinPoll() {
    if (wxPollTimer) {
      clearTimeout(wxPollTimer);
      wxPollTimer = null;
    }
  }

  function drawQrMatrix(canvas, matrix) {
    if (!canvas || !Array.isArray(matrix) || !matrix.length) return;
    const count = matrix.length;
    const quiet = 4;
    const total = count + quiet * 2;
    const scale = Math.max(4, Math.floor(220 / total));
    const size = total * scale;
    canvas.width = size;
    canvas.height = size;
    const ctx = canvas.getContext('2d');
    ctx.fillStyle = '#ffffff';
    ctx.fillRect(0, 0, size, size);
    ctx.fillStyle = '#111827';
    for (let r = 0; r < count; r++) {
      const row = matrix[r] || '';
      for (let c = 0; c < row.length; c++) {
        if (row[c] === '1') {
          ctx.fillRect((c + quiet) * scale, (r + quiet) * scale, scale, scale);
        }
      }
    }
  }

  async function loadWeixinStatus() {
    try {
      const st = await api('/api/weixin/status');
      const badge = $('weixin-badge');
      const box = $('weixin-status-box');
      const btnStart = $('btn-weixin-start');
      const btnDisc = $('btn-weixin-disconnect');
      const msgsWrap = $('weixin-msgs-wrap');
      const msgsList = $('weixin-msgs-list');
      if (!st.cloud_connected) {
        badge.textContent = '未登录';
        badge.classList.add('offline');
        box.className = 'weixin-status-box';
        box.textContent = '桌面端尚未登录云账号，请先完成同账号登录后再绑定微信。';
        btnStart.disabled = true;
        btnDisc.hidden = true;
        msgsWrap.hidden = true;
        return st;
      }
      btnStart.disabled = false;
      if (st.connected) {
        badge.textContent = st.online ? '在线' : '已绑定';
        badge.classList.remove('offline');
        box.className = 'weixin-status-box ok';
        const llmDesc = st.llmConfigured ? `24×7 AI 对话已就绪（${st.llmModel}）` : '尚未同步 AI 模型（可在手机端连接页一键同步）';
        box.textContent = `已绑定微信 ClawBot（${st.botId || '已连接'}）· ${st.online ? '云端长轮询在线' : '待激活'} · ${llmDesc}`;
        btnStart.textContent = '重新扫码绑定';
        btnDisc.hidden = false;
      } else {
        badge.textContent = '未绑定';
        badge.classList.add('offline');
        box.className = 'weixin-status-box';
        box.textContent = '尚未绑定微信 ClawBot。点击下方「生成绑定二维码」，用手机微信扫一扫即可完成绑定。';
        btnStart.textContent = '生成绑定二维码';
        btnDisc.hidden = true;
      }
      const msgs = Array.isArray(st.recentMessages) ? st.recentMessages : [];
      msgsList.innerHTML = '';
      if (msgs.length) {
        msgsWrap.hidden = false;
        msgs.slice(-8).reverse().forEach((m) => {
          const row = document.createElement('div');
          row.className = 'phone-file-row';
          const info = document.createElement('div');
          info.className = 'phone-file-info';
          const title = document.createElement('div');
          title.className = 'phone-file-name';
          title.textContent = `${m.direction === 'in' ? '微信来信' : '助理回复'} · ${shortTime(m.createdAt)}`;
          const meta = document.createElement('div');
          meta.className = 'phone-file-meta';
          meta.textContent = String(m.text || '').slice(0, 120);
          info.append(title, meta);
          row.append(info);
          msgsList.appendChild(row);
        });
      } else {
        msgsWrap.hidden = true;
      }
      return st;
    } catch {
      return null;
    }
  }

  async function pollWeixinOnce(verifyCode = '') {
    if (!wxSessionId) return;
    try {
      const res = await api('/api/weixin/login/poll', {
        method: 'POST',
        body: { sessionId: wxSessionId, verifyCode },
      });
      $('weixin-qr-hint').textContent = res.message || '等待微信扫码…';
      if (res.status === 'need_verifycode') {
        $('weixin-verify-row').hidden = false;
        stopWeixinPoll();
        return;
      }
      if (res.status === 'confirmed') {
        wxSessionId = '';
        stopWeixinPoll();
        $('weixin-qr-wrap').hidden = true;
        $('weixin-verify-row').hidden = true;
        toast('微信 ClawBot 绑定成功');
        await loadWeixinStatus();
        return;
      }
      if (res.status === 'expired' || res.status === 'verify_code_blocked') {
        wxSessionId = '';
        stopWeixinPoll();
        $('weixin-verify-row').hidden = true;
        return;
      }
      if ($('weixin-dialog').open) {
        wxPollTimer = setTimeout(() => pollWeixinOnce(), 2000);
      }
    } catch (e) {
      $('weixin-qr-hint').textContent = e.message || '轮询失败，请重试';
      stopWeixinPoll();
    }
  }

  $('btn-weixin').addEventListener('click', async () => {
    $('weixin-dialog').showModal();
    await loadWeixinStatus();
  });

  $('weixin-dialog').addEventListener('close', () => {
    stopWeixinPoll();
  });

  $('btn-weixin-start').addEventListener('click', async () => {
    stopWeixinPoll();
    const btn = $('btn-weixin-start');
    btn.disabled = true;
    btn.textContent = '生成中…';
    try {
      const res = await api('/api/weixin/login/start', { method: 'POST', body: {} });
      wxSessionId = res.sessionId || '';
      drawQrMatrix($('weixin-qr-canvas'), res.qrMatrix);
      $('weixin-qr-wrap').hidden = false;
      $('weixin-verify-row').hidden = true;
      $('weixin-verify-input').value = '';
      $('weixin-qr-hint').textContent = res.message || '请用手机微信扫描二维码并确认';
      wxPollTimer = setTimeout(() => pollWeixinOnce(), 2000);
    } catch (e) {
      toast(e.message || '获取二维码失败');
    } finally {
      btn.disabled = false;
      btn.textContent = '刷新二维码';
    }
  });

  $('btn-weixin-verify').addEventListener('click', async () => {
    const code = $('weixin-verify-input').value.trim();
    if (!code) { toast('请输入微信显示的验证码'); return; }
    $('weixin-verify-row').hidden = true;
    await pollWeixinOnce(code);
  });

  $('btn-weixin-disconnect').addEventListener('click', async () => {
    try {
      await api('/api/weixin/disconnect', { method: 'POST', body: {} });
      wxSessionId = '';
      stopWeixinPoll();
      $('weixin-qr-wrap').hidden = true;
      toast('已解绑微信 ClawBot');
      await loadWeixinStatus();
    } catch (e) { toast(e.message || '解绑失败'); }
  });

  // --- Unified 5G Cloud Relay & LAN 9901 Connectivity ---
  const relayStatusMeta = {
    online: { text: '5G 在线', cls: 'weixin-badge', desc: '5G 云中继已上线' },
    connecting: { text: '连接中', cls: 'weixin-badge warn', desc: '正在连接 5G 云中继…' },
    paused: { text: '已暂停', cls: 'weixin-badge warn', desc: '5G 云中继已手动暂停' },
    unauthenticated: { text: '未登录', cls: 'weixin-badge offline', desc: '尚未登录云账号' },
    error: { text: '异常', cls: 'weixin-badge offline', desc: '5G 云中继连接异常' },
    stopped: { text: '未启用', cls: 'weixin-badge offline', desc: '5G 中继未运行' },
  };

  function renderConnectivity(data) {
    if (!data) return;
    const relay = data.relay || {};
    const lan = data.lan || {};
    const meta = relayStatusMeta[relay.status] || relayStatusMeta.stopped;
    const badge = $('relay-badge');
    if (badge) {
      badge.textContent = meta.text;
      badge.className = meta.cls;
    }
    const rPill = $('conn-relay-pill');
    if (rPill) {
      rPill.textContent = meta.text;
      rPill.className = meta.cls;
    }
    const rDetail = $('conn-relay-detail');
    if (rDetail) {
      const acct = relay.logged_in ? `账号：${relay.username}` : '未登录云账号';
      const hb = relay.last_heartbeat_at ? ` · 最近心跳：${shortTime(relay.last_heartbeat_at)}` : '';
      const active = relay.active_tasks ? ` · 运行中任务：${relay.active_tasks}` : '';
      rDetail.textContent = `${meta.desc} · ${acct}${hb}${active}`;
    }
    const rErr = $('conn-relay-error');
    if (rErr) {
      if (relay.last_error) {
        rErr.textContent = relay.last_error;
        rErr.hidden = false;
      } else {
        rErr.hidden = true;
      }
    }
    const btnToggle = $('btn-relay-toggle');
    if (btnToggle) {
      btnToggle.textContent = relay.enabled ? '暂停 5G' : '开启 5G';
      btnToggle.dataset.enabled = relay.enabled ? '1' : '0';
    }
    const btnLogout = $('btn-relay-logout');
    if (btnLogout) btnLogout.hidden = !relay.logged_in;
    const epInput = $('relay-endpoint');
    if (epInput && relay.endpoint && document.activeElement !== epInput && !epInput.dataset.dirty) {
      epInput.value = relay.endpoint;
    }

    const lPill = $('conn-lan-pill');
    if (lPill) {
      if (lan.running) {
        lPill.textContent = '运行中';
        lPill.className = 'weixin-badge';
      } else if (!lan.enabled) {
        lPill.textContent = '已关闭';
        lPill.className = 'weixin-badge offline';
      } else {
        lPill.textContent = '未启动';
        lPill.className = 'weixin-badge warn';
      }
    }
    const lDetail = $('conn-lan-detail');
    if (lDetail) {
      const addrs = Array.isArray(lan.addresses) && lan.addresses.length ? lan.addresses.join(' / ') : '未检测到局域网 IP';
      const errNote = lan.last_error ? `（${lan.last_error}）` : '';
      lDetail.textContent = `监听端口 ${lan.port || 9901} · 局域网地址：${addrs}${errNote}`;
    }
    const btnLan = $('btn-lan-toggle');
    if (btnLan) {
      btnLan.textContent = lan.enabled ? '关闭局域网' : '开启局域网';
      btnLan.dataset.enabled = lan.enabled ? '1' : '0';
    }
  }

  async function loadConnectivity() {
    try {
      const data = await api('/api/connectivity');
      renderConnectivity(data);
      return data;
    } catch {
      return null;
    }
  }

  $('btn-connectivity').addEventListener('click', async () => {
    $('connectivity-dialog').showModal();
    await loadConnectivity();
  });

  $('relay-endpoint').addEventListener('input', () => {
    $('relay-endpoint').dataset.dirty = '1';
  });

  $('relay-login-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    const username = $('relay-username').value.trim();
    const password = $('relay-password').value;
    const endpoint = $('relay-endpoint').value.trim();
    if (!username || !password) { toast('请填写云账号用户名和密码'); return; }
    const btn = $('btn-relay-login');
    btn.disabled = true;
    btn.textContent = '登录中…';
    try {
      const data = await api('/api/relay/login', {
        method: 'POST',
        body: { username, password, endpoint },
      });
      $('relay-password').value = '';
      renderConnectivity(data);
      await loadWeixinStatus();
      toast('5G 云中继登录成功');
    } catch (e) {
      toast(e.message || '登录失败');
    } finally {
      btn.disabled = false;
      btn.textContent = '登录并上线 5G';
    }
  });

  $('btn-relay-toggle').addEventListener('click', async () => {
    const nextEnabled = $('btn-relay-toggle').dataset.enabled !== '1';
    try {
      const data = await api('/api/relay/toggle', { method: 'POST', body: { enabled: nextEnabled } });
      renderConnectivity(data);
      toast(nextEnabled ? '已开启 5G 云中继' : '已暂停 5G 云中继');
    } catch (e) { toast(e.message || '切换失败'); }
  });

  $('btn-relay-logout').addEventListener('click', async () => {
    try {
      const data = await api('/api/relay/logout', { method: 'POST', body: {} });
      renderConnectivity(data);
      await loadWeixinStatus();
      toast('已退出云账号');
    } catch (e) { toast(e.message || '退出失败'); }
  });

  $('btn-lan-toggle').addEventListener('click', async () => {
    const nextEnabled = $('btn-lan-toggle').dataset.enabled !== '1';
    try {
      const data = await api('/api/lan/toggle', { method: 'POST', body: { enabled: nextEnabled } });
      renderConnectivity(data);
      toast(nextEnabled ? '已开启局域网 9901 网关' : '已关闭局域网 9901 网关');
    } catch (e) { toast(e.message || '切换失败'); }
  });

  $('btn-lan-pair').addEventListener('click', async () => {
    try {
      const res = await api('/api/pair/start', { method: 'POST', body: {} });
      const box = $('conn-pair-box');
      const addrs = Array.isArray(res.addresses) && res.addresses.length ? res.addresses.join(' / ') : '当前无局域网地址';
      box.innerHTML = '';
      const codeEl = document.createElement('span');
      codeEl.className = 'pair-code';
      codeEl.textContent = res.code || '';
      const txt = document.createElement('span');
      txt.textContent = `5 分钟内一次有效 · 手机电脑地址：${addrs}`;
      box.append(codeEl, txt);
      box.hidden = false;
    } catch (e) { toast(e.message || '生成配对码失败'); }
  });

  // --- Controlled Desktop Personal Connectors ---
  const connectorLabels = {
    files: '白名单目录检索与读取 (files.*)',
    clipboard_read: '读取电脑剪贴板 (clipboard.read)',
    clipboard_write: '写入电脑剪贴板 (clipboard.write)',
    screen: '活动窗口与截屏 (screen.*)',
    system: '电量、内存与磁盘状态 (system.info)',
  };
  let connectorDraftRoots = [];

  function renderConnectorsModal(cfg) {
    if (!cfg) return;
    const pol = cfg.policies || {};
    const enabledCount = Object.values(pol).filter((v) => v !== 'off').length;
    const badge = $('connectors-badge');
    if (badge) {
      const pendingCnt = Array.isArray(cfg.pending_approvals) ? cfg.pending_approvals.length : 0;
      badge.textContent = pendingCnt > 0 ? `待审批 ${pendingCnt}` : `${enabledCount}/5 已开`;
      badge.className = pendingCnt > 0 ? 'weixin-badge warn' : (enabledCount > 0 ? 'weixin-badge' : 'weixin-badge offline');
    }

    const pWrap = $('connectors-pending-wrap');
    const pending = Array.isArray(cfg.pending_approvals) ? cfg.pending_approvals : [];
    if (pWrap) {
      pWrap.innerHTML = '';
      pWrap.hidden = !pending.length;
      pending.forEach((ap) => {
        const card = document.createElement('div');
        card.className = 'approval-card';
        const title = document.createElement('div');
        title.className = 'approval-title';
        title.textContent = `连接器待审批：${ap.tool}（${ap.reason || ''}）`;
        const ops = document.createElement('div');
        ops.className = 'approval-actions';
        const okBtn = document.createElement('button');
        okBtn.type = 'button';
        okBtn.className = 'btn primary sm';
        okBtn.textContent = '✓ 允许这一次';
        okBtn.addEventListener('click', async () => {
          try {
            await api(`/api/connectors/approvals/${encodeURIComponent(ap.token_id)}`, { method: 'POST', body: { decision: 'approve' } });
            toast('已批准连接器调用');
            await loadConnectors();
          } catch (e) { toast(e.message || '审批失败'); }
        });
        const noBtn = document.createElement('button');
        noBtn.type = 'button';
        noBtn.className = 'btn danger sm';
        noBtn.textContent = '✕ 拒绝';
        noBtn.addEventListener('click', async () => {
          try {
            await api(`/api/connectors/approvals/${encodeURIComponent(ap.token_id)}`, { method: 'POST', body: { decision: 'deny' } });
            toast('已拒绝连接器调用');
            await loadConnectors();
          } catch (e) { toast(e.message || '操作失败'); }
        });
        ops.append(okBtn, noBtn);
        card.append(title, ops);
        pWrap.appendChild(card);
      });
    }

    const pRows = $('connectors-policy-rows');
    if (pRows) {
      pRows.innerHTML = '';
      Object.entries(connectorLabels).forEach(([key, label]) => {
        const row = document.createElement('div');
        row.className = 'policy-row';
        const span = document.createElement('span');
        span.textContent = label;
        const sel = document.createElement('select');
        sel.dataset.connPolicyKey = key;
        [['allow', '允许'], ['approve', '每次确认'], ['off', '关闭']].forEach(([val, txt]) => {
          const opt = document.createElement('option');
          opt.value = val;
          opt.textContent = txt;
          sel.appendChild(opt);
        });
        sel.value = pol[key] || 'approve';
        row.append(span, sel);
        pRows.appendChild(row);
      });
    }

    connectorDraftRoots = Array.isArray(cfg.allowed_roots) ? [...cfg.allowed_roots] : [];
    const presets = Array.isArray(cfg.presets) ? cfg.presets : [];
    const presetMap = new Map(presets.map((p) => [p.path.toLowerCase(), p]));

    const renderRoots = () => {
      const pBox = $('connectors-presets');
      const cBox = $('connectors-custom-roots');
      const activeLower = new Set(connectorDraftRoots.map((r) => r.toLowerCase()));
      if (pBox) {
        pBox.innerHTML = '';
        presets.forEach((p) => {
          const chip = document.createElement('button');
          chip.type = 'button';
          const isOn = activeLower.has(p.path.toLowerCase());
          chip.className = `conn-preset-chip ${isOn ? 'active' : ''}`;
          chip.disabled = !p.exists;
          chip.title = p.path;
          chip.textContent = `${isOn ? '✓ ' : '+ '}${p.label}`;
          chip.addEventListener('click', () => {
            const lower = p.path.toLowerCase();
            if (activeLower.has(lower)) {
              connectorDraftRoots = connectorDraftRoots.filter((r) => r.toLowerCase() !== lower);
            } else {
              connectorDraftRoots.push(p.path);
            }
            renderRoots();
          });
          pBox.appendChild(chip);
        });
      }
      if (cBox) {
        cBox.innerHTML = '';
        connectorDraftRoots.forEach((rootPath) => {
          if (presetMap.has(rootPath.toLowerCase())) return;
          const tag = document.createElement('span');
          tag.className = 'conn-root-tag';
          const txt = document.createElement('span');
          txt.textContent = rootPath;
          const rm = document.createElement('button');
          rm.type = 'button';
          rm.textContent = '×';
          rm.title = '移除目录';
          rm.addEventListener('click', () => {
            connectorDraftRoots = connectorDraftRoots.filter((r) => r !== rootPath);
            renderRoots();
          });
          tag.append(txt, rm);
          cBox.appendChild(tag);
        });
      }
    };
    renderRoots();

    const aList = $('connectors-audit-list');
    if (aList) {
      aList.innerHTML = '';
      const audits = Array.isArray(cfg.audit) ? cfg.audit : [];
      if (!audits.length) {
        aList.innerHTML = '<div class="empty-inline">暂无调用审计记录</div>';
      } else {
        audits.slice(0, 20).forEach((entry) => {
          const row = document.createElement('div');
          row.className = 'phone-file-row';
          const info = document.createElement('div');
          info.className = 'phone-file-info';
          const t = document.createElement('div');
          t.className = 'phone-file-name';
          t.textContent = `[${entry.status || ''}] ${entry.action || ''} (${entry.source || ''}) · ${shortTime(entry.at)}`;
          const m = document.createElement('div');
          m.className = 'phone-file-meta';
          m.textContent = entry.summary || '';
          info.append(t, m);
          row.appendChild(info);
          aList.appendChild(row);
        });
      }
    }
  }

  async function loadConnectors() {
    try {
      const cfg = await api('/api/connectors');
      renderConnectorsModal(cfg);
      return cfg;
    } catch {
      return null;
    }
  }

  $('btn-connectors').addEventListener('click', async () => {
    $('connectors-test-out').hidden = true;
    $('connectors-dialog').showModal();
    await loadConnectors();
  });

  $('btn-add-connector-root').addEventListener('click', async () => {
    const val = $('connector-custom-root').value.trim();
    if (!val) return;
    const nextRoots = [...connectorDraftRoots, val];
    try {
      const cfg = await api('/api/connectors/config', { method: 'POST', body: { allowed_roots: nextRoots } });
      $('connector-custom-root').value = '';
      renderConnectorsModal(cfg);
      toast('已添加白名单目录');
    } catch (e) { toast(e.message || '添加目录失败'); }
  });

  $('btn-save-connectors').addEventListener('click', async () => {
    const policies = {};
    $('connectors-policy-rows').querySelectorAll('select[data-conn-policy-key]').forEach((sel) => {
      policies[sel.dataset.connPolicyKey] = sel.value;
    });
    try {
      const cfg = await api('/api/connectors/config', {
        method: 'POST',
        body: { policies, allowed_roots: connectorDraftRoots },
      });
      renderConnectorsModal(cfg);
      toast('个人连接器权限与目录已保存');
      $('connectors-dialog').close();
    } catch (e) { toast(e.message || '保存失败'); }
  });

  document.querySelectorAll('.conn-test-btn').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const act = btn.dataset.action;
      const outEl = $('connectors-test-out');
      outEl.hidden = false;
      outEl.textContent = `正在执行 ${act}…`;
      try {
        const res = await api('/api/connectors/invoke', {
          method: 'POST',
          body: { action: act, args: {}, source: 'desktop_self_test' },
        });
        outEl.textContent = JSON.stringify(res, null, 2);
        await loadConnectors();
      } catch (e) {
        outEl.textContent = String(e.message || e);
      }
    });
  });

  $('btn-clear-connector-audit').addEventListener('click', async () => {
    try {
      const r = await fetch('/api/connectors/audit', { method: 'DELETE' });
      if (!r.ok) throw new Error('清空失败');
      await loadConnectors();
      toast('已清空连接器审计日志');
    } catch (e) { toast(e.message || '清空失败'); }
  });

  window.__paSelectTask = (taskId) => {
    if (!taskId) return;
    switchView('tasks');
    selectTask(taskId);
  };

  // --- Per-task debug filter ---
  $('task-debug-filters').querySelectorAll('button[data-tdbg]').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.taskDebugFilter = btn.dataset.tdbg || 'all';
      $('task-debug-filters').querySelectorAll('button[data-tdbg]').forEach((b) => b.classList.toggle('active', b === btn));
      if (state.detail) renderDebugPanel(state.detail);
    });
  });

  // --- Hybrid Semantic RAG Workspace ---
  const ragSourceLabels = { whitelist: '白名单目录', library: '个人资料', task: '任务历史' };

  function renderRagStatus(st) {
    if (!st) return;
    $('nav-rag-count').textContent = String(st.doc_count || 0);
    const bs = st.by_source || {};
    const modeLabel = st.embed_mode === 'dense+hybrid' ? 'Dense + 本地混合向量' : '离线 FTS5 + 双语语义向量';
    const timeLabel = st.last_indexed_at ? ` · 最近索引 ${shortTime(st.last_indexed_at)}` : '';
    const idxTag = st.indexing ? '（正在后台索引…）' : '';
    $('rag-status-meta').textContent = `${st.doc_count || 0} 篇文档 / ${st.chunk_count || 0} 个切片（白名单 ${bs.whitelist || 0} · 资料 ${bs.library || 0} · 任务 ${bs.task || 0}）· ${modeLabel}${timeLabel}${idxTag}`;
  }

  function renderRagDocList() {
    const q = state.ragDocFilter.trim().toLowerCase();
    const list = $('rag-doc-list');
    list.innerHTML = '';
    const rows = (state.ragDocs || []).filter((d) => !q || String(d.title || '').toLowerCase().includes(q) || String(d.source_path || '').toLowerCase().includes(q));
    if (!rows.length) {
      list.innerHTML = '<div class="empty-inline">暂无已索引文档</div>';
      return;
    }
    rows.slice(0, 120).forEach((d) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'file-row';
      btn.textContent = `[${ragSourceLabels[d.source_type] || d.source_type}] ${d.title}`;
      btn.title = `${d.source_path} (${d.chunk_count} 切片)`;
      btn.addEventListener('click', () => previewRagItem(d));
      list.appendChild(btn);
    });
  }

  async function loadRagDocs() {
    try {
      const res = await api('/api/rag/docs');
      state.ragDocs = res.docs || [];
      renderRagStatus(res.status);
      renderRagDocList();
    } catch {}
  }

  async function previewRagItem(item) {
    if (!item) return;
    if (item.source_type === 'task') {
      switchView('tasks');
      await selectTask(item.source_path);
      return;
    }
    const box = $('rag-preview-box');
    const titleEl = $('rag-preview-title');
    const preEl = $('rag-preview-content');
    titleEl.textContent = `${item.title || item.source_path} · 加载中…`;
    preEl.textContent = '';
    box.hidden = false;
    try {
      if (item.source_type === 'library') {
        const res = await api(`/api/library/file?path=${encodeURIComponent(item.source_path)}`);
        titleEl.textContent = `${item.title || item.source_path}（个人资料）`;
        preEl.textContent = res.content || '（空文档）';
      } else {
        const res = await api('/api/connectors/invoke', {
          method: 'POST',
          body: { action: 'files.read', args: { path: item.source_path, max_chars: 16000 }, source: 'desktop_self_test' },
        });
        if (!res.ok) throw new Error(res.error || '无法读取该文件');
        titleEl.textContent = `${item.title || item.source_path}（${item.source_path}）`;
        preEl.textContent = (res.data && res.data.content) || '（无文本内容）';
      }
    } catch (e) {
      titleEl.textContent = `${item.title || item.source_path} · 预览失败`;
      preEl.textContent = String(e.message || e);
    }
  }

  async function runRagSearch(query) {
    const q = (query || '').trim();
    if (!q) return;
    const wrap = $('rag-hits-wrap');
    wrap.innerHTML = '<div class="empty-inline">正在执行混合语义检索…</div>';
    $('rag-preview-box').hidden = true;
    try {
      const res = await api('/api/rag/search', {
        method: 'POST',
        body: { query: q, top_k: 8, source_type: state.ragSourceFilter },
      });
      const hits = res.hits || [];
      wrap.innerHTML = '';
      if (!hits.length) {
        wrap.innerHTML = '<div class="empty-inline">未检索到相关内容，可尝试点击右上角「增量更新索引」或换关键词。</div>';
        return;
      }
      hits.forEach((h) => {
        const card = document.createElement('div');
        card.className = 'rag-hit-card';
        const head = document.createElement('div');
        head.className = 'rag-hit-head';
        const title = document.createElement('div');
        title.className = 'rag-hit-title';
        title.textContent = h.title || h.source_path;
        const badge = document.createElement('span');
        badge.className = 'debug-tag ok';
        badge.textContent = `${ragSourceLabels[h.source_type] || h.source_type} · ${h.match_mode} · ${h.score}`;
        head.append(title, badge);

        const meta = document.createElement('div');
        meta.className = 'rag-hit-meta';
        meta.textContent = `${h.heading ? `章节：${h.heading} · ` : ''}路径：${h.source_path}`;

        const snip = document.createElement('div');
        snip.className = 'rag-hit-snippet';
        snip.textContent = h.snippet || '';

        const ops = document.createElement('div');
        ops.className = 'rag-hit-ops';
        const viewBtn = document.createElement('button');
        viewBtn.type = 'button';
        viewBtn.className = 'btn ghost sm';
        viewBtn.textContent = h.source_type === 'task' ? '打开任务' : '查看原文';
        viewBtn.addEventListener('click', () => previewRagItem(h));
        ops.appendChild(viewBtn);

        if (h.source_type === 'whitelist') {
          const phoneBtn = document.createElement('button');
          phoneBtn.type = 'button';
          phoneBtn.className = 'btn ghost sm';
          phoneBtn.textContent = '↗ 发到手机';
          phoneBtn.addEventListener('click', async () => {
            try {
              const r = await api('/api/connectors/invoke', {
                method: 'POST',
                body: { action: 'files.send_to_phone', args: { path: h.source_path }, source: 'desktop_self_test' },
              });
              toast(r.ok ? `已发送到手机：${h.title}` : (r.error || '发送失败'));
              await loadPhoneFiles();
            } catch (e) { toast(e.message || '发送失败'); }
          });
          ops.appendChild(phoneBtn);
        }

        const taskBtn = document.createElement('button');
        taskBtn.type = 'button';
        taskBtn.className = 'btn ghost sm';
        taskBtn.textContent = '转成任务';
        taskBtn.addEventListener('click', () => {
          $('new-title').value = `基于「${h.title}」继续处理`;
          $('new-prompt').value = `请参考以下本地知识库命中片段完成需求：\n来源：${h.source_path}\n章节：${h.heading}\n内容：\n${h.snippet}`;
          $('task-dialog').showModal();
        });
        ops.appendChild(taskBtn);

        card.append(head, meta, snip, ops);
        wrap.appendChild(card);
      });
    } catch (e) {
      wrap.innerHTML = `<div class="empty-inline">${e.message || '检索失败'}</div>`;
    }
  }

  $('rag-doc-filter').addEventListener('input', (e) => {
    state.ragDocFilter = e.target.value;
    renderRagDocList();
  });

  $('rag-search-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    await runRagSearch($('rag-search-input').value);
  });

  $('rag-source-chips').querySelectorAll('button[data-src]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      state.ragSourceFilter = btn.dataset.src || '';
      $('rag-source-chips').querySelectorAll('button[data-src]').forEach((b) => b.classList.toggle('active', b === btn));
      const q = $('rag-search-input').value.trim();
      if (q) await runRagSearch(q);
    });
  });

  $('btn-rag-close-preview').addEventListener('click', () => {
    $('rag-preview-box').hidden = true;
  });

  async function triggerReindex(force) {
    toast(force ? '正在全量重建本地知识库索引…' : '正在增量扫描更新知识库…');
    try {
      const res = await api('/api/rag/reindex', { method: 'POST', body: { force, sync: true } });
      renderRagStatus(res.status);
      await loadRagDocs();
      toast(`索引完成：新增 ${res.status.added || 0} · 更新 ${res.status.updated || 0} · 移除 ${res.status.removed || 0}`);
    } catch (e) { toast(e.message || '索引更新失败'); }
  }

  $('btn-rag-reindex-inc').addEventListener('click', () => triggerReindex(false));
  $('btn-rag-reindex-full').addEventListener('click', () => triggerReindex(true));

  $('btn-rag-config').addEventListener('click', async () => {
    try {
      const cfg = await api('/api/rag/config');
      $('rag-inc-whitelist').checked = Boolean(cfg.include_whitelist);
      $('rag-inc-library').checked = Boolean(cfg.include_library);
      $('rag-inc-tasks').checked = Boolean(cfg.include_tasks);
      $('rag-embed-url').value = cfg.embedding_base_url || '';
      $('rag-embed-model').value = cfg.embedding_model || '';
      $('rag-embed-key').value = '';
      $('rag-embed-clear').checked = false;
      $('rag-embed-key-status').textContent = cfg.has_embedding_key ? '（已加密保存 Key）' : '（未配置）';
      $('rag-config-dialog').showModal();
    } catch (e) { toast(e.message || '读取知识库配置失败'); }
  });

  $('rag-config-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    try {
      const cfg = await api('/api/rag/config', {
        method: 'POST',
        body: {
          include_whitelist: $('rag-inc-whitelist').checked,
          include_library: $('rag-inc-library').checked,
          include_tasks: $('rag-inc-tasks').checked,
          embedding_base_url: $('rag-embed-url').value.trim(),
          embedding_model: $('rag-embed-model').value.trim(),
          embedding_api_key: $('rag-embed-key').value.trim() || null,
          clear_embedding_key: $('rag-embed-clear').checked,
        },
      });
      renderRagStatus(cfg.status);
      $('rag-config-dialog').close();
      toast('知识库配置已保存');
    } catch (e2) { toast(e2.message || '保存配置失败'); }
  });

  // --- Cross-View Ongoing Strip & Live Tool Debug Console ---
  let lastDebugPayload = null;

  function renderOngoingGlobalStrip(dbg) {
    const strip = $('ongoing-global-strip');
    const liveBadge = $('debug-live-badge');
    const ongoing = Array.isArray(dbg && dbg.ongoing_tasks) ? dbg.ongoing_tasks : [];
    const approvals = Array.isArray(dbg && dbg.pending_approvals) ? dbg.pending_approvals : [];
    if (liveBadge) {
      liveBadge.textContent = approvals.length > 0 ? `${approvals.length} 待批` : `${ongoing.length} 运行`;
      liveBadge.className = approvals.length > 0 ? 'weixin-badge warn' : (ongoing.length > 0 ? 'weixin-badge' : 'weixin-badge offline');
    }
    if (!strip) return;
    if (!ongoing.length && !approvals.length) {
      strip.hidden = true;
      strip.innerHTML = '';
      return;
    }
    strip.hidden = false;
    strip.innerHTML = '';
    const lead = document.createElement('span');
    lead.textContent = '⏳ 实时状态：';
    strip.appendChild(lead);
    approvals.slice(0, 2).forEach((ap) => {
      const pill = document.createElement('button');
      pill.type = 'button';
      pill.className = 'ongoing-pill warn';
      pill.textContent = `待确认：${ap.tool}`;
      pill.addEventListener('click', () => {
        if (ap.task_id === '__connectors__') $('btn-connectors').click();
        else { switchView('tasks'); selectTask(ap.task_id); }
      });
      strip.appendChild(pill);
    });
    ongoing.slice(0, 3).forEach((t) => {
      const pill = document.createElement('button');
      pill.type = 'button';
      pill.className = 'ongoing-pill';
      pill.textContent = `${t.title} · ${statusMap[t.status] || t.status}`;
      pill.title = t.latest_event || t.title;
      pill.addEventListener('click', () => {
        switchView('tasks');
        selectTask(t.id);
      });
      strip.appendChild(pill);
    });
    const dbgBtn = document.createElement('button');
    dbgBtn.type = 'button';
    dbgBtn.className = 'ongoing-pill';
    dbgBtn.textContent = '打开调试台 ›';
    dbgBtn.addEventListener('click', () => $('btn-debug-console').click());
    strip.appendChild(dbgBtn);
  }

  function renderDebugConsole(dbg) {
    if (!dbg) return;
    const ogList = $('dbg-ongoing-list');
    const apWrap = $('dbg-approvals-list');
    const trList = $('dbg-trace-list');
    const ongoing = Array.isArray(dbg.ongoing_tasks) ? dbg.ongoing_tasks : [];
    const recent = Array.isArray(dbg.recent_tasks) ? dbg.recent_tasks : [];
    ogList.innerHTML = '';
    const displayTasks = ongoing.length ? ongoing : recent.slice(0, 4);
    if (!displayTasks.length) {
      ogList.innerHTML = '<div class="empty-inline">当前无运行或近期任务</div>';
    } else {
      displayTasks.forEach((t) => {
        const row = document.createElement('div');
        row.className = 'phone-file-row';
        const info = document.createElement('div');
        info.className = 'phone-file-info';
        const name = document.createElement('div');
        name.className = 'phone-file-name';
        name.textContent = `[${statusMap[t.status] || t.status}] ${t.title} (${t.role || 'implement'})`;
        const meta = document.createElement('div');
        meta.className = 'phone-file-meta';
        meta.textContent = t.latest_event || `步数 ${t.event_count || 0} · ${shortTime(t.updated_at)}`;
        info.append(name, meta);
        const go = document.createElement('button');
        go.type = 'button';
        go.className = 'btn ghost sm';
        go.textContent = '查看';
        go.addEventListener('click', () => {
          $('debug-console-dialog').close();
          switchView('tasks');
          selectTask(t.id);
        });
        row.append(info, go);
        ogList.appendChild(row);
      });
    }

    const approvals = Array.isArray(dbg.pending_approvals) ? dbg.pending_approvals : [];
    apWrap.innerHTML = '';
    apWrap.hidden = !approvals.length;
    approvals.forEach((ap) => {
      const card = document.createElement('div');
      card.className = 'approval-card';
      const title = document.createElement('div');
      title.className = 'approval-title';
      title.textContent = `待确认：${ap.tool}（${ap.task_title || ap.task_id}）`;
      const ops = document.createElement('div');
      ops.className = 'approval-actions';
      const okBtn = document.createElement('button');
      okBtn.type = 'button';
      okBtn.className = 'btn primary sm';
      okBtn.textContent = '✓ 允许一次';
      okBtn.addEventListener('click', async () => {
        await resolveTaskApproval(ap.task_id, ap.token_id, 'approve');
        await loadDebugStream();
      });
      const noBtn = document.createElement('button');
      noBtn.type = 'button';
      noBtn.className = 'btn danger sm';
      noBtn.textContent = '✕ 拒绝';
      noBtn.addEventListener('click', async () => {
        await resolveTaskApproval(ap.task_id, ap.token_id, 'deny');
        await loadDebugStream();
      });
      ops.append(okBtn, noBtn);
      card.append(title, ops);
      apWrap.appendChild(card);
    });

    const kw = state.debugKeyword.trim().toLowerCase();
    const traces = (Array.isArray(dbg.traces) ? dbg.traces : []).filter((tr) => {
      if (state.debugCategory !== 'all' && tr.category !== state.debugCategory) return false;
      if (kw) {
        const hay = `${tr.tool || ''} ${tr.task_title || ''} ${tr.summary || ''} ${tr.status || ''}`.toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });
    trList.innerHTML = '';
    if (!traces.length) {
      trList.innerHTML = '<div class="empty-inline">暂无匹配的追踪记录</div>';
      return;
    }
    traces.slice(0, 60).forEach((tr) => {
      const row = document.createElement('div');
      row.className = 'dbg-trace-row';
      const head = document.createElement('div');
      head.className = 'debug-head';
      const left = document.createElement('span');
      left.textContent = `${tr.tool || tr.type || ''} · ${tr.task_title || tr.source || ''}`;
      const right = document.createElement('span');
      right.className = `debug-tag ${['failed', 'error', 'denied', 'blocked'].includes(tr.status) ? 'err' : (['ok', 'completed', 'approved'].includes(tr.status) ? 'ok' : '')}`;
      right.textContent = `${tr.category} · ${tr.status || 'info'} · ${shortTime(tr.at)}`;
      head.append(left, right);
      row.appendChild(head);
      if (tr.summary || tr.arguments) {
        const body = document.createElement('div');
        body.className = 'debug-body';
        body.textContent = `${tr.arguments ? `args: ${tr.arguments}\n` : ''}${tr.summary || ''}`.trim();
        row.appendChild(body);
      }
      trList.appendChild(row);
    });
  }

  async function loadDebugStream() {
    try {
      const dbg = await api('/api/debug/stream');
      lastDebugPayload = dbg;
      if (dbg.rag) renderRagStatus(dbg.rag);
      renderOngoingGlobalStrip(dbg);
      if ($('debug-console-dialog').open) {
        renderDebugConsole(dbg);
      }
    } catch {}
  }

  $('btn-debug-console').addEventListener('click', async () => {
    $('debug-console-dialog').showModal();
    await loadDebugStream();
  });
  $('btn-refresh-debug').addEventListener('click', loadDebugStream);
  $('dbg-cat-chips').querySelectorAll('button[data-cat]').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.debugCategory = btn.dataset.cat || 'all';
      $('dbg-cat-chips').querySelectorAll('button[data-cat]').forEach((b) => b.classList.toggle('active', b === btn));
      renderDebugConsole(lastDebugPayload);
    });
  });
  $('dbg-keyword').addEventListener('input', (e) => {
    state.debugKeyword = e.target.value;
    renderDebugConsole(lastDebugPayload);
  });

  // --- Unified Interactive Card Sandbox workspace ---
  async function pinCardToStore(card, source = 'task', sourceRef = '') {
    const res = await api('/api/cards', {
      method: 'POST',
      body: {
        id: card.id,
        title: card.title,
        kind: card.kind,
        spec: card.spec || {},
        html: card.html || '',
        state: card.state || {},
        source,
        source_ref: sourceRef,
        pinned: true,
        sync_cloud: true,
      },
    });
    return res.card;
  }

  async function handleCardBridgeEvent(type, payload, card, taskId = '') {
    if (type === 'copy_text') {
      const txt = String((payload && payload.text) || '');
      if (txt) {
        try { await navigator.clipboard.writeText(txt); } catch {}
        try { await api('/api/connectors/invoke', { method: 'POST', body: { action: 'clipboard.write', args: { text: txt }, source: 'desktop_self_test' } }); } catch {}
        toast('已复制卡片内容到剪贴板');
      }
      return;
    }
    if (type === 'toast') {
      toast((payload && payload.message) || '来自交互卡片');
      return;
    }
    try {
      let cardId = String(card.id || '');
      const existsInStore = state.cards.some((c) => c.id === cardId);
      if (!existsInStore) {
        const pinned = await pinCardToStore(card, taskId ? 'task' : 'desktop', taskId);
        cardId = pinned.id;
        card.id = cardId;
        state.cards.unshift(pinned);
        renderCardsSidebar();
      }
      const res = await api(`/api/cards/${encodeURIComponent(cardId)}/event`, {
        method: 'POST',
        body: {
          type,
          payload: payload || {},
          source: 'desktop',
          task_id: taskId || null,
        },
      });
      if (res.card) {
        card.state = res.card.state || card.state;
        state.cards = [res.card, ...state.cards.filter((c) => c.id !== res.card.id)];
        renderCardsSidebar();
        if (state.selectedCardId === res.card.id) renderCardStage(res.card);
      }
      if (res.receipt && type !== 'save_state') {
        toast(res.receipt);
      }
      if (res.created_task_id) {
        await loadTasks();
      }
      await loadCards(true);
    } catch (e) {
      toast(e.message || '卡片桥接操作失败');
    }
  }

  function renderTaskInlineCards(t) {
    const wrap = $('task-cards-wrap');
    if (!wrap || !window.PACardSandbox) return;
    const text = String(t.final || '');
    const key = `${t.id}:${text.length}:${text.slice(0, 80)}`;
    if (state.renderedTaskCardsKey === key) return;
    state.renderedTaskCardsKey = key;

    const extracted = window.PACardSandbox.extractFromMarkdown(text);
    wrap.innerHTML = '';
    wrap.hidden = !extracted.length;
    extracted.forEach((rawCard, idx) => {
      const card = { ...rawCard, id: `task_${t.id}_${idx + 1}` };
      const box = document.createElement('div');
      box.className = 'inline-card-box';
      const head = document.createElement('div');
      head.className = 'inline-card-head';
      const title = document.createElement('span');
      title.textContent = `🧩 ${card.title}`;
      const pinBtn = document.createElement('button');
      pinBtn.type = 'button';
      pinBtn.className = 'btn ghost sm';
      pinBtn.textContent = '📌 固定到卡片库';
      pinBtn.addEventListener('click', async () => {
        try {
          const saved = await pinCardToStore(card, 'task', t.id);
          toast(`已固定交互卡片「${saved.title}」`);
          await loadCards();
        } catch (e) { toast(e.message || '固定失败'); }
      });
      head.append(title, pinBtn);
      const mountEl = document.createElement('div');
      box.append(head, mountEl);
      wrap.appendChild(box);
      window.PACardSandbox.mount(mountEl, card, {
        onEvent: (evType, payload, curCard) => handleCardBridgeEvent(evType, payload, curCard, t.id),
      });
    });
  }

  function renderCardsSidebar() {
    const countEl = $('nav-cards-count');
    if (countEl) countEl.textContent = String(state.cards.length);
    const list = $('cards-sb-list');
    if (!list) return;
    list.innerHTML = '';
    if (!state.cards.length) {
      list.innerHTML = '<div class="empty-inline">点击上方模板新建卡片，或点「☁ 同步手机/5G」</div>';
      return;
    }
    state.cards.forEach((c) => {
      const row = document.createElement('div');
      row.className = `task-row ${c.id === state.selectedCardId ? 'active' : ''}`;
      row.innerHTML = `<span class="task-dot completed"></span><div class="task-row-body"><div class="task-row-title"></div><div class="task-row-meta"></div></div>`;
      row.querySelector('.task-row-title').textContent = c.title || c.id;
      row.querySelector('.task-row-meta').textContent = `${c.kind === 'a2ui' ? 'A2UI' : 'HTML'} · ${shortTime(c.updated_at)}`;
      row.addEventListener('click', () => selectCard(c.id));
      list.appendChild(row);
    });
  }

  function renderCardStage(card) {
    if (!card) {
      $('cards-empty').hidden = false;
      $('cards-body').hidden = true;
      return;
    }
    $('cards-empty').hidden = true;
    $('cards-body').hidden = false;
    $('card-kind-pill').textContent = card.kind === 'a2ui' ? 'A2UI 沙盒' : 'HTML 沙盒';
    $('card-stage-meta').textContent = `来源：${card.source || 'desktop'} · 更新：${shortTime(card.updated_at)}`;
    $('card-stage-title').textContent = card.title || card.id;
    const mountEl = $('card-stage-mount');
    if (window.PACardSandbox) {
      window.PACardSandbox.mount(mountEl, card, {
        onEvent: (evType, payload, curCard) => handleCardBridgeEvent(evType, payload, curCard, ''),
      });
    }
    const evList = $('card-events-list');
    if (evList) {
      evList.innerHTML = '';
      const rel = (state.cardEvents || []).filter((e) => e.card_id === card.id).slice(0, 10);
      if (!rel.length) {
        evList.innerHTML = '<div class="empty-inline">暂无回传事件；在上方卡片打卡或点击操作按钮即可双向联动。</div>';
      } else {
        rel.forEach((ev) => {
          const r = document.createElement('div');
          r.className = 'phone-file-row';
          r.innerHTML = `<div class="phone-file-info"><div class="phone-file-name"></div><div class="phone-file-meta"></div></div>`;
          r.querySelector('.phone-file-name').textContent = `[${ev.type}] ${ev.summary || ''}`;
          r.querySelector('.phone-file-meta').textContent = `${ev.source || 'desktop'} · ${shortTime(ev.at)}`;
          evList.appendChild(r);
        });
      }
    }
  }

  function selectCard(cardId) {
    state.selectedCardId = cardId;
    renderCardsSidebar();
    const card = state.cards.find((c) => c.id === cardId);
    renderCardStage(card || null);
  }

  async function loadCards(silent = false) {
    try {
      const res = await api('/api/cards');
      state.cards = res.cards || [];
      state.cardEvents = res.recent_events || [];
      renderCardsSidebar();
      if (state.selectedCardId) {
        const cur = state.cards.find((c) => c.id === state.selectedCardId);
        if (!silent) renderCardStage(cur || null);
      } else if (state.cards.length && state.view === 'cards') {
        selectCard(state.cards[0].id);
      }
    } catch {}
  }

  async function createCardFromTemplate(tplId) {
    try {
      const res = await api('/api/cards', { method: 'POST', body: { template_id: tplId, sync_cloud: true } });
      await loadCards();
      if (res.card) selectCard(res.card.id);
      toast(`已创建卡片：${res.card.title}`);
    } catch (e) { toast(e.message || '创建卡片失败'); }
  }

  $('btn-card-tpl-habit').addEventListener('click', () => createCardFromTemplate('habit_board'));
  $('btn-card-tpl-chart').addEventListener('click', () => createCardFromTemplate('weekly_chart'));
  $('btn-card-tpl-kanban').addEventListener('click', () => createCardFromTemplate('project_kanban'));

  $('btn-cards-sync').addEventListener('click', async () => {
    try {
      const res = await api('/api/cards/sync', { method: 'POST', body: {} });
      state.cards = res.cards || [];
      renderCardsSidebar();
      if (state.selectedCardId) renderCardStage(state.cards.find((c) => c.id === state.selectedCardId) || null);
      toast(`已同步：拉取 ${res.pulled || 0} · 推送 ${res.pushed || 0}`);
    } catch (e) { toast(e.message || '同步卡片失败'); }
  });

  $('btn-card-delete').addEventListener('click', async () => {
    if (!state.selectedCardId) return;
    try {
      await api(`/api/cards/${encodeURIComponent(state.selectedCardId)}/delete`, { method: 'POST', body: {} });
      state.selectedCardId = null;
      await loadCards();
      renderCardStage(null);
      toast('已删除交互卡片');
    } catch (e) { toast(e.message || '删除卡片失败'); }
  });

  loadHealthAndRunners();
  loadTasks();
  loadPhoneFiles();
  loadWeixinStatus();
  loadToolsPolicies();
  loadConnectivity();
  loadConnectors();
  loadRagDocs();
  loadCards();
  loadDebugStream();
  setInterval(loadTasks, 4000);
  setInterval(loadConnectivity, 10000);
  setInterval(loadConnectors, 8000);
  setInterval(() => {
    if ($('debug-console-dialog').open && !$('dbg-auto-refresh').checked) return;
    loadDebugStream();
  }, 4500);
})();
