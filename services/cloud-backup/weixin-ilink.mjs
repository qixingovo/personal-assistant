/**
 * Official Tencent OpenClaw WeChat iLink (ClawBot) 24x7 Gateway Module.
 *
 * Wire-compatible with `@tencent-weixin/openclaw-weixin` (v2.4.10):
 * - QR Login: POST /ilink/bot/get_bot_qrcode?bot_type=3 & GET /ilink/bot/get_qrcode_status
 * - Inbound:  POST /ilink/bot/getupdates (35s long-poll, cursor persisted per user)
 * - Outbound: POST /ilink/bot/sendmessage (echoing context_token)
 * - Isolated per PA account under <userDir>/weixin/.
 */
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const QRCode = require('./qr/index.js');
const QRErrorCorrectLevel = require('./qr/QRErrorCorrectLevel.js');

const FIXED_ILINK_BASE_URL = 'https://ilinkai.weixin.qq.com';
const ILINK_BOT_TYPE = '3';
const ILINK_APP_ID = 'bot';
const ILINK_CHANNEL_VERSION = '2.4.10';
const ILINK_CLIENT_VERSION = (2 << 16) | (4 << 8) | 10; // 132106
const STALE_TOKEN_ERRCODE = -14;
const DEFAULT_LONG_POLL_MS = 35_000;

function randomWechatUin() {
  const uint32 = crypto.randomBytes(4).readUInt32BE(0);
  return Buffer.from(String(uint32), 'utf8').toString('base64');
}

function buildBaseInfo() {
  return {
    channel_version: ILINK_CHANNEL_VERSION,
    bot_agent: 'OpenClaw',
  };
}

function buildCommonHeaders() {
  return {
    'iLink-App-Id': ILINK_APP_ID,
    'iLink-App-ClientVersion': String(ILINK_CLIENT_VERSION),
  };
}

function buildPostHeaders(token) {
  const h = {
    'Content-Type': 'application/json',
    AuthorizationType: 'ilink_bot_token',
    'X-WECHAT-UIN': randomWechatUin(),
    ...buildCommonHeaders(),
  };
  if (token && String(token).trim()) {
    h.Authorization = `Bearer ${String(token).trim()}`;
  }
  return h;
}

function ensureSlash(u) {
  const clean = String(u || FIXED_ILINK_BASE_URL).trim();
  return clean.endsWith('/') ? clean : `${clean}/`;
}

export function generateQrMatrix(text) {
  const qr = new QRCode(-1, QRErrorCorrectLevel.L);
  qr.addData(String(text || ''));
  qr.make();
  const count = qr.getModuleCount();
  const rows = [];
  for (let r = 0; r < count; r++) {
    let row = '';
    for (let c = 0; c < count; c++) {
      row += qr.isDark(r, c) ? '1' : '0';
    }
    rows.push(row);
  }
  return rows;
}

async function ilinkGet(baseUrl, endpoint, timeoutMs = 15_000) {
  const url = new URL(endpoint, ensureSlash(baseUrl)).toString();
  const ac = new AbortController();
  const timer = setTimeout(() => ac.abort(), timeoutMs);
  try {
    const res = await fetch(url, { method: 'GET', headers: buildCommonHeaders(), signal: ac.signal });
    const raw = await res.text();
    if (!res.ok) throw new Error(`HTTP ${res.status}: ${raw.slice(0, 200)}`);
    return JSON.parse(raw);
  } finally {
    clearTimeout(timer);
  }
}

async function ilinkPost(baseUrl, endpoint, bodyObj, token, timeoutMs = 15_000, externalSignal = null) {
  const url = new URL(endpoint, ensureSlash(baseUrl)).toString();
  const ac = new AbortController();
  const timer = setTimeout(() => ac.abort(), timeoutMs);
  const onExt = () => ac.abort();
  if (externalSignal) {
    if (externalSignal.aborted) ac.abort();
    else externalSignal.addEventListener('abort', onExt, { once: true });
  }
  try {
    const res = await fetch(url, {
      method: 'POST',
      headers: buildPostHeaders(token),
      body: JSON.stringify(bodyObj),
      signal: ac.signal,
    });
    const raw = await res.text();
    if (!res.ok) throw new Error(`HTTP ${res.status}: ${raw.slice(0, 200)}`);
    return JSON.parse(raw);
  } finally {
    clearTimeout(timer);
    if (externalSignal) externalSignal.removeEventListener('abort', onExt);
  }
}

function sleepAbortable(ms, signal) {
  return new Promise((resolve) => {
    if (signal && signal.aborted) return resolve();
    const t = setTimeout(() => {
      if (signal) signal.removeEventListener('abort', onAbort);
      resolve();
    }, ms);
    const onAbort = () => {
      clearTimeout(t);
      resolve();
    };
    if (signal) signal.addEventListener('abort', onAbort, { once: true });
  });
}

function extractInboundText(msg) {
  const items = Array.isArray(msg?.item_list) ? msg.item_list : [];
  const parts = [];
  for (const item of items) {
    if (!item || typeof item !== 'object') continue;
    if (item.type === 1 && item.text_item?.text) {
      parts.push(String(item.text_item.text).trim());
    } else if (item.type === 3 && item.voice_item?.text) {
      parts.push(String(item.voice_item.text).trim());
    } else if (item.type === 4 && item.file_item?.file_name) {
      parts.push(`[收到文件：${item.file_item.file_name}]`);
    } else if (item.type === 2) {
      parts.push('[收到图片]');
    } else if (item.type === 5) {
      parts.push('[收到视频]');
    }
  }
  return parts.filter(Boolean).join('\n').trim();
}

export function createWeixinManager(deps) {
  const {
    usersDir,
    userDirs,
    readJsonOrDefault,
    writeJsonAtomic,
    withLock,
    loadWorkbenchDevice,
    createWorkbenchTaskFromWeixin,
    saveAssistantFileFromWeixin,
    countAssistantFiles,
  } = deps;

  const activeQrSessions = new Map(); // sessionId -> { userId, qrcode, qrcodeUrl, qrMatrix, currentBaseUrl, startedAt }
  const activeMonitors = new Map();   // userId -> { ac: AbortController, running: boolean, lastPollAt: number, lastError: string }
  const taskWeixinWaiters = new Map(); // taskId -> { userId, toUserId, contextToken }

  function weixinDir(userId) {
    const { root } = userDirs(userId);
    const dir = path.join(root, 'weixin');
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    return {
      dir,
      accountFile: path.join(dir, 'account.json'),
      syncBufFile: path.join(dir, 'sync_buf.json'),
      messagesFile: path.join(dir, 'messages.json'),
    };
  }

  function loadAccount(userId) {
    const { accountFile } = weixinDir(userId);
    const data = readJsonOrDefault(accountFile, null);
    if (!data || typeof data !== 'object' || !data.botToken || !data.botId) return null;
    return data;
  }

  function saveAccount(userId, acc) {
    const { accountFile } = weixinDir(userId);
    writeJsonAtomic(accountFile, acc);
  }

  function loadSyncBuf(userId) {
    const { syncBufFile } = weixinDir(userId);
    const data = readJsonOrDefault(syncBufFile, null);
    return typeof data?.buf === 'string' ? data.buf : '';
  }

  function saveSyncBuf(userId, buf) {
    const { syncBufFile } = weixinDir(userId);
    writeJsonAtomic(syncBufFile, { buf: String(buf || ''), updatedAt: new Date().toISOString() });
  }

  function loadMessages(userId) {
    const { messagesFile } = weixinDir(userId);
    const data = readJsonOrDefault(messagesFile, { messages: [] });
    return Array.isArray(data.messages) ? data.messages : [];
  }

  function appendMessage(userId, entry) {
    const list = loadMessages(userId);
    const next = [...list, entry].slice(-60);
    const { messagesFile } = weixinDir(userId);
    writeJsonAtomic(messagesFile, { messages: next });
    return next;
  }

  async function sendText(account, toUserId, text, contextToken) {
    const cleanText = String(text || '').trim().slice(0, 4000);
    if (!cleanText || !toUserId) return;
    const req = {
      msg: {
        from_user_id: '',
        to_user_id: toUserId,
        client_id: `pa-wx-${Date.now()}-${crypto.randomBytes(4).toString('hex')}`,
        message_type: 2, // BOT
        message_state: 2, // FINISH
        item_list: [{ type: 1, text_item: { text: cleanText } }],
        ...(contextToken ? { context_token: contextToken } : {}),
      },
      base_info: buildBaseInfo(),
    };
    const resp = await ilinkPost(account.baseUrl || FIXED_ILINK_BASE_URL, 'ilink/bot/sendmessage', req, account.botToken, 15_000);
    if (resp && resp.ret && resp.ret !== 0) {
      throw new Error(`sendmessage ret=${resp.ret} ${resp.errmsg || ''}`);
    }
  }

  async function callUserLlm(account, userId, userText) {
    const endpoint = String(account.llmEndpoint || '').trim().replace(/\/+$/, '');
    const model = String(account.llmModel || '').trim();
    const apiKey = String(account.llmApiKey || '').trim();
    if (!endpoint || !model || !apiKey) return null;

    const device = loadWorkbenchDevice(userId);
    const pcStatus = device && device.online
      ? `电脑「${device.host}」在线（引擎：${device.codingRunner}），用户如需遥控电脑可发送「/电脑 具体需求」。`
      : '电脑当前离线。';
    const recent = loadMessages(userId).slice(-12);
    const history = recent.map((m) => ({
      role: m.direction === 'in' ? 'user' : 'assistant',
      content: String(m.text || '').slice(0, 1200),
    }));
    const systemPrompt =
      `你是用户的个人助理（通过腾讯官方微信 ClawBot 24×7 通道工作）。当前时间：${new Date().toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' })}。` +
      `${pcStatus} 回答请精简清晰、适合手机微信阅读，不要编造未读取到的隐私信息。`;

    const ac = new AbortController();
    const t = setTimeout(() => ac.abort(), 35_000);
    try {
      const r = await fetch(`${endpoint}/chat/completions`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${apiKey}`,
        },
        body: JSON.stringify({
          model,
          messages: [
            { role: 'system', content: systemPrompt },
            ...history,
            { role: 'user', content: userText },
          ],
          temperature: 0.6,
        }),
        signal: ac.signal,
      });
      if (!r.ok) {
        const errRaw = await r.text().catch(() => '');
        return `模型请求失败（HTTP ${r.status}）：${errRaw.slice(0, 120)}`;
      }
      const data = await r.json();
      const content = data?.choices?.[0]?.message?.content;
      return typeof content === 'string' && content.trim() ? content.trim() : null;
    } catch (err) {
      return `模型响应超时或失败：${String(err?.message || err).slice(0, 100)}`;
    } finally {
      clearTimeout(t);
    }
  }

  async function handleInboundMessage(userId, account, msg) {
    const fromUserId = String(msg?.from_user_id || '').trim();
    const contextToken = String(msg?.context_token || '').trim();
    // Strict owner isolation: only process messages from the WeChat user who scanned the QR code.
    if (!fromUserId || (account.ilinkUserId && fromUserId !== account.ilinkUserId)) {
      return;
    }
    const text = extractInboundText(msg);
    if (!text) return;

    await withLock(async () => {
      const latest = loadAccount(userId);
      if (latest && contextToken) {
        latest.lastContextToken = contextToken;
        latest.lastInboundAt = new Date().toISOString();
        saveAccount(userId, latest);
      }
      appendMessage(userId, {
        id: String(msg.message_id || `in_${Date.now()}`),
        direction: 'in',
        text: text.slice(0, 4000),
        createdAt: new Date().toISOString(),
        contextToken,
      });
    });

    const replyAndRecord = async (replyText) => {
      const fresh = loadAccount(userId) || account;
      await sendText(fresh, fromUserId, replyText, contextToken);
      await withLock(async () => {
        appendMessage(userId, {
          id: `out_${Date.now()}_${crypto.randomBytes(3).toString('hex')}`,
          direction: 'out',
          text: replyText.slice(0, 4000),
          createdAt: new Date().toISOString(),
        });
      });
    };

    // 1. Built-in commands (always available even without ECS LLM key)
    if (/^\/?(帮助|help|菜单)$/i.test(text)) {
      await replyAndRecord(
        '个人助理 · 微信 ClawBot 24×7 在线\n' +
        '• 直接发消息：与个人助理 AI 对话（同步手机模型配置后生效）\n' +
        '• /电脑 <需求>：直接派发任务给你的电脑工作台执行，完成后自动发回微信\n' +
        '• /存文件 <文件名> <内容>：保存到手机「助理文件夹」与 Download/PersonalAssistant\n' +
        '• /状态：查看电脑在线状态与已同步文件数',
      );
      return;
    }

    if (/^\/?(状态|status)$/i.test(text)) {
      const device = loadWorkbenchDevice(userId);
      const fileCount = countAssistantFiles(userId);
      const fresh = loadAccount(userId) || account;
      const pcLine = device && device.online
        ? `电脑工作台：在线（${device.host} · 引擎 ${device.codingRunner}）`
        : `电脑工作台：离线${device?.host ? `（上次 ${device.host}）` : ''}`;
      const llmLine = fresh.llmApiKey ? `AI 对话：已开启（${fresh.llmModel}）` : 'AI 对话：未同步密钥（可在手机「连接应用 → 微信」一键同步）';
      await replyAndRecord(`当前状态：\n• ${pcLine}\n• 手机云端待同步文件：${fileCount} 个\n• ${llmLine}`);
      return;
    }

    const pcMatch = text.match(/^(?:\/电脑|\/pc|电脑[：:])\s*([\s\S]+)$/i);
    if (pcMatch) {
      const prompt = pcMatch[1].trim();
      if (!prompt) {
        await replyAndRecord('请填写要派给电脑的具体需求，例如：/电脑 整理桌面项目目录');
        return;
      }
      const title = prompt.split('\n')[0].slice(0, 60);
      const task = await createWorkbenchTaskFromWeixin(userId, title, prompt);
      taskWeixinWaiters.set(task.id, { userId, toUserId: fromUserId, contextToken });
      const device = loadWorkbenchDevice(userId);
      const hint = device && device.online
        ? `已派发给在线电脑「${device.host}」（${device.codingRunner}）执行，完成后会自动把结果发回微信。`
        : '电脑当前离线，任务已进入云端队列，电脑开机联网后会自动执行并把结果发回微信。';
      await replyAndRecord(`收到电脑任务「${title}」\n${hint}`);
      return;
    }

    const saveMatch = text.match(/^(?:\/存文件|存到手机[：:])\s*([\s\S]+)$/i);
    if (saveMatch) {
      const body = saveMatch[1].trim();
      const firstSpace = body.search(/[\s\n]/);
      let fileName = `wechat_note_${new Date().toISOString().slice(0, 10)}.txt`;
      let content = body;
      if (firstSpace > 0 && /^[\w.\u4e00-\u9fa5-]{1,60}\.[a-zA-Z0-9]{1,8}$/.test(body.slice(0, firstSpace))) {
        fileName = body.slice(0, firstSpace);
        content = body.slice(firstSpace).trim() || '(空)';
      }
      await saveAssistantFileFromWeixin(userId, fileName, Buffer.from(content, 'utf8'), 'text/plain; charset=utf-8', '来自微信 ClawBot');
      await replyAndRecord(`已保存到手机「助理文件夹」：${fileName}（打开手机「资料 → 助理文件夹」会自动拉取并镜像至 Download/PersonalAssistant）。`);
      return;
    }

    // 2. Normal conversation: call user's configured LLM if synced, otherwise save & guide
    const freshAccount = loadAccount(userId) || account;
    const aiReply = await callUserLlm(freshAccount, userId, text);
    if (aiReply) {
      await replyAndRecord(aiReply);
    } else {
      await replyAndRecord(
        '已收到你的消息并同步到个人助理记录。\n' +
        '• 想在微信直接 AI 对话：在手机「设置 → 连接应用 → 微信」点「同步本机模型配置」即可。\n' +
        '• 现在就可直接用：/电脑 <需求> 遥控电脑，或 /存文件 <文件名> <内容> 传到手机。',
      );
    }
  }

  function stopMonitor(userId) {
    const mon = activeMonitors.get(userId);
    if (mon) {
      mon.ac.abort();
      activeMonitors.delete(userId);
    }
  }

  function startMonitor(userId) {
    stopMonitor(userId);
    const acc = loadAccount(userId);
    if (!acc) return;
    const ac = new AbortController();
    const state = { ac, running: true, lastPollAt: Date.now(), lastError: '' };
    activeMonitors.set(userId, state);

    (async () => {
      let buf = loadSyncBuf(userId);
      let timeoutMs = DEFAULT_LONG_POLL_MS;
      let failures = 0;
      const baseUrl = acc.baseUrl || FIXED_ILINK_BASE_URL;
      console.log(`[weixin] monitor started for user=${userId} bot=${acc.botId}`);
      try {
        await ilinkPost(baseUrl, 'ilink/bot/msg/notifystart', { base_info: buildBaseInfo() }, acc.botToken, 10_000).catch(() => {});
        while (!ac.signal.aborted) {
          const currentAcc = loadAccount(userId);
          if (!currentAcc) break;
          try {
            const resp = await ilinkPost(
              currentAcc.baseUrl || FIXED_ILINK_BASE_URL,
              'ilink/bot/getupdates',
              { get_updates_buf: buf, base_info: buildBaseInfo() },
              currentAcc.botToken,
              timeoutMs,
              ac.signal,
            );
            state.lastPollAt = Date.now();
            if (resp?.longpolling_timeout_ms > 0) {
              timeoutMs = Math.min(60_000, Math.max(15_000, Number(resp.longpolling_timeout_ms)));
            }
            const errCode = Number(resp?.errcode || 0);
            const retCode = Number(resp?.ret || 0);
            if (errCode === STALE_TOKEN_ERRCODE || retCode === STALE_TOKEN_ERRCODE) {
              state.lastError = '微信登录凭据已过期，请重新扫码绑定';
              console.warn(`[weixin] stale token (-14) for user=${userId}, pausing 15m`);
              await sleepAbortable(15 * 60_000, ac.signal);
              continue;
            }
            if (retCode !== 0 || errCode !== 0) {
              failures++;
              state.lastError = `getupdates err ret=${retCode} errcode=${errCode} ${resp?.errmsg || ''}`.trim();
              await sleepAbortable(failures >= 3 ? 30_000 : 3_000, ac.signal);
              continue;
            }
            failures = 0;
            state.lastError = '';
            if (typeof resp?.get_updates_buf === 'string' && resp.get_updates_buf.length > 0) {
              buf = resp.get_updates_buf;
              saveSyncBuf(userId, buf);
            }
            const msgs = Array.isArray(resp?.msgs) ? resp.msgs : [];
            for (const m of msgs) {
              try {
                await handleInboundMessage(userId, currentAcc, m);
              } catch (err) {
                console.error(`[weixin] handleInbound error user=${userId}:`, err?.message || err);
              }
            }
          } catch (err) {
            if (ac.signal.aborted) break;
            if (err?.name === 'AbortError') {
              // Normal long-poll timeout
              state.lastPollAt = Date.now();
              continue;
            }
            failures++;
            state.lastError = String(err?.message || err).slice(0, 120);
            await sleepAbortable(failures >= 3 ? 30_000 : 3_000, ac.signal);
          }
        }
      } finally {
        state.running = false;
        if (activeMonitors.get(userId) === state) activeMonitors.delete(userId);
        console.log(`[weixin] monitor stopped for user=${userId}`);
      }
    })();
  }

  function startAllMonitors() {
    if (!fs.existsSync(usersDir)) return;
    for (const userId of fs.readdirSync(usersDir)) {
      if (!/^[a-zA-Z0-9_-]{4,48}$/.test(userId)) continue;
      if (loadAccount(userId)) {
        startMonitor(userId);
      }
    }
  }

  async function onTaskCompleted(userId, task) {
    const waiter = taskWeixinWaiters.get(task.id);
    if (!waiter || waiter.userId !== userId) return;
    taskWeixinWaiters.delete(task.id);
    const acc = loadAccount(userId);
    if (!acc) return;
    const statusLabel = task.status === 'completed' ? '已完成' : task.status === 'cancelled' ? '已取消' : '执行失败';
    const body = task.status === 'completed'
      ? `电脑任务「${task.title}」已完成：\n${String(task.final || '（无输出）').slice(0, 3200)}`
      : `电脑任务「${task.title}」${statusLabel}：${String(task.error || '请在桌面工作台查看详情').slice(0, 800)}`;
    try {
      await sendText(acc, waiter.toUserId, body, waiter.contextToken);
      await withLock(async () => {
        appendMessage(userId, {
          id: `out_task_${task.id}`,
          direction: 'out',
          text: body.slice(0, 4000),
          createdAt: new Date().toISOString(),
        });
      });
    } catch (err) {
      console.error(`[weixin] failed to push task result to weixin:`, err?.message || err);
    }
  }

  async function startQrLogin(userId) {
    // Purge stale QR sessions (> 6 min)
    const now = Date.now();
    for (const [sid, s] of activeQrSessions) {
      if (now - s.startedAt > 6 * 60_000) activeQrSessions.delete(sid);
    }
    const existing = loadAccount(userId);
    const localTokenList = existing?.botToken ? [existing.botToken] : [];
    const resp = await ilinkPost(
      FIXED_ILINK_BASE_URL,
      `ilink/bot/get_bot_qrcode?bot_type=${ILINK_BOT_TYPE}`,
      { local_token_list: localTokenList },
      '',
      15_000,
    );
    if (!resp?.qrcode || !resp?.qrcode_img_content) {
      throw new Error(`微信未返回有效二维码：${JSON.stringify(resp).slice(0, 160)}`);
    }
    const sessionId = `wxqr_${crypto.randomBytes(8).toString('hex')}`;
    const qrMatrix = generateQrMatrix(resp.qrcode_img_content);
    activeQrSessions.set(sessionId, {
      userId,
      qrcode: resp.qrcode,
      qrcodeUrl: resp.qrcode_img_content,
      qrMatrix,
      currentBaseUrl: FIXED_ILINK_BASE_URL,
      startedAt: Date.now(),
    });
    return {
      sessionId,
      qrcodeUrl: resp.qrcode_img_content,
      qrMatrix,
      message: '请使用手机微信扫描二维码并确认绑定个人助理 ClawBot',
    };
  }

  async function pollQrLogin(userId, sessionId, verifyCode = '') {
    const sess = activeQrSessions.get(sessionId);
    if (!sess || sess.userId !== userId) {
      return { status: 'expired', connected: false, message: '二维码会话已失效，请重新生成' };
    }
    if (Date.now() - sess.startedAt > 5 * 60_000) {
      activeQrSessions.delete(sessionId);
      return { status: 'expired', connected: false, message: '二维码已过期，请重新生成' };
    }
    let endpoint = `ilink/bot/get_qrcode_status?qrcode=${encodeURIComponent(sess.qrcode)}`;
    if (verifyCode && String(verifyCode).trim()) {
      endpoint += `&verify_code=${encodeURIComponent(String(verifyCode).trim())}`;
    }
    let resp;
    try {
      // Short 4s poll per UI request so HTTP clients stay responsive without hanging
      resp = await ilinkGet(sess.currentBaseUrl, endpoint, 6_000);
    } catch (err) {
      if (err?.name === 'AbortError') {
        return { status: 'wait', connected: false, message: '等待微信扫码…' };
      }
      return { status: 'wait', connected: false, message: '等待微信扫码…' };
    }

    const st = String(resp?.status || 'wait');
    if (st === 'scaned_but_redirect' && resp.redirect_host) {
      sess.currentBaseUrl = `https://${resp.redirect_host}`;
      return { status: 'scaned', connected: false, message: '已扫码，请在手机微信上点击确认…' };
    }
    if (st === 'scaned') {
      return { status: 'scaned', connected: false, message: '已扫码，请在手机微信上点击确认…' };
    }
    if (st === 'need_verifycode') {
      return { status: 'need_verifycode', connected: false, message: '请输入手机微信页面显示的数字验证码' };
    }
    if (st === 'verify_code_blocked') {
      activeQrSessions.delete(sessionId);
      return { status: 'verify_code_blocked', connected: false, message: '验证码错误次数过多，请重新生成二维码' };
    }
    if (st === 'expired') {
      activeQrSessions.delete(sessionId);
      return { status: 'expired', connected: false, message: '二维码已过期，请重新生成' };
    }
    if (st === 'binded_redirect') {
      activeQrSessions.delete(sessionId);
      const existing = loadAccount(userId);
      if (existing) startMonitor(userId);
      return {
        status: 'confirmed',
        connected: Boolean(existing),
        alreadyConnected: true,
        botId: existing?.botId || '',
        message: '此微信已完成绑定，无需重复扫码。',
      };
    }
    if (st === 'confirmed') {
      activeQrSessions.delete(sessionId);
      if (!resp.bot_token || !resp.ilink_bot_id) {
        return { status: 'expired', connected: false, message: '微信确认成功但未返回有效凭据，请重试' };
      }
      const prev = loadAccount(userId);
      const nextAcc = {
        botToken: resp.bot_token,
        botId: resp.ilink_bot_id,
        ilinkUserId: resp.ilink_user_id || '',
        baseUrl: resp.baseurl || FIXED_ILINK_BASE_URL,
        connectedAt: new Date().toISOString(),
        llmEndpoint: prev?.llmEndpoint || '',
        llmModel: prev?.llmModel || '',
        llmApiKey: prev?.llmApiKey || '',
        lastContextToken: prev?.lastContextToken || '',
        lastInboundAt: prev?.lastInboundAt || '',
      };
      await withLock(async () => saveAccount(userId, nextAcc));
      startMonitor(userId);
      return {
        status: 'confirmed',
        connected: true,
        botId: nextAcc.botId,
        ilinkUserId: nextAcc.ilinkUserId,
        message: '微信 ClawBot 已成功绑定！现在可以在微信里直接和个人助理对话了。',
      };
    }
    return { status: 'wait', connected: false, message: '等待微信扫码…' };
  }

  function getStatus(userId) {
    const acc = loadAccount(userId);
    if (!acc) {
      return {
        connected: false,
        online: false,
        botId: '',
        ilinkUserId: '',
        llmConfigured: false,
        llmModel: '',
        connectedAt: '',
        lastError: '',
        recentMessages: [],
      };
    }
    const mon = activeMonitors.get(userId);
    const msgs = loadMessages(userId);
    return {
      connected: true,
      online: Boolean(mon && mon.running),
      botId: acc.botId,
      ilinkUserId: acc.ilinkUserId || '',
      llmConfigured: Boolean(acc.llmApiKey && acc.llmEndpoint && acc.llmModel),
      llmModel: acc.llmModel || '',
      connectedAt: acc.connectedAt || '',
      lastError: mon?.lastError || '',
      recentMessages: msgs.slice(-20).map((m) => ({
        id: m.id,
        direction: m.direction,
        text: m.text,
        createdAt: m.createdAt,
      })),
    };
  }

  async function saveLlmConfig(userId, { endpoint, model, apiKey }) {
    const acc = loadAccount(userId);
    if (!acc) throw new Error('尚未绑定微信 ClawBot，请先扫码绑定');
    const cleanEp = String(endpoint || '').trim().replace(/\/+$/, '');
    const cleanModel = String(model || '').trim();
    const cleanKey = String(apiKey || '').trim();
    if (!cleanEp || !cleanModel || !cleanKey) throw new Error('模型地址、模型名称和 API Key 不能为空');
    await withLock(async () => {
      const fresh = loadAccount(userId) || acc;
      fresh.llmEndpoint = cleanEp;
      fresh.llmModel = cleanModel;
      fresh.llmApiKey = cleanKey;
      saveAccount(userId, fresh);
    });
    return { ok: true, llmConfigured: true, llmModel: cleanModel };
  }

  async function sendManualMessage(userId, text) {
    const acc = loadAccount(userId);
    if (!acc) throw new Error('尚未绑定微信 ClawBot');
    if (!acc.ilinkUserId || !acc.lastContextToken) {
      throw new Error('请先在微信里向个人助理发一条消息以建立会话上下文');
    }
    await sendText(acc, acc.ilinkUserId, text, acc.lastContextToken);
    await withLock(async () => {
      appendMessage(userId, {
        id: `out_${Date.now()}_${crypto.randomBytes(3).toString('hex')}`,
        direction: 'out',
        text: String(text).slice(0, 4000),
        createdAt: new Date().toISOString(),
      });
    });
    return { ok: true };
  }

  async function disconnect(userId) {
    stopMonitor(userId);
    const acc = loadAccount(userId);
    if (acc) {
      await ilinkPost(acc.baseUrl || FIXED_ILINK_BASE_URL, 'ilink/bot/msg/notifystop', { base_info: buildBaseInfo() }, acc.botToken, 5_000).catch(() => {});
    }
    await withLock(async () => {
      const { accountFile, syncBufFile, messagesFile } = weixinDir(userId);
      for (const f of [accountFile, syncBufFile, messagesFile]) {
        try { fs.unlinkSync(f); } catch {}
      }
    });
    return { ok: true };
  }

  return {
    startAllMonitors,
    startQrLogin,
    pollQrLogin,
    getStatus,
    saveLlmConfig,
    sendManualMessage,
    disconnect,
    onTaskCompleted,
  };
}
