(() => {
  const state = {
    view: 'tasks',
    showArchived: false,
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
    return state.tasks.filter((t) => {
      const arch = Boolean(t.archived);
      if (state.showArchived ? !arch : arch) return false;
      if (q && !cleanTitle(t).toLowerCase().includes(q) && !(t.id || '').toLowerCase().includes(q)) return false;
      return true;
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
    $('detail-meta').textContent = `${shortTime(t.updated_at || t.created_at)} · ${t.kind === 'coding' ? '电脑任务' : '云端任务'}`;
    $('detail-meta').title = t.id;

    const active = ['running', 'queued', 'cancelling'].includes(t.status);
    $('btn-run').hidden = active || t.status === 'completed';
    $('btn-cancel').hidden = !active;
    $('btn-archive').hidden = active;
    $('btn-archive').textContent = t.archived ? '取消归档' : '归档';

    $('detail-error').hidden = !t.error;
    $('detail-error').textContent = t.error || '';

    const hasPrompt = Boolean((t.prompt || '').trim());
    $('prompt-fold').hidden = !hasPrompt;
    $('detail-prompt').textContent = t.prompt || '';

    renderMarkdownInto($('detail-final'), t.final || (active ? '正在由本机引擎执行中…' : '尚无执行结果。'));

    const events = d.events || [];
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
    $('stage-tasks').hidden = nextView !== 'tasks';
    $('stage-library').hidden = nextView !== 'library';
    $('btn-primary-add').title = nextView === 'tasks' ? '新建任务' : '新建资料';
    if (nextView === 'library') loadLibrary();
  }

  document.querySelectorAll('.mode-btn').forEach((btn) => {
    btn.addEventListener('click', () => switchView(btn.dataset.view));
  });

  $('btn-primary-add').addEventListener('click', () => {
    if (state.view === 'tasks') $('task-dialog').showModal();
    else $('doc-dialog').showModal();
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

  $('continue-form').addEventListener('submit', async (e) => {
    e.preventDefault();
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
      const created = await api('/api/tasks', {
        method: 'POST',
        body: {
          title: $('new-title').value.trim(),
          prompt: $('new-prompt').value.trim(),
          kind: 'coding',
          domain: $('new-domain').value,
        },
      });
      if ($('new-autorun').value === '1') {
        await api(`/api/tasks/${encodeURIComponent(created.id)}/run`, { method: 'POST', body: {} });
      }
      $('task-dialog').close();
      $('new-title').value = '';
      $('new-prompt').value = '';
      await loadTasks();
      await selectTask(created.id);
      toast('任务已创建');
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

  loadHealthAndRunners();
  loadTasks();
  loadPhoneFiles();
  loadWeixinStatus();
  setInterval(loadTasks, 4000);
})();
