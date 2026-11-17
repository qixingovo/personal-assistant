'use strict';

(() => {
  const $ = (id) => document.getElementById(id);
  const kinds = { general: '日常协助', coding: '编程 · Beta', research: '研究整理' };
  const domains = { learning: '学习', life: '生活', projects: '项目' };
  const statusLabels = { draft: '草稿', queued: '排队中', pending: '等待中', running: '运行中', cancelling: '取消中', completed: '已完成', succeeded: '已完成', done: '已完成', failed: '执行出错', error: '执行出错', cancelled: '已取消', canceled: '已取消', paused: '已暂停', waiting: '等待继续', waiting_input: '等待补充', interrupted: '已中断', needs_review: '待核对' };
  const activeStatuses = new Set(['running', 'queued', 'pending', 'cancelling']);
  const successStatuses = new Set(['completed', 'succeeded', 'done']);
  const state = { tasks: [], selectedId: null, task: null, view: 'chat', tab: 'activity', eventsKey: '', filesKey: '', libraryKey: '', detailToken: 0, fileToken: 0, listLoaded: false, busy: false, polling: false, libraryLoaded: false, createRequestId: null, runRequestId: null };
  const chat = { task: null, loaded: false, busy: false, token: 0, eventsKey: null, request: null, loadError: '', actionError: '' };
  const chatEventTypes = new Set(['user', 'reply', 'state', 'tool_start', 'tool_end', 'error']);
  const editors = { task: null, library: null };
  let toastTimer;

  function node(tag, className, text) {
    const el = document.createElement(tag);
    if (className) el.className = className;
    if (text !== undefined) el.textContent = text;
    return el;
  }
  function text(value) {
    if (value === null || value === undefined) return '';
    if (typeof value === 'string') return value;
    try { return JSON.stringify(value, null, 2); } catch { return String(value); }
  }
  function statusOf(task) { return String(task?.status || 'draft').toLowerCase(); }
  function requestId() { return globalThis.crypto?.randomUUID?.() || `web-${Date.now()}-${Math.random().toString(36).slice(2)}`; }
  function showError(id, message = '') { const el = $(id); el.textContent = message; el.hidden = !message; }
  function toast(message) { clearTimeout(toastTimer); $('toast').textContent = message; $('toast').hidden = false; toastTimer = setTimeout(() => { $('toast').hidden = true; }, 3500); }
  function formatDate(value) { if (!value) return '时间待同步'; const d = new Date(value); return Number.isNaN(d.getTime()) ? String(value) : d.toLocaleString('zh-CN', { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' }); }
  async function api(path, options = {}) {
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 20000);
    try {
      const response = await fetch(path, { ...options, signal: controller.signal, cache: 'no-store', headers: { Accept: 'application/json', ...(options.body ? { 'Content-Type': 'application/json' } : {}), ...options.headers } });
      let data;
      try { data = await response.json(); } catch { throw new Error(`服务响应格式异常（HTTP ${response.status}）`); }
      if (!response.ok) {
        const error = new Error(text(data.error) || `请求失败（HTTP ${response.status}）`);
        error.status = response.status;
        throw error;
      }
      return data;
    } catch (error) {
      if (error.name === 'AbortError') throw new Error('请求超时，请检查服务连接后重试。');
      throw error;
    } finally { clearTimeout(timeout); }
  }
  const post = (path, body) => api(path, { method: 'POST', body: JSON.stringify(body) });
  function taskURL(id = state.selectedId) { return `/api/tasks/${encodeURIComponent(id)}`; }
  function validRelativePath(path) { return typeof path === 'string' && path.length > 0 && !path.startsWith('/') && !/[\\\u0000-\u001f:]/.test(path) && path.split('/').every((part) => part && part !== '.' && part !== '..'); }
  function validOutput(path) { return validRelativePath(path) && path.startsWith('outputs/'); }
  function isMarkdown(path) { return /\.md$/i.test(path); }
  function isTextFile(path) { return /\.(md|txt|json|jsonl|csv|tsv|log|yaml|yml|toml|ini|cfg|conf|xml|html|css|js|mjs|cjs|jsx|ts|tsx|py|sh|ps1|bat|sql|c|h|cpp|hpp|java|rs|go|rb|php|svg|gitignore)$/i.test(path) || !path.split('/').pop().includes('.'); }
  function bytes(size) { const n = Number(size); if (!Number.isFinite(n)) return ''; return n < 1024 ? `${n} B` : n < 1048576 ? `${(n / 1024).toFixed(1)} KB` : `${(n / 1048576).toFixed(1)} MB`; }
  function canLeaveEditor(type) {
    if (editors[type]?.saving) { toast('文档正在保存，请稍等再切换。'); return false; }
    return !editors[type]?.dirty || window.confirm('当前文档有未保存内容，离开将丢弃这些编辑。仍要继续吗？');
  }

  function setView(view) {
    state.view = ['chat', 'today', 'work', 'library'].includes(view) ? view : 'chat';
    const library = state.view === 'library'; const conversation = state.view === 'chat';
    document.querySelectorAll('[data-view]').forEach((button) => { const selected = button.dataset.view === state.view; button.classList.toggle('active', selected); if (selected) button.setAttribute('aria-current', 'page'); else button.removeAttribute('aria-current'); });
    $('breadcrumb-view').textContent = conversation ? '对话' : library ? '资料' : state.view === 'work' ? '工作' : '今日';
    $('page-title').textContent = conversation ? '有什么，想和我聊聊？' : library ? '让积累，有处安放。' : state.view === 'work' ? '专注推进，逐件完成。' : '把今天，理清楚。';
    $('page-description').textContent = conversation ? '学习、生活、项目，都可以从这里聊起。始终是熟悉你的同一个助理。' : library ? '整理学习笔记、生活记录与项目资料，留给未来的自己。' : state.view === 'work' ? '所有任务在这里汇合，随时回来接着做。' : '留下一件想做的事，和个人助理一起推进。';
    $('page-eyebrow').textContent = conversation ? 'ONE ASSISTANT, ALWAYS HERE' : library ? 'A PLACE FOR YOUR THOUGHTS' : state.view === 'work' ? 'LESS NOISE, MORE PROGRESS' : 'A LITTLE CLEARER, EVERY DAY';
    $('task-list-heading').textContent = state.view === 'work' ? '全部任务' : '今日任务';
    $('chat-view').hidden = !conversation; $('task-view').hidden = library || conversation; $('library-view').hidden = !library;
    $('create-task').hidden = library; $('new-document').hidden = !library;
    if (library) void loadLibrary(); else if (!conversation) renderTasks();
    if (conversation) requestAnimationFrame(() => { const messages = $('chat-messages'); messages.scrollTop = messages.scrollHeight; });
  }
  function renderChatControls() {
    const status = chat.task ? statusOf(chat.task) : 'idle';
    const active = activeStatuses.has(status); const review = status === 'needs_review';
    $('chat-status').textContent = !chat.loaded ? '正在连接' : chat.loadError ? '同步中断' : chat.task ? statusLabels[status] || status : '随时可聊';
    $('chat-status').className = `status status-${status.replace(/[^a-z_]/g, '')}`;
    $('chat-review').hidden = !review;
    $('chat-reconcile').disabled = chat.busy; $('chat-confirm-stopped').disabled = chat.busy;
    $('chat-stop').hidden = !active; $('chat-stop').disabled = chat.busy || status === 'cancelling';
    $('chat-stop').textContent = status === 'cancelling' ? '正在停止…' : '停止';
    $('chat-send').disabled = !chat.loaded || chat.busy || active || review || !$('chat-message').value.trim();
    $('chat-send').textContent = chat.busy ? '正在提交…' : '发送 ↗';
    $('chat-input-hint').textContent = review ? '核对上次执行状态后即可继续，输入会保留' : active ? '助理正在处理，你可以先写好下一条消息' : 'Enter 发送 · Shift + Enter 换行';
    showError('chat-error', chat.actionError || chat.loadError || (chat.task?.error ? text(chat.task.error) : ''));
  }
  function renderChatEvents(events) {
    const container = $('chat-messages');
    const nearBottom = container.scrollHeight - container.scrollTop - container.clientHeight < 100;
    const oldScroll = container.scrollTop;
    const fragment = document.createDocumentFragment();
    if (!events.length) {
      const empty = node('div', 'chat-empty');
      empty.append(node('span', 'chat-empty-icon', '✳'), node('h2', '', '从一句话开始'), node('p', '', '这里还没有对话。说说你的想法、最近的困惑，或今天想做的事。'));
      fragment.append(empty);
    }
    events.forEach((event) => {
      const type = event.type;
      const message = type === 'user' || type === 'reply';
      const article = node('article', `chat-event ${message ? `chat-message chat-${type}` : 'chat-activity'}${type === 'error' ? ' chat-event-error' : ''}`);
      if (event.id !== undefined) article.dataset.eventId = text(event.id);
      const header = node('div', 'chat-event-header');
      const label = ({ user: '你', reply: '个人助理', state: '对话状态', tool_start: '工具开始', tool_end: '工具结束', error: '执行提示' })[type];
      const tool = type === 'tool_start' || type === 'tool_end';
      header.append(node('strong', '', tool ? `${label} · ${text(event.tool) || '工具'}` : label), node('time', '', formatDate(event.created_at)));
      article.append(header);
      if (event.content !== undefined && event.content !== null && event.content !== '') article.append(node('div', 'chat-event-content', text(event.content)));
      fragment.append(article);
    });
    container.replaceChildren(fragment);
    container.scrollTop = nearBottom ? container.scrollHeight : oldScroll;
  }
  async function loadChat() {
    const token = ++chat.token;
    try {
      const data = await api('/api/chat');
      if (token !== chat.token) return;
      chat.task = data.task || null; chat.loaded = true; chat.loadError = '';
      // Whitelist only the public transcript; reasoning and unknown event types stay hidden.
      const events = (Array.isArray(data.events) ? data.events : []).filter((event) => event && chatEventTypes.has(event.type));
      const key = JSON.stringify(events);
      if (key !== chat.eventsKey) { chat.eventsKey = key; renderChatEvents(events); }
    } catch (error) {
      if (token !== chat.token) return;
      chat.loadError = `对话同步失败：${error.message}。稍后自动重试，当前输入会保留。`;
      if (!chat.loaded) $('chat-messages').replaceChildren(node('div', 'empty-state', '对话暂未加载。连接恢复后会显示真实记录。'));
    } finally { if (token === chat.token) renderChatControls(); }
  }
  async function sendChat() {
    const message = $('chat-message').value.trim();
    if (!message || !chat.loaded || chat.busy || activeStatuses.has(statusOf(chat.task)) || statusOf(chat.task) === 'needs_review') return;
    if (!chat.request || chat.request.message !== message) chat.request = { message, request_id: requestId() };
    const payload = { ...chat.request }; const originalInput = $('chat-message').value;
    chat.busy = true; chat.actionError = ''; ++chat.token; renderChatControls();
    try {
      const result = await post('/api/chat', payload);
      chat.task = result.task || result; chat.request = null;
      if ($('chat-message').value === originalInput) $('chat-message').value = '';
    } catch (error) {
      chat.actionError = `发送未确认：${error.message}。原消息已保留，重试同一内容会复用 request_id，避免重复提交。`;
    } finally { chat.busy = false; renderChatControls(); await loadChat(); }
  }
  async function cancelChat() {
    if (chat.busy || !activeStatuses.has(statusOf(chat.task))) return;
    chat.busy = true; chat.actionError = ''; ++chat.token; renderChatControls();
    try { const result = await post('/api/chat/cancel', {}); if (result.task || result.status) chat.task = result.task || result; toast('已发送停止请求，等待后端确认。'); }
    catch (error) { chat.actionError = `停止请求失败：${error.message}`; }
    finally { chat.busy = false; renderChatControls(); await loadChat(); }
  }
  async function reconcileChat(confirmed) {
    if (chat.busy || statusOf(chat.task) !== 'needs_review') return;
    if (confirmed && !window.confirm('请先在 CowAgent 原版核对默认助理已停止。确认后将解除待核对状态，保留对话记录。你已核对完成吗？')) return;
    chat.busy = true; chat.actionError = ''; ++chat.token; renderChatControls();
    try { const result = await post('/api/chat/reconcile', { confirmed_stopped: confirmed }); if (result.task || result.status) chat.task = result.task || result; }
    catch (error) { chat.actionError = `核对失败：${error.message}`; }
    finally { chat.busy = false; renderChatControls(); await loadChat(); }
  }
  function isToday(value) { const date = new Date(value); const now = new Date(); return date.getFullYear() === now.getFullYear() && date.getMonth() === now.getMonth() && date.getDate() === now.getDate(); }
  function renderTasks() {
    const query = $('task-search').value.trim().toLowerCase();
    const tasks = state.tasks.filter((task) => (state.view !== 'today' || isToday(task.updated_at || task.created_at) || activeStatuses.has(statusOf(task))) && String(task.title || '').toLowerCase().includes(query)).sort((a, b) => (Date.parse(b.updated_at || b.created_at) || 0) - (Date.parse(a.updated_at || a.created_at) || 0));
    $('task-count').textContent = String(tasks.length);
    const list = $('task-list');
    const focusedId = list.contains(document.activeElement) ? document.activeElement.dataset.taskId : null;
    const fragment = document.createDocumentFragment();
    if (!tasks.length) {
      const empty = node('div', 'empty-state');
      empty.append(node('span', 'empty-small-icon', '＋'), node('strong', '', query ? '没有匹配的任务' : state.view === 'today' ? '今天，留一点空白' : '这里还没有任务'), node('p', '', query ? '换一个关键词试试。' : '从一个真实的想法开始，不必一次计划好所有事。'));
      fragment.append(empty);
    }
    tasks.forEach((task) => {
      const status = statusOf(task); const button = node('button', `task-item${String(task.id) === String(state.selectedId) ? ' selected' : ''}`);
      button.type = 'button'; button.dataset.taskId = String(task.id); button.setAttribute('aria-pressed', String(String(task.id) === String(state.selectedId)));
      const top = node('div', 'task-item-top'); top.append(node('span', 'task-kind-icon', task.kind === 'coding' ? '⌘' : task.kind === 'research' ? '⌕' : '✳'), node('span', `status status-${status.replace(/[^a-z_]/g, '')}`, statusLabels[status] || task.status || '草稿'));
      button.append(top, node('h3', '', task.title || '未命名任务'));
      const meta = node('div', 'task-item-meta'); meta.append(node('span', '', domains[task.domain] || task.domain || '未分类'), node('span', '', formatDate(task.updated_at || task.created_at))); button.append(meta);
      button.addEventListener('click', () => { void selectTask(task.id); }); fragment.append(button);
    });
    list.replaceChildren(fragment);
    if (focusedId) Array.from(list.children).find((el) => el.dataset.taskId === focusedId)?.focus({ preventScroll: true });
  }
  async function loadState() {
    const data = await api('/api/state');
    state.tasks = Array.isArray(data.tasks) ? data.tasks : [];
    state.listLoaded = true;
    $('running-count').textContent = String(Array.isArray(data.running) ? data.running.length : data.running ?? 0);
    $('parallel-count').textContent = String(data.max_parallel ?? '—');
    renderTasks();
    $('last-sync').textContent = `已同步 ${new Date().toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit', second: '2-digit' })}`;
    showError('global-error');
  }
  async function selectTask(id) {
    if (String(id) === String(state.selectedId)) return;
    if (state.busy) { toast('正在提交任务操作，请稍等再切换。'); return; }
    if (!canLeaveEditor('task')) return;
    if ($('continue-message').value.trim() && !window.confirm('当前任务的补充消息尚未发送，切换任务将清空它。继续吗？')) return;
    ++state.fileToken; editors.task = null;
    state.selectedId = id; state.task = null; state.eventsKey = ''; state.filesKey = ''; state.runRequestId = null;
    $('continue-message').value = ''; $('detail-empty').hidden = true; $('detail-content').hidden = false;
    $('detail-title').textContent = '正在读取任务…'; $('detail-time').textContent = '';
    $('event-list').replaceChildren(node('div', 'empty-state', '正在同步任务详情…'));
    $('task-files').replaceChildren(); $('task-editor').replaceChildren(node('div', 'editor-empty', '选择左侧文本文件，查看或编辑内容。'));
    $('run-task').disabled = true; $('continue-task').disabled = true; $('cancel-task').hidden = true;
    showError('task-action-error'); renderTasks();
    await loadDetail();
  }
  async function loadDetail() {
    if (state.selectedId === null) return;
    const id = state.selectedId; const token = ++state.detailToken;
    try {
      const data = await api(taskURL(id));
      if (String(id) !== String(state.selectedId) || token !== state.detailToken) return;
      state.task = data.task;
      if (!state.task) throw new Error('任务详情缺少 task 数据。');
      if ($('task-action-error').textContent.startsWith('详情同步失败：')) showError('task-action-error');
      renderDetail(data);
    } catch (error) { if (String(id) === String(state.selectedId) && token === state.detailToken) showError('task-action-error', `详情同步失败：${error.message}`); }
  }
  function renderDetail(data) {
    const task = data.task; const status = statusOf(task); const active = activeStatuses.has(status);
    $('detail-title').textContent = task.title || '未命名任务'; $('detail-status').textContent = statusLabels[status] || status;
    $('detail-status').className = `status status-${status.replace(/[^a-z_]/g, '')}`;
    $('detail-kind').textContent = kinds[task.kind] || task.kind || '日常协助'; $('detail-domain').textContent = domains[task.domain] || task.domain || '未分类';
    $('detail-time').textContent = `创建于 ${formatDate(task.created_at)} · 更新于 ${formatDate(task.updated_at)}`;
    $('detail-identity').textContent = '个人助理'; $('coding-note').hidden = task.kind !== 'coding';
    $('run-task').hidden = active; $('run-task').disabled = state.busy; $('run-task').textContent = status === 'draft' ? '运行任务' : '再次运行';
    $('cancel-task').hidden = !active; $('cancel-task').disabled = state.busy || status === 'cancelling';
    $('cancel-task').textContent = status === 'cancelling' ? '正在取消…' : '取消任务';
    $('continue-task').disabled = state.busy || active || status === 'needs_review'; $('continue-message').disabled = state.busy;
    $('run-task').hidden = active || status !== 'draft';
    $('reconcile-task').hidden = status !== 'needs_review'; $('confirm-stopped').hidden = status !== 'needs_review';
    $('reconcile-task').disabled = state.busy; $('confirm-stopped').disabled = state.busy;
    if (task.error && status === 'needs_review') showError('task-action-error', task.error);
    const events = Array.isArray(data.events) ? data.events : [];
    $('event-count').textContent = `${events.length} 条事件`;
    $('progress-label').textContent = active ? (status === 'queued' || status === 'pending' ? '已进入队列，等待执行' : status === 'cancelling' ? '等待后端结束任务' : '助理正在推进任务…') : successStatuses.has(status) ? '本次执行已完成' : status === 'draft' ? '草稿已准备好，等待你开始' : statusLabels[status] || status;
    const track = $('progress-track'); track.classList.toggle('indeterminate', active); track.classList.toggle('finished', successStatuses.has(status));
    if (successStatuses.has(status)) track.setAttribute('aria-valuenow', '100'); else if (active) track.removeAttribute('aria-valuenow'); else track.setAttribute('aria-valuenow', '0');
    const eventKey = JSON.stringify(events);
    if (eventKey !== state.eventsKey) { state.eventsKey = eventKey; renderEvents(events); }
    const files = (Array.isArray(data.files) ? data.files : []).filter((file) => validOutput(file.path));
    $('files-count').textContent = String(files.length);
    const fileKey = JSON.stringify(files);
    if (fileKey !== state.filesKey) { state.filesKey = fileKey; renderTree('task', files); }
  }
  function renderEvents(events) {
    const container = $('event-list'); const nearBottom = container.scrollHeight - container.scrollTop - container.clientHeight < 100;
    const fragment = document.createDocumentFragment();
    if (!events.length) fragment.append(node('div', 'empty-state', '还没有执行记录。运行后，进展、工具事件与回复会出现在这里。'));
    events.forEach((event) => {
      const type = String(event.type || 'event'); const isTool = !!event.tool || /tool/i.test(type); const isReply = /assistant|reply|message|response|answer/i.test(type) && !isTool;
      const article = node('article', `event ${isTool ? 'tool-event' : isReply ? 'reply-event' : ''}`);
      const header = node('div', 'event-header');
      header.append(node('span', 'event-type', isTool ? `工具 · ${text(event.tool) || type}` : isReply ? '个人助理' : ({ progress: '任务进度', status: '状态更新', error: '执行提示', user: '你的消息' }[type] || type)), node('time', '', formatDate(event.created_at)));
      article.append(header);
      if (event.status) article.append(node('span', 'event-status', text(event.status)));
      if (event.content !== undefined && event.content !== null && event.content !== '') article.append(node('pre', 'event-content', text(event.content)));
      if (event.arguments !== undefined && event.arguments !== null) { const details = node('details', 'tool-arguments'); details.append(node('summary', '', '查看工具参数'), node('pre', '', text(event.arguments))); article.append(details); }
      fragment.append(article);
    });
    container.replaceChildren(fragment);
    if (nearBottom) container.scrollTop = container.scrollHeight;
  }
  function renderTree(type, files) {
    const root = { dirs: new Map(), files: [] };
    files.forEach((file) => { const parts = file.path.split('/'); let current = root; parts.slice(0, -1).forEach((part) => { if (!current.dirs.has(part)) current.dirs.set(part, { dirs: new Map(), files: [] }); current = current.dirs.get(part); }); current.files.push(file); });
    const container = $(type === 'task' ? 'task-files' : 'library-files');
    const openPaths = new Set(Array.from(container.querySelectorAll('details[open]')).map((el) => el.dataset.folder));
    const firstRender = !container.querySelector('details');
    function branch(data, parentPath = '', depth = 0) {
      const list = node('div', 'tree-branch');
      [...data.dirs.keys()].sort((a, b) => a.localeCompare(b, 'zh-CN')).forEach((name) => { const full = parentPath + name + '/'; const details = node('details', 'tree-folder'); details.dataset.folder = full; details.open = firstRender ? depth < 2 : openPaths.has(full); details.append(node('summary', '', name), branch(data.dirs.get(name), full, depth + 1)); list.append(details); });
      data.files.sort((a, b) => a.path.localeCompare(b.path, 'zh-CN')).forEach((file) => {
        const readable = type === 'library' ? isMarkdown(file.path) : isTextFile(file.path);
        const button = node('button', 'file-item'); button.type = 'button'; button.dataset.path = file.path; button.title = file.path; button.disabled = !readable;
        button.classList.toggle('selected', editors[type]?.path === file.path);
        button.append(node('span', 'file-name', file.path.split('/').pop()), node('small', '', `${bytes(file.size)}${readable ? '' : ' · 非文本'}`));
        button.addEventListener('click', () => { void openFile(type, file.path); }); list.append(button);
      });
      return list;
    }
    container.replaceChildren(files.length ? branch(root) : node('div', 'empty-state', type === 'task' ? '尚无输出文件。' : '这里还没有资料，新建第一份 Markdown 文档吧。'));
  }
  async function loadLibrary() {
    try {
      const data = await api('/api/library');
      const files = (Array.isArray(data.files) ? data.files : []).filter((file) => validRelativePath(file.path) && isMarkdown(file.path));
      const key = JSON.stringify(files);
      if (!state.libraryLoaded || key !== state.libraryKey) { state.libraryKey = key; renderTree('library', files); }
      state.libraryLoaded = true; showError('library-error');
    } catch (error) { showError('library-error', `资料读取失败：${error.message}`); if (!state.libraryLoaded) $('library-files').replaceChildren(node('div', 'empty-state', '资料暂未加载，稍后将自动重试。')); }
  }
  async function openFile(type, path, force = false) {
    if (type === 'task' ? !validOutput(path) : !validRelativePath(path) || !isMarkdown(path)) return;
    if (!force && editors[type]?.path === path) return;
    if (!canLeaveEditor(type)) return;
    const id = state.selectedId; const token = ++state.fileToken;
    const container = $(type === 'task' ? 'task-editor' : 'library-editor');
    // Preserve an existing editor until a replacement has actually loaded.
    container.classList.add('loading'); container.setAttribute('aria-busy', 'true');
    try {
      const endpoint = type === 'task' ? `${taskURL(id)}/file?path=${encodeURIComponent(path)}` : `/api/library/file?path=${encodeURIComponent(path)}`;
      const data = await api(endpoint);
      if (token !== state.fileToken || (type === 'task' && String(id) !== String(state.selectedId))) return;
      if (data.revision === undefined) throw new Error('文件响应缺少 revision，已保留现有编辑。');
      if (editors[type]?.dirty && !window.confirm('读取期间当前文档又有了编辑，仍要切换并丢弃这些编辑吗？')) return;
      mountEditor(type, { path, content: text(data.content), revision: data.revision, taskId: id, dirty: false, saving: false });
    } catch (error) { toast(`文件读取失败：${error.message}`); }
    finally { container.classList.remove('loading'); container.removeAttribute('aria-busy'); }
  }
  function mountEditor(type, editor) {
    editors[type] = editor;
    const container = $(type === 'task' ? 'task-editor' : 'library-editor');
    const toolbar = node('div', 'editor-toolbar'); const name = node('strong', 'editor-path', editor.path); const dirty = node('span', 'editor-dirty', editor.revision === null ? '尚未创建' : '已载入');
    toolbar.append(name, dirty);
    const area = node('textarea', 'file-content'); area.value = editor.content; area.spellcheck = false; area.setAttribute('aria-label', `${editor.path} 文本内容`);
    const errorBox = node('div', 'notice error'); errorBox.hidden = true; errorBox.setAttribute('role', 'alert');
    const footer = node('div', 'editor-footer'); const revisionLabel = node('span', 'revision-label', `revision: ${text(editor.revision) || 'null'}`); const actions = node('div', 'editor-actions'); const reload = node('button', 'button subtle', '重新读取'); reload.type = 'button'; reload.disabled = editor.revision === null; const save = node('button', 'button secondary', '保存文档'); save.type = 'button';
    actions.append(reload, save); footer.append(revisionLabel, actions); container.replaceChildren(toolbar, area, errorBox, footer);
    function updateDirty() { editor.content = area.value; editor.dirty = editor.content !== editor.savedContent || editor.revision === null; dirty.textContent = editor.dirty ? '未保存' : '已保存'; dirty.classList.toggle('is-dirty', editor.dirty); }
    editor.savedContent = editor.content;
    area.addEventListener('input', updateDirty);
    reload.addEventListener('click', () => { void openFile(type, editor.path, true); });
    save.addEventListener('click', async () => {
      if (editor.saving) return;
      const content = area.value; editor.saving = true; save.disabled = true; reload.disabled = true; save.textContent = '正在保存…'; errorBox.hidden = true;
      try {
        const endpoint = type === 'task' ? `${taskURL(editor.taskId)}/file?path=${encodeURIComponent(editor.path)}` : '/api/library/file';
        const data = await post(endpoint, { path: editor.path, content, revision: editor.revision });
        if (data.revision === undefined) throw new Error('保存响应缺少 revision；请重新读取核对服务端版本。');
        editor.revision = data.revision; editor.savedContent = content; updateDirty(); revisionLabel.textContent = `revision: ${text(editor.revision)}`; toast('文档已保存');
        if (type === 'library') void loadLibrary();
      } catch (error) {
        errorBox.textContent = error.status === 409 || error.status === 412 ? `版本冲突：${error.message}。本地编辑已保留。请先复制当前内容，再点击“重新读取”核对最新版本后合并。` : `保存失败：${error.message}。本地编辑已保留。`;
        errorBox.hidden = false;
      } finally { editor.saving = false; save.disabled = false; reload.disabled = editor.revision === null; save.textContent = '保存文档'; }
    });
    document.querySelectorAll(`#${type === 'task' ? 'task-files' : 'library-files'} .file-item`).forEach((button) => button.classList.toggle('selected', button.dataset.path === editor.path));
  }
  function setTab(tab) {
    state.tab = tab;
    document.querySelectorAll('[data-tab]').forEach((button) => { const selected = button.dataset.tab === tab; button.classList.toggle('active', selected); button.setAttribute('aria-selected', String(selected)); });
    $('activity-panel').hidden = tab !== 'activity'; $('files-panel').hidden = tab !== 'files';
  }
  async function runTask(withMessage) {
    if (!state.task || state.busy || activeStatuses.has(statusOf(state.task))) return;
    const message = withMessage ? $('continue-message').value.trim() : '';
    if (withMessage && !message) { $('continue-message').focus(); toast('先写下希望继续推进的内容。'); return; }
    if (!withMessage && $('continue-message').value.trim()) { toast('已有补充内容，请使用“继续任务”一起发送。'); $('continue-message').focus(); return; }
    const id = state.selectedId; state.busy = true; showError('task-action-error');
    const payload = { request_id: state.runRequestId || (state.runRequestId = requestId()) }; if (message) payload.message = message;
    $('run-task').disabled = true; $('continue-task').disabled = true; $('continue-message').disabled = true;
    try {
      await post(`${taskURL(id)}/run`, payload); state.runRequestId = null;
      if (String(id) === String(state.selectedId) && message) $('continue-message').value = '';
      toast('任务已提交，正在等待后端执行。');
      await loadState().catch((error) => showError('global-error', `任务已提交，列表同步暂未成功：${error.message}`));
    } catch (error) { if (String(id) === String(state.selectedId)) showError('task-action-error', `提交失败：${error.message}。再次提交将复用本次 request_id。`); }
    finally { state.busy = false; await loadDetail(); $('continue-message').disabled = false; }
  }
  async function cancelTask() {
    if (!state.task || state.busy) return;
    const id = state.selectedId; state.busy = true; $('cancel-task').disabled = true; showError('task-action-error');
    try { await post(`${taskURL(id)}/cancel`, {}); toast('已发送取消请求，等待后端确认。'); await loadState().catch((error) => showError('global-error', `取消请求已发送，列表同步暂未成功：${error.message}`)); }
    catch (error) { if (String(id) === String(state.selectedId)) showError('task-action-error', `取消请求失败：${error.message}`); }
    finally { state.busy = false; await loadDetail(); }
  }
  async function health() {
    try { await api('/api/health'); $('health-dot').className = 'dot connected'; $('health-label').textContent = '服务已连接'; }
    catch { $('health-dot').className = 'dot disconnected'; $('health-label').textContent = '服务连接中断'; }
  }
  async function poll() {
    if (state.polling) return;
    state.polling = true;
    try {
      await Promise.all([loadState().catch((error) => { showError('global-error', `同步失败：${error.message}。页面将自动重试，当前输入会保留。`); if (!state.listLoaded) $('task-list').replaceChildren(node('div', 'empty-state', '任务暂未加载，请检查后端服务。')); }), loadDetail(), chat.busy ? Promise.resolve() : loadChat(), state.view === 'library' ? loadLibrary() : Promise.resolve(), health()]);
    } finally { state.polling = false; }
  }

  document.querySelectorAll('[data-view]').forEach((button) => button.addEventListener('click', () => { location.hash = button.dataset.view; setView(button.dataset.view); }));
  window.addEventListener('hashchange', () => setView(location.hash.slice(1)));
  document.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', () => $(button.dataset.close).close()));
  function showCreate() { showError('create-error'); $('task-dialog').showModal(); $('task-title').focus(); }
  $('create-task').addEventListener('click', () => { location.hash = 'work'; setView('work'); showCreate(); }); $('empty-create').addEventListener('click', showCreate);
  $('chat-form').addEventListener('submit', (event) => { event.preventDefault(); void sendChat(); });
  $('chat-message').addEventListener('input', () => { renderChatControls(); });
  $('chat-message').addEventListener('keydown', (event) => { if (event.key === 'Enter' && !event.shiftKey && !event.isComposing && event.keyCode !== 229) { event.preventDefault(); if (!$('chat-send').disabled) void sendChat(); } });
  $('chat-stop').addEventListener('click', () => { void cancelChat(); });
  $('chat-reconcile').addEventListener('click', () => { void reconcileChat(false); });
  $('chat-confirm-stopped').addEventListener('click', () => { void reconcileChat(true); });
  $('task-search').addEventListener('input', renderTasks);
  document.querySelectorAll('[data-tab]').forEach((button) => button.addEventListener('click', () => setTab(button.dataset.tab)));
  $('run-task').addEventListener('click', () => { void runTask(false); });
  $('cancel-task').addEventListener('click', () => { void cancelTask(); });
  async function reconcileTask(confirmed) {
    if (state.busy || !state.selectedId) return;
    if (confirmed && !window.confirm('请先在 CowAgent 原版确认此任务已结束。确认后将解除占位，且保留已有产物。你已核对完成吗？')) return;
    state.busy = true;
    try { await post(taskURL() + '/reconcile', { confirmed_stopped: confirmed }); showError('task-action-error'); await loadState(); await loadDetail(); }
    catch (error) { showError('task-action-error', error.message); }
    finally { state.busy = false; if (state.task) await loadDetail(); }
  }
  $('reconcile-task').addEventListener('click', () => { void reconcileTask(false); });
  $('confirm-stopped').addEventListener('click', () => { void reconcileTask(true); });
  $('continue-form').addEventListener('submit', (event) => { event.preventDefault(); void runTask(true); });
  $('continue-message').addEventListener('input', () => { state.runRequestId = null; });
  $('create-form').addEventListener('input', () => { state.createRequestId = null; });
  $('create-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    const title = $('task-title').value.trim(); const prompt = $('task-prompt').value.trim();
    if (!title || !prompt) { showError('create-error', '请填写任务标题与说明。'); return; }
    const button = $('submit-create'); if (button.disabled) return; button.disabled = true; button.textContent = '正在创建…'; showError('create-error');
    const payload = { title, prompt, kind: $('task-kind').value, domain: $('task-domain').value, request_id: state.createRequestId || (state.createRequestId = requestId()) };
    try {
      const result = await post('/api/tasks', payload); const task = result.task || result;
      if (task.id === undefined || task.id === null) throw new Error('创建响应缺少任务 id。');
      state.createRequestId = null; $('task-dialog').close(); $('create-form').reset(); toast('草稿已创建，点击运行后才会开始。');
      location.hash = 'work'; setView('work');
      await loadState().catch((error) => showError('global-error', `草稿已创建，列表同步暂未成功：${error.message}`));
      await selectTask(task.id);
    } catch (error) { showError('create-error', `创建失败：${error.message}。重试会复用本次 request_id。`); }
    finally { button.disabled = false; button.textContent = '创建草稿'; }
  });
  $('new-document').addEventListener('click', () => { showError('document-error'); $('document-dialog').showModal(); $('document-path').focus(); });
  $('document-form').addEventListener('submit', (event) => {
    event.preventDefault(); const path = $('document-path').value.trim();
    if (!validRelativePath(path) || !isMarkdown(path)) { showError('document-error', '请输入有效的相对路径，例如 learning/index.md；路径应以 .md 结尾。'); return; }
    if (!canLeaveEditor('library')) return;
    ++state.fileToken; mountEditor('library', { path, content: '', revision: null, dirty: true, saving: false });
    $('document-dialog').close(); $('document-form').reset(); $('library-editor').querySelector('textarea').focus();
  });
  window.addEventListener('beforeunload', (event) => { if (Object.values(editors).some((editor) => editor?.dirty) || $('chat-message').value.trim() || $('continue-message').value.trim() || $('task-title').value.trim() || $('task-prompt').value.trim()) { event.preventDefault(); event.returnValue = ''; } });
  setView(location.hash.slice(1) || 'chat');
  void poll();
  window.setInterval(() => { void poll(); }, 3000);
})();
