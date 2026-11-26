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
import zlib from 'node:zlib';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const QRCode = require('./qr/index.js');
const QRErrorCorrectLevel = require('./qr/QRErrorCorrectLevel.js');

const FIXED_ILINK_BASE_URL = 'https://ilinkai.weixin.qq.com';
const FIXED_CDN_BASE_URL = 'https://novac2c.cdn.weixin.qq.com/c2c';
const ILINK_BOT_TYPE = '3';
const ILINK_APP_ID = 'bot';
const ILINK_CHANNEL_VERSION = '2.4.10';
const ILINK_CLIENT_VERSION = (2 << 16) | (4 << 8) | 10; // 132106
const STALE_TOKEN_ERRCODE = -14;
const DEFAULT_LONG_POLL_MS = 35_000;
const MAX_WEIXIN_FILE_BYTES = 15 * 1024 * 1024;
const UPLOAD_MEDIA_TYPE = { IMAGE: 1, VIDEO: 2, FILE: 3 };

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

function encryptAesEcb(plaintext, key) {
  const cipher = crypto.createCipheriv('aes-128-ecb', key, null);
  return Buffer.concat([cipher.update(plaintext), cipher.final()]);
}

function decryptAesEcb(ciphertext, key) {
  const decipher = crypto.createDecipheriv('aes-128-ecb', key, null);
  return Buffer.concat([decipher.update(ciphertext), decipher.final()]);
}

function aesEcbPaddedSize(plaintextSize) {
  return Math.ceil((plaintextSize + 1) / 16) * 16;
}

function parseAesKey(aesKeyBase64) {
  const decoded = Buffer.from(String(aesKeyBase64 || '').trim(), 'base64');
  if (decoded.length === 16) return decoded;
  if (decoded.length === 32 && /^[0-9a-fA-F]{32}$/.test(decoded.toString('ascii'))) {
    return Buffer.from(decoded.toString('ascii'), 'hex');
  }
  throw new Error(`Invalid WeChat CDN aes_key length=${decoded.length}`);
}

function guessMimeFromName(fileName) {
  const ext = path.extname(String(fileName || '')).toLowerCase();
  const map = {
    '.txt': 'text/plain; charset=utf-8',
    '.md': 'text/markdown; charset=utf-8',
    '.csv': 'text/csv; charset=utf-8',
    '.json': 'application/json; charset=utf-8',
    '.pdf': 'application/pdf',
    '.docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
    '.xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
    '.pptx': 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
    '.png': 'image/png',
    '.jpg': 'image/jpeg',
    '.jpeg': 'image/jpeg',
    '.webp': 'image/webp',
    '.gif': 'image/gif',
    '.zip': 'application/zip',
    '.mp4': 'video/mp4',
  };
  return map[ext] || 'application/octet-stream';
}

function formatBytes(n) {
  if (!n || n < 1024) return `${n || 0} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  return `${(n / 1024 / 1024).toFixed(2)} MB`;
}

function decodeXmlEntities(s) {
  return String(s || '')
    .replace(/&amp;/g, '&')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&#(\d+);/g, (_, d) => String.fromCodePoint(Number(d)))
    .replace(/&#x([0-9a-fA-F]+);/g, (_, h) => String.fromCodePoint(parseInt(h, 16)));
}

/** Pure-Node ZIP entry reader (supports stored + deflate, zero external deps). */
function readZipEntries(buf) {
  const entries = new Map();
  let eocd = -1;
  const minPos = Math.max(0, buf.length - 65557);
  for (let i = buf.length - 22; i >= minPos; i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) {
      eocd = i;
      break;
    }
  }
  if (eocd < 0) return entries;
  const cdSize = buf.readUInt32LE(eocd + 12);
  const cdOffset = buf.readUInt32LE(eocd + 16);
  let pos = cdOffset;
  const cdEnd = Math.min(buf.length, cdOffset + cdSize);
  while (pos + 46 <= cdEnd && buf.readUInt32LE(pos) === 0x02014b50) {
    const method = buf.readUInt16LE(pos + 10);
    const compSize = buf.readUInt32LE(pos + 20);
    const nameLen = buf.readUInt16LE(pos + 28);
    const extraLen = buf.readUInt16LE(pos + 30);
    const commentLen = buf.readUInt16LE(pos + 32);
    const localOffset = buf.readUInt32LE(pos + 42);
    const name = buf.subarray(pos + 46, pos + 46 + nameLen).toString('utf8');
    pos += 46 + nameLen + extraLen + commentLen;
    if (localOffset + 30 > buf.length || buf.readUInt32LE(localOffset) !== 0x04034b50) continue;
    const lNameLen = buf.readUInt16LE(localOffset + 26);
    const lExtraLen = buf.readUInt16LE(localOffset + 28);
    const dataStart = localOffset + 30 + lNameLen + lExtraLen;
    const dataEnd = dataStart + compSize;
    if (dataEnd > buf.length) continue;
    const raw = buf.subarray(dataStart, dataEnd);
    try {
      if (method === 0) entries.set(name, raw);
      else if (method === 8) entries.set(name, zlib.inflateRawSync(raw));
    } catch {
      // skip corrupt entry
    }
  }
  return entries;
}

function extractPdfText(buf) {
  const chunks = [];
  const rawLatin = buf.toString('latin1');
  const streamRe = /stream\r?\n([\s\S]*?)\r?\nendstream/g;
  let m;
  const collectFromOps = (str) => {
    const tj = /\(([^()\\]*(?:\\.[^()\\]*)*)\)\s*Tj/g;
    let t;
    while ((t = tj.exec(str)) !== null) {
      const clean = t[1].replace(/\\([nrtbf()\\])/g, (_, c) => ({ n: '\n', r: '\r', t: '\t' }[c] || c));
      if (clean.trim()) chunks.push(clean);
    }
    const arrRe = /\[([^\]]+)\]\s*TJ/g;
    let a;
    while ((a = arrRe.exec(str)) !== null) {
      const parts = [];
      const litRe = /\(([^()\\]*(?:\\.[^()\\]*)*)\)/g;
      let l;
      while ((l = litRe.exec(a[1])) !== null) {
        parts.push(l[1].replace(/\\([nrtbf()\\])/g, (_, c) => ({ n: '\n', r: '\r', t: '\t' }[c] || c)));
      }
      if (parts.length) chunks.push(parts.join(''));
    }
  };
  while ((m = streamRe.exec(rawLatin)) !== null && chunks.length < 4000) {
    const startIdx = m.index + m[0].indexOf('\n') + 1;
    const endIdx = m.index + m[0].lastIndexOf('endstream');
    const slice = buf.subarray(startIdx, endIdx);
    let content = '';
    try {
      content = zlib.inflateSync(slice).toString('utf8');
    } catch {
      content = slice.toString('latin1');
    }
    collectFromOps(content);
  }
  const text = chunks.join(' ').replace(/\s+/g, ' ').trim();
  // Filter out binary/garbled PDF glyph soup
  const readableChars = (text.match(/[\u4e00-\u9fa5A-Za-z0-9]/g) || []).length;
  if (text.length < 20 || readableChars / Math.max(1, text.length) < 0.35) {
    return '';
  }
  return text.slice(0, 14_000);
}

export function extractTextFromBuffer(fileName, buf) {
  const ext = path.extname(String(fileName || '')).toLowerCase();
  const textExts = new Set([
    '.txt', '.md', '.markdown', '.csv', '.tsv', '.json', '.xml', '.yaml', '.yml',
    '.py', '.js', '.mjs', '.cjs', '.ts', '.tsx', '.jsx', '.kt', '.java', '.c', '.cpp', '.h',
    '.go', '.rs', '.sql', '.sh', '.bat', '.ps1', '.html', '.htm', '.css', '.log', '.ini', '.conf', '.env',
  ]);
  if (textExts.has(ext)) {
    const str = buf.toString('utf8').replace(/^\uFEFF/, '');
    if (!str.includes('\u0000')) {
      return { text: str.slice(0, 14_000), note: '' };
    }
  }
  if (ext === '.docx') {
    const entries = readZipEntries(buf);
    const docXml = entries.get('word/document.xml')?.toString('utf8') || '';
    if (docXml) {
      const text = decodeXmlEntities(
        docXml
          .replace(/<w:tab\b[^>]*\/>/g, '\t')
          .replace(/<w:br\b[^>]*\/>/g, '\n')
          .replace(/<\/w:p>/g, '\n')
          .replace(/<\/w:tr>/g, '\n')
          .replace(/<\/w:tc>/g, ' | ')
          .replace(/<[^>]+>/g, ''),
      ).replace(/\n{3,}/g, '\n\n').trim();
      if (text) return { text: text.slice(0, 14_000), note: '' };
    }
    return { text: '', note: 'DOCX 文件已保存，但未能解析出正文文本' };
  }
  if (ext === '.xlsx') {
    const entries = readZipEntries(buf);
    const sharedXml = entries.get('xl/sharedStrings.xml')?.toString('utf8') || '';
    const shared = [];
    const siRe = /<si\b[^>]*>([\s\S]*?)<\/si>/g;
    let sm;
    while ((sm = siRe.exec(sharedXml)) !== null) {
      shared.push(decodeXmlEntities(sm[1].replace(/<[^>]+>/g, '')));
    }
    const rows = [];
    const sheetNames = [...entries.keys()].filter((k) => /^xl\/worksheets\/sheet\d+\.xml$/.test(k)).sort();
    for (const sName of sheetNames.slice(0, 5)) {
      const xml = entries.get(sName)?.toString('utf8') || '';
      const rowRe = /<row\b[^>]*>([\s\S]*?)<\/row>/g;
      let rm;
      while ((rm = rowRe.exec(xml)) !== null && rows.length < 300) {
        const cells = [];
        const cRe = /<c\b([^>]*)>([\s\S]*?)<\/c>/g;
        let cm;
        while ((cm = cRe.exec(rm[1])) !== null) {
          const isShared = /\bt="s"/.test(cm[1]);
          const vMatch = cm[2].match(/<v>([\s\S]*?)<\/v>/) || cm[2].match(/<t[^>]*>([\s\S]*?)<\/t>/);
          if (!vMatch) continue;
          const val = isShared ? (shared[Number(vMatch[1])] ?? '') : decodeXmlEntities(vMatch[1]);
          if (val !== '') cells.push(val);
        }
        if (cells.length) rows.push(cells.join(' | '));
      }
    }
    const text = rows.join('\n').trim();
    return text ? { text: text.slice(0, 14_000), note: '' } : { text: '', note: 'XLSX 表格已保存，未提取到文本单元格' };
  }
  if (ext === '.pptx') {
    const entries = readZipEntries(buf);
    const slides = [...entries.keys()].filter((k) => /^ppt\/slides\/slide\d+\.xml$/.test(k)).sort((a, b) => {
      const na = Number(a.match(/\d+/)?.[0] || 0);
      const nb = Number(b.match(/\d+/)?.[0] || 0);
      return na - nb;
    });
    const out = [];
    for (let i = 0; i < slides.length && i < 40; i++) {
      const xml = entries.get(slides[i])?.toString('utf8') || '';
      const txt = decodeXmlEntities(xml.replace(/<\/a:p>/g, '\n').replace(/<[^>]+>/g, '')).replace(/\n{2,}/g, '\n').trim();
      if (txt) out.push(`[第${i + 1}页]\n${txt}`);
    }
    const text = out.join('\n\n').trim();
    return text ? { text: text.slice(0, 14_000), note: '' } : { text: '', note: 'PPTX 已保存，未提取到文字' };
  }
  if (ext === '.pdf') {
    const text = extractPdfText(buf);
    if (text) return { text, note: '' };
    return { text: '', note: 'PDF 已保存（扫描件或特殊字体编码，云端暂未提取出纯文本；可发「/电脑 帮我解析刚传的 PDF」交由电脑深度处理）' };
  }
  if (['.png', '.jpg', '.jpeg', '.webp', '.gif'].includes(ext)) {
    return { text: '', note: '图片已完整解密并同步到手机「助理文件夹」' };
  }
  // Fallback: check if small buffer is valid UTF-8 text
  if (buf.length <= 256 * 1024 && !buf.includes(0)) {
    const str = buf.toString('utf8');
    if (str.trim().length > 0 && !/[\uFFFD]{3,}/.test(str)) {
      return { text: str.slice(0, 14_000), note: '' };
    }
  }
  return { text: '', note: '二进制文件已完整解密并同步到手机「助理文件夹」' };
}

async function downloadCdnMedia(media, hexAesKeyOverride = '') {
  const fullUrl = String(media?.full_url || '').trim();
  const encParam = String(media?.encrypt_query_param || '').trim();
  if (!fullUrl && !encParam) {
    throw new Error('缺少微信 CDN 下载参数');
  }
  const url = fullUrl || `${FIXED_CDN_BASE_URL}/download?encrypted_query_param=${encodeURIComponent(encParam)}`;
  const ac = new AbortController();
  const timer = setTimeout(() => ac.abort(), 30_000);
  let encrypted;
  try {
    const res = await fetch(url, { signal: ac.signal });
    if (!res.ok) throw new Error(`CDN HTTP ${res.status}`);
    const arr = await res.arrayBuffer();
    if (arr.byteLength > MAX_WEIXIN_FILE_BYTES + 1024) {
      throw new Error('文件超过 15 MB 上限');
    }
    encrypted = Buffer.from(arr);
  } finally {
    clearTimeout(timer);
  }
  if (hexAesKeyOverride && /^[0-9a-fA-F]{32}$/.test(hexAesKeyOverride)) {
    return decryptAesEcb(encrypted, Buffer.from(hexAesKeyOverride, 'hex'));
  }
  if (media?.aes_key) {
    const key = parseAesKey(media.aes_key);
    return decryptAesEcb(encrypted, key);
  }
  return encrypted;
}

function extractInboundParts(msg) {
  const items = Array.isArray(msg?.item_list) ? msg.item_list : [];
  const textParts = [];
  const mediaItems = [];
  for (const item of items) {
    if (!item || typeof item !== 'object') continue;
    if (item.type === 1 && item.text_item?.text) {
      textParts.push(String(item.text_item.text).trim());
    } else if (item.type === 3 && item.voice_item?.text) {
      textParts.push(String(item.voice_item.text).trim());
    } else if (item.type === 4 && item.file_item) {
      mediaItems.push({
        kind: 'file',
        fileName: String(item.file_item.file_name || `wechat_file_${Date.now()}.bin`).trim(),
        media: item.file_item.media || null,
        aesKeyHex: '',
      });
    } else if (item.type === 2 && item.image_item) {
      mediaItems.push({
        kind: 'image',
        fileName: `wechat_image_${new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19)}.jpg`,
        media: item.image_item.media || null,
        aesKeyHex: String(item.image_item.aeskey || '').trim(),
      });
    } else if (item.type === 5 && item.video_item) {
      mediaItems.push({
        kind: 'video',
        fileName: `wechat_video_${new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19)}.mp4`,
        media: item.video_item.media || null,
        aesKeyHex: '',
      });
    }
  }
  return { text: textParts.filter(Boolean).join('\n').trim(), mediaItems };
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
    listAssistantFiles,
    readAssistantFileById,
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
      attachmentsFile: path.join(dir, 'attachments.json'),
    };
  }

  function loadAttachments(userId) {
    const { attachmentsFile } = weixinDir(userId);
    const data = readJsonOrDefault(attachmentsFile, { items: [] });
    return Array.isArray(data.items) ? data.items : [];
  }

  function appendAttachment(userId, att) {
    const list = loadAttachments(userId);
    const next = [att, ...list.filter((x) => x.fileId !== att.fileId)].slice(0, 5);
    const { attachmentsFile } = weixinDir(userId);
    writeJsonAtomic(attachmentsFile, { items: next });
    return next;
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

  async function uploadBufferToWeixinCdn(account, toUserId, buf, mediaType) {
    if (!buf || buf.length === 0) throw new Error('文件内容为空');
    if (buf.length > MAX_WEIXIN_FILE_BYTES) throw new Error('文件超过 15 MB 上限');
    const rawsize = buf.length;
    const rawfilemd5 = crypto.createHash('md5').update(buf).digest('hex');
    const filesize = aesEcbPaddedSize(rawsize);
    const filekey = crypto.randomBytes(16).toString('hex');
    const aeskey = crypto.randomBytes(16);
    const aeskeyHex = aeskey.toString('hex');

    const uploadResp = await ilinkPost(
      account.baseUrl || FIXED_ILINK_BASE_URL,
      'ilink/bot/getuploadurl',
      {
        filekey,
        media_type: mediaType,
        to_user_id: toUserId,
        rawsize,
        rawfilemd5,
        filesize,
        no_need_thumb: true,
        aeskey: aeskeyHex,
        base_info: buildBaseInfo(),
      },
      account.botToken,
      20_000,
    );
    const uploadFullUrl = String(uploadResp?.upload_full_url || '').trim();
    const uploadParam = String(uploadResp?.upload_param || '').trim();
    if (!uploadFullUrl && !uploadParam) {
      throw new Error(`获取微信上传地址失败：${JSON.stringify(uploadResp).slice(0, 160)}`);
    }
    const cdnUrl = uploadFullUrl || `${FIXED_CDN_BASE_URL}/upload?encrypted_query_param=${encodeURIComponent(uploadParam)}&filekey=${encodeURIComponent(filekey)}`;
    const ciphertext = encryptAesEcb(buf, aeskey);
    let downloadParam = '';
    let lastErr = null;
    for (let attempt = 1; attempt <= 3; attempt++) {
      const ac = new AbortController();
      const timer = setTimeout(() => ac.abort(), 30_000);
      try {
        const res = await fetch(cdnUrl, {
          method: 'POST',
          headers: { 'Content-Type': 'application/octet-stream' },
          body: new Uint8Array(ciphertext),
          signal: ac.signal,
        });
        if (res.status !== 200) {
          const msg = res.headers.get('x-error-message') || (await res.text().catch(() => `HTTP ${res.status}`));
          throw new Error(`CDN upload ${res.status}: ${msg.slice(0, 120)}`);
        }
        downloadParam = res.headers.get('x-encrypted-param') || '';
        if (!downloadParam) throw new Error('CDN 未返回 x-encrypted-param');
        break;
      } catch (err) {
        lastErr = err;
        if (attempt >= 3) throw err;
      } finally {
        clearTimeout(timer);
      }
    }
    if (!downloadParam) throw lastErr || new Error('微信 CDN 上传失败');
    return {
      filekey,
      downloadEncryptedQueryParam: downloadParam,
      aeskeyHex,
      fileSize: rawsize,
      fileSizeCiphertext: filesize,
    };
  }

  async function sendFileOrImage(account, toUserId, fileName, buf, contextToken, caption = '') {
    const ext = path.extname(String(fileName || '')).toLowerCase();
    const isImage = ['.png', '.jpg', '.jpeg', '.webp', '.gif'].includes(ext);
    const mediaType = isImage ? UPLOAD_MEDIA_TYPE.IMAGE : UPLOAD_MEDIA_TYPE.FILE;
    const uploaded = await uploadBufferToWeixinCdn(account, toUserId, buf, mediaType);
    if (caption && String(caption).trim()) {
      await sendText(account, toUserId, caption, contextToken);
    }
    const mediaItem = isImage
      ? {
          type: 2,
          image_item: {
            media: {
              encrypt_query_param: uploaded.downloadEncryptedQueryParam,
              aes_key: Buffer.from(uploaded.aeskeyHex).toString('base64'),
              encrypt_type: 1,
            },
            mid_size: uploaded.fileSizeCiphertext,
          },
        }
      : {
          type: 4,
          file_item: {
            media: {
              encrypt_query_param: uploaded.downloadEncryptedQueryParam,
              aes_key: Buffer.from(uploaded.aeskeyHex).toString('base64'),
              encrypt_type: 1,
            },
            file_name: String(fileName || 'file.bin'),
            len: String(uploaded.fileSize),
          },
        };
    const req = {
      msg: {
        from_user_id: '',
        to_user_id: toUserId,
        client_id: `pa-wx-file-${Date.now()}-${crypto.randomBytes(4).toString('hex')}`,
        message_type: 2,
        message_state: 2,
        item_list: [mediaItem],
        ...(contextToken ? { context_token: contextToken } : {}),
      },
      base_info: buildBaseInfo(),
    };
    const resp = await ilinkPost(account.baseUrl || FIXED_ILINK_BASE_URL, 'ilink/bot/sendmessage', req, account.botToken, 15_000);
    if (resp && resp.ret && resp.ret !== 0) {
      throw new Error(`sendFile ret=${resp.ret} ${resp.errmsg || ''}`);
    }
  }

  async function callUserLlm(account, userId, userText, extraSystem = '') {
    const endpoint = String(account.llmEndpoint || '').trim().replace(/\/+$/, '');
    const model = String(account.llmModel || '').trim();
    const apiKey = String(account.llmApiKey || '').trim();
    if (!endpoint || !model || !apiKey) return null;

    const device = loadWorkbenchDevice(userId);
    const pcStatus = device && device.online
      ? `电脑「${device.host}」在线（引擎：${device.codingRunner}），用户可发「/电脑 具体需求」遥控执行。`
      : '电脑当前离线（但可排队等待开机自动执行）。';
    const recent = loadMessages(userId).slice(-12);
    const history = recent.map((m) => ({
      role: m.direction === 'in' ? 'user' : 'assistant',
      content: String(m.text || '').slice(0, 1200),
    }));
    // Inject the most recent received WeChat attachment (within 60 min) so user can send a file then ask about it directly.
    const attachments = loadAttachments(userId);
    const latestAtt = attachments[0];
    let attachmentCtx = '';
    if (latestAtt && (Date.now() - Number(latestAtt.receivedAtMs || 0) < 60 * 60_000)) {
      const bodyPart = latestAtt.extractedText
        ? `\n正文内容（节选）：\n${String(latestAtt.extractedText).slice(0, 10_000)}`
        : `\n说明：${latestAtt.note || '非纯文本文件，已保存在手机助理文件夹'}`;
      attachmentCtx = `\n\n【用户最近在微信发送的附件】\n文件名：${latestAtt.name}（${formatBytes(latestAtt.size)}，已同步至手机助理文件夹）${bodyPart}`;
    }

    const systemPrompt =
      `你是用户的专属个人助理，正通过腾讯官方 OpenClaw 微信 ClawBot 24×7 通道与用户对话。当前北京时间：${new Date().toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' })}。\n` +
      `【本机电脑协同状态】${pcStatus}\n` +
      `【本通道已打通的真实能力（请准确自信告知，切勿声称不支持发文件）】\n` +
      `1. 原生双向文件收发：用户可直接在微信聊天窗发文件/图片（DOCX/XLSX/PPTX/文本PDF/TXT/MD/CSV/JSON/代码/图片，≤15MB），网关已自动 AES 解密提取正文并同步至手机「助理文件夹」，你可直接基于下方注入的附件正文回答、总结、改写或纠错。\n` +
      `2. 微信快捷指令：/文件列表（查云端文件）、/发文件 <文件名或序号>（把云端文件直接以微信文件卡片发给用户）、/生成文件 <文件名> <需求>（直接生成文档并以微信文件卡片发回）、/存文件 <文件名> <内容>（存入手机助理文件夹）、/电脑 <需求>（远程派发给用户电脑执行并自动把结果发回微信）、/状态。\n` +
      `【微信回复排版要求】\n` +
      `- 自然干练、结论先行，适合微信聊天气泡小屏快速扫读：多用短段落与「•」要点，避免使用在微信纯文本中会错位的复杂宽 Markdown 表格或多余外层代码块。\n` +
      `- 严守事实边界：未读取到的用户隐私或外部实时信息坦诚说明，绝不编造。` +
      attachmentCtx +
      (extraSystem ? `\n\n${extraSystem}` : '');

    const ac = new AbortController();
    const t = setTimeout(() => ac.abort(), 45_000);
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
    const { text, mediaItems } = extractInboundParts(msg);
    if (!text && mediaItems.length === 0) return;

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

    // 0. Download, decrypt, parse, and save any inbound WeChat files/images first!
    const receivedAttachments = [];
    for (const mi of mediaItems) {
      if (!mi.media) continue;
      try {
        const buf = await downloadCdnMedia(mi.media, mi.aesKeyHex);
        const mime = guessMimeFromName(mi.fileName);
        const savedRec = await saveAssistantFileFromWeixin(
          userId,
          mi.fileName,
          buf,
          mime,
          '来自微信 ClawBot 文件',
        );
        const parsed = extractTextFromBuffer(savedRec.name, buf);
        const att = {
          fileId: savedRec.id,
          name: savedRec.name,
          mime,
          size: buf.length,
          kind: mi.kind,
          extractedText: parsed.text,
          note: parsed.note,
          receivedAtMs: Date.now(),
          createdAt: new Date().toISOString(),
        };
        await withLock(async () => appendAttachment(userId, att));
        receivedAttachments.push(att);
      } catch (err) {
        console.error(`[weixin] inbound media download failed user=${userId}:`, err?.message || err);
        receivedAttachments.push({
          fileId: '',
          name: mi.fileName,
          size: 0,
          kind: mi.kind,
          extractedText: '',
          note: `下载或解密失败：${String(err?.message || err).slice(0, 80)}`,
          error: true,
        });
      }
    }

    const inboundSummary = [
      ...receivedAttachments.map((a) => `[发送文件：${a.name}${a.size ? ` (${formatBytes(a.size)})` : ''}]`),
      text,
    ].filter(Boolean).join('\n');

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
        text: inboundSummary.slice(0, 4000),
        createdAt: new Date().toISOString(),
        contextToken,
      });
    });

    // If user sent file(s) without accompanying text, acknowledge receipt + parsed preview right away!
    if (receivedAttachments.length > 0 && !text) {
      const lines = receivedAttachments.map((a) => {
        if (a.error) return `• ${a.name}：${a.note}`;
        const parseDesc = a.extractedText
          ? `已提取正文（${a.extractedText.length} 字）`
          : (a.note || '已完整保存');
        return `• ${a.name}（${formatBytes(a.size)}）：${parseDesc}，已同步至手机「助理文件夹」`;
      });
      await replyAndRecord(
        `已收到你的文件：\n${lines.join('\n')}\n\n现在直接告诉我你的需求即可（如“总结这份文档要点”、“整理成表格”、“帮我改写”或“/电脑 进一步处理”）。`,
      );
      return;
    }

    // 1. Built-in commands (always available even without ECS LLM key)
    if (/^\/?(帮助|help|菜单)$/i.test(text)) {
      await replyAndRecord(
        '个人助理 · 微信 ClawBot 24×7 在线\n' +
        '• 直接发文字或文件：支持直接发 DOCX/XLSX/PPTX/PDF/TXT/MD/CSV/代码/图片（自动解密解析并同步到手机助理文件夹）\n' +
        '• /文件列表：查看云端「助理文件夹」里的文件\n' +
        '• /发文件 <文件名或序号>：直接把云端文件以微信文件卡片发给你\n' +
        '• /生成文件 <文件名> <需求>：AI 生成文件并直接发到微信\n' +
        '• /电脑 <需求>：派发任务给你的电脑执行，完成后自动发回微信\n' +
        '• /存文件 <文件名> <内容>：保存到手机「助理文件夹」并发回文件\n' +
        '• /状态：查看电脑在线状态与云端文件数',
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
      await replyAndRecord(`当前状态：\n• ${pcLine}\n• 云端「助理文件夹」文件：${fileCount} 个（发 /文件列表 查看，/发文件 序号 直接发回微信）\n• ${llmLine}`);
      return;
    }

    if (/^\/?(文件列表|文件|files)$/i.test(text)) {
      const files = typeof listAssistantFiles === 'function' ? listAssistantFiles(userId) : [];
      if (!files.length) {
        await replyAndRecord('云端「助理文件夹」目前为空。你可以直接在这里发文件给我，或在电脑工作台点「↗ 传文件到手机」。');
        return;
      }
      const lines = files.slice(0, 12).map((f, idx) => `${idx + 1}. ${f.name}（${formatBytes(f.size)} · ${f.sourceHost || '云端'}）`);
      await replyAndRecord(`云端「助理文件夹」（共 ${files.length} 个）：\n${lines.join('\n')}\n\n回复「/发文件 1」或「/发文件 文件名」即可直接以微信文件发送给你。`);
      return;
    }

    const sendFileMatch = text.match(/^(?:\/发文件|\/取文件|发文件[：:]?|把文件发我[：:]?)\s*(.+)$/i);
    if (sendFileMatch) {
      const query = sendFileMatch[1].trim();
      const files = typeof listAssistantFiles === 'function' ? listAssistantFiles(userId) : [];
      if (!files.length) {
        await replyAndRecord('云端「助理文件夹」暂无可发送的文件。');
        return;
      }
      let target = null;
      if (/^\d+$/.test(query)) {
        const idx = Number(query) - 1;
        if (idx >= 0 && idx < files.length) target = files[idx];
      }
      if (!target) {
        const qLower = query.toLowerCase();
        target = files.find((f) => f.name.toLowerCase() === qLower) || files.find((f) => f.name.toLowerCase().includes(qLower));
      }
      if (!target) {
        await replyAndRecord(`未找到匹配「${query}」的文件，请发 /文件列表 查看编号或文件名。`);
        return;
      }
      const found = typeof readAssistantFileById === 'function' ? readAssistantFileById(userId, target.id) : null;
      if (!found) {
        await replyAndRecord(`文件「${target.name}」已过期或不存在。`);
        return;
      }
      try {
        const fresh = loadAccount(userId) || account;
        await sendFileOrImage(fresh, fromUserId, found.meta.name, found.buf, contextToken, `正在为你发送文件：${found.meta.name}（${formatBytes(found.buf.length)}）`);
        await withLock(async () => {
          appendMessage(userId, {
            id: `out_file_${Date.now()}`,
            direction: 'out',
            text: `[已发送微信文件：${found.meta.name}]`,
            createdAt: new Date().toISOString(),
          });
        });
      } catch (err) {
        await replyAndRecord(`发送微信文件失败：${String(err?.message || err).slice(0, 140)}`);
      }
      return;
    }

    const genFileMatch = text.match(/^(?:\/生成文件|生成文件[：:]?)\s+(\S+)\s+([\s\S]+)$/i);
    if (genFileMatch) {
      const rawName = genFileMatch[1].trim();
      const requirement = genFileMatch[2].trim();
      const freshAccount = loadAccount(userId) || account;
      const generated = await callUserLlm(
        freshAccount,
        userId,
        `请根据以下需求直接生成文件「${rawName}」的完整纯正文内容（不要附加多余寒暄或外层解释）：\n${requirement}`,
        '你正在生成可直接保存为文件的内容。如果文件是 Markdown/TXT/CSV/JSON/代码，请直接输出完整内容本身。',
      );
      if (!generated) {
        await replyAndRecord('尚未同步 AI 模型密钥，请在手机「设置 → 连接应用 → 微信」点「同步本机模型配置」后再使用 /生成文件。');
        return;
      }
      // Strip single outer markdown code fence if LLM wrapped code/csv/json
      const fenceMatch = generated.trim().match(/^```[a-zA-Z0-9_-]*\r?\n([\s\S]*?)\r?\n```$/);
      const cleanBody = fenceMatch ? fenceMatch[1] : generated.trim();
      const buf = Buffer.from(cleanBody, 'utf8');
      const saved = await saveAssistantFileFromWeixin(userId, rawName, buf, guessMimeFromName(rawName), '微信 ClawBot 生成');
      try {
        await sendFileOrImage(freshAccount, fromUserId, saved.name, buf, contextToken, `已为你生成并保存「${saved.name}」（同步至手机助理文件夹），文件如下：`);
        await withLock(async () => {
          appendMessage(userId, {
            id: `out_gen_${Date.now()}`,
            direction: 'out',
            text: `[已生成并发送文件：${saved.name}]`,
            createdAt: new Date().toISOString(),
          });
        });
      } catch (err) {
        await replyAndRecord(`文件「${saved.name}」已保存到手机助理文件夹，但回传微信文件卡片失败：${String(err?.message || err).slice(0, 120)}`);
      }
      return;
    }

    const pcMatch = text.match(/^(?:\/电脑|\/pc|电脑[：:])\s*([\s\S]+)$/i);
    if (pcMatch) {
      let prompt = pcMatch[1].trim();
      if (!prompt) {
        await replyAndRecord('请填写要派给电脑的具体需求，例如：/电脑 整理桌面项目目录');
        return;
      }
      const title = prompt.split('\n')[0].slice(0, 60);
      const latestAtt = loadAttachments(userId)[0];
      if (latestAtt && (Date.now() - Number(latestAtt.receivedAtMs || 0) < 30 * 60_000)) {
        const excerpt = latestAtt.extractedText ? `\n文件内容节选：\n${latestAtt.extractedText.slice(0, 4000)}` : '';
        prompt += `\n\n[附带最近微信文件：${latestAtt.name}，云端文件ID=${latestAtt.fileId}${excerpt}]`;
      }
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
      const buf = Buffer.from(content, 'utf8');
      const saved = await saveAssistantFileFromWeixin(userId, fileName, buf, guessMimeFromName(fileName), '来自微信 ClawBot');
      const fresh = loadAccount(userId) || account;
      try {
        await sendFileOrImage(fresh, fromUserId, saved.name, buf, contextToken, `已保存到手机「助理文件夹」：${saved.name}，同时发回微信方便直接打开：`);
      } catch {
        await replyAndRecord(`已保存到手机「助理文件夹」：${saved.name}（打开手机「资料 → 助理文件夹」会自动拉取并镜像至 Download/PersonalAssistant）。`);
      }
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
        '• 现在就可直接发文件给我、发 /文件列表 查看文件、/发文件 序号 取回文件，或用 /电脑 <需求> 遥控电脑。',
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

  async function sendManualFile(userId, fileName, buf, caption = '') {
    const acc = loadAccount(userId);
    if (!acc) throw new Error('尚未绑定微信 ClawBot');
    if (!acc.ilinkUserId || !acc.lastContextToken) {
      throw new Error('请先在微信里向个人助理发一条消息以建立会话上下文');
    }
    await sendFileOrImage(acc, acc.ilinkUserId, fileName, buf, acc.lastContextToken, caption);
    await withLock(async () => {
      appendMessage(userId, {
        id: `out_file_${Date.now()}_${crypto.randomBytes(3).toString('hex')}`,
        direction: 'out',
        text: `[已发送文件：${fileName} (${formatBytes(buf.length)})]`,
        createdAt: new Date().toISOString(),
      });
    });
    return { ok: true, fileName, size: buf.length };
  }

  async function disconnect(userId) {
    stopMonitor(userId);
    const acc = loadAccount(userId);
    if (acc) {
      await ilinkPost(acc.baseUrl || FIXED_ILINK_BASE_URL, 'ilink/bot/msg/notifystop', { base_info: buildBaseInfo() }, acc.botToken, 5_000).catch(() => {});
    }
    await withLock(async () => {
      const { accountFile, syncBufFile, messagesFile, attachmentsFile } = weixinDir(userId);
      for (const f of [accountFile, syncBufFile, messagesFile, attachmentsFile]) {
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
    sendManualFile,
    disconnect,
    onTaskCompleted,
  };
}
