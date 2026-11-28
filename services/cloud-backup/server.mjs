#!/usr/bin/env node
/**
 * Isolated, zero-dependency HTTPS multi-account encrypted cloud backup service
 * for Personal Assistant (R2 / CR-028 / CR-029).
 *
 * Security model:
 * - Zero-knowledge split-key auth: Android client derives an authVerifier (sent over HTTPS)
 *   and a separate backupSecret (NEVER leaves the device).
 * - Server hashes authVerifier again with per-user scrypt salt; never sees user password or vault key.
 * - On register/login, server auto-issues a random per-device Bearer token (stored hashed via SHA-256).
 * - Every account gets isolated storage: /var/lib/pa-cloud-backup/users/<userId>/{index.json,blobs/}
 *   with independent 10-snapshot retention.
 * - Only client-side AES-256-GCM encrypted `.pabak` blobs (magic "PABK\x01") are accepted.
 */
import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { createWeixinManager } from './weixin-ilink.mjs';

const HOST = process.env.PA_BACKUP_HOST || '127.0.0.1';
const PORT = Number.parseInt(process.env.PA_BACKUP_PORT || '3018', 10);
const DATA_DIR = path.resolve(process.env.PA_BACKUP_DATA_DIR || '/var/lib/pa-cloud-backup');
const LEGACY_TOKEN = (process.env.PA_BACKUP_TOKEN || '').trim();
const RETENTION = Math.max(1, Math.min(50, Number.parseInt(process.env.PA_BACKUP_RETENTION || '10', 10)));
const MAX_UPLOAD_BYTES = Math.max(1024 * 1024, Number.parseInt(process.env.PA_BACKUP_MAX_BYTES || String(10 * 1024 * 1024), 10));
const MAX_ACCOUNTS = Math.max(1, Number.parseInt(process.env.PA_BACKUP_MAX_ACCOUNTS || '50', 10));
const MAX_SESSIONS_PER_USER = 10;

const LEGACY_TOKEN_BUF = LEGACY_TOKEN.length >= 24 ? Buffer.from(LEGACY_TOKEN, 'utf8') : null;
const MAGIC = Buffer.from([0x50, 0x41, 0x42, 0x4b, 0x01]); // "PABK" + version 1
const USERS_FILE = path.join(DATA_DIR, 'users.json');
const SESSIONS_FILE = path.join(DATA_DIR, 'sessions.json');
const USERS_DIR = path.join(DATA_DIR, 'users');

const USERNAME_RE = /^[a-zA-Z0-9._@-]{3,40}$/;
const VERIFIER_RE = /^[a-zA-Z0-9_=-]{24,128}$/;
const ID_RE = /^[a-zA-Z0-9_-]{8,64}$/;
const USER_ID_RE = /^[a-zA-Z0-9_-]{4,48}$/;
const SHA256_RE = /^[0-9a-f]{64}$/;

fs.mkdirSync(USERS_DIR, { recursive: true, mode: 0o700 });

// In-memory brute-force limiter for auth endpoints (per IP + username, 15 min window).
const authFailures = new Map();
function checkAuthRateLimit(key) {
  const now = Date.now();
  const windowMs = 15 * 60 * 1000;
  const entry = authFailures.get(key);
  if (!entry || now - entry.firstAt > windowMs) return true;
  return entry.count < 12;
}
function recordAuthFailure(key) {
  const now = Date.now();
  const windowMs = 15 * 60 * 1000;
  const entry = authFailures.get(key);
  if (!entry || now - entry.firstAt > windowMs) {
    authFailures.set(key, { count: 1, firstAt: now });
  } else {
    entry.count += 1;
  }
}
function clearAuthFailures(key) {
  authFailures.delete(key);
}

let writeLock = Promise.resolve();
function withLock(fn) {
  const next = writeLock.then(fn, fn);
  writeLock = next.catch(() => {});
  return next;
}

function sendJson(res, status, payload) {
  const body = Buffer.from(JSON.stringify(payload), 'utf8');
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': body.length,
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
  });
  res.end(body);
}

function sanitizeHeader(value, maxLen = 80) {
  if (typeof value !== 'string') return '';
  return value.replace(/[\r\n\t\x00-\x1f\x7f]/g, ' ').trim().slice(0, maxLen);
}

function parseNonNegInt(value) {
  const n = Number.parseInt(String(value ?? ''), 10);
  return Number.isFinite(n) && n >= 0 ? n : 0;
}

function sha256Hex(input) {
  return crypto.createHash('sha256').update(input).digest('hex');
}

function writeJsonAtomic(filePath, obj) {
  const payload = JSON.stringify(obj, null, 2) + '\n';
  const tmp = `${filePath}.tmp-${process.pid}-${Date.now()}-${crypto.randomBytes(3).toString('hex')}`;
  const fd = fs.openSync(tmp, 'w', 0o600);
  try {
    fs.writeFileSync(fd, payload, 'utf8');
    fs.fsyncSync(fd);
  } finally {
    fs.closeSync(fd);
  }
  fs.renameSync(tmp, filePath);
}

function readJsonOrDefault(filePath, fallback) {
  if (!fs.existsSync(filePath)) return fallback;
  try {
    return JSON.parse(fs.readFileSync(filePath, 'utf8'));
  } catch (err) {
    console.error(`Failed to read ${filePath}:`, err.message);
    return fallback;
  }
}

function loadUsers() {
  const data = readJsonOrDefault(USERS_FILE, { schemaVersion: 1, users: [] });
  return Array.isArray(data.users) ? data.users : [];
}

function saveUsers(users) {
  writeJsonAtomic(USERS_FILE, { schemaVersion: 1, users });
}

function loadSessions() {
  const data = readJsonOrDefault(SESSIONS_FILE, { schemaVersion: 1, sessions: [] });
  return Array.isArray(data.sessions) ? data.sessions : [];
}

function saveSessions(sessions) {
  writeJsonAtomic(SESSIONS_FILE, { schemaVersion: 1, sessions });
}

function hashVerifier(verifier, saltHex) {
  return crypto.scryptSync(verifier, Buffer.from(saltHex, 'hex'), 32).toString('hex');
}

function verifySecret(verifier, saltHex, expectedHashHex) {
  const actual = Buffer.from(hashVerifier(verifier, saltHex), 'hex');
  const expected = Buffer.from(expectedHashHex, 'hex');
  if (actual.length !== expected.length) return false;
  return crypto.timingSafeEqual(actual, expected);
}

function issueSessionLocked(user, deviceLabel) {
  const rawToken = `pat_${crypto.randomBytes(32).toString('hex')}`;
  const tokenHash = sha256Hex(rawToken);
  const existing = loadSessions();
  const userSessions = existing.filter((s) => s.userId === user.id);
  const otherSessions = existing.filter((s) => s.userId !== user.id);
  const entry = {
    tokenHash,
    userId: user.id,
    username: user.username,
    deviceLabel: sanitizeHeader(deviceLabel, 64),
    createdAt: new Date().toISOString(),
  };
  const keptForUser = [entry, ...userSessions].slice(0, MAX_SESSIONS_PER_USER);
  saveSessions([...keptForUser, ...otherSessions]);
  return rawToken;
}

function extractBearer(req) {
  const header = req.headers['authorization'];
  if (typeof header !== 'string' || !header.startsWith('Bearer ')) return '';
  return header.slice(7).trim();
}

function authenticate(req) {
  const token = extractBearer(req);
  if (!token) return null;

  // 1. Account session token
  const tokenHash = sha256Hex(token);
  const sessions = loadSessions();
  const session = sessions.find((s) => {
    if (typeof s.tokenHash !== 'string' || s.tokenHash.length !== 64) return false;
    return crypto.timingSafeEqual(Buffer.from(s.tokenHash, 'hex'), Buffer.from(tokenHash, 'hex'));
  });
  if (session && USER_ID_RE.test(session.userId)) {
    return { userId: session.userId, username: session.username, tokenHash, isLegacy: false };
  }

  // 2. Backwards-compatible legacy single-token fallback
  if (LEGACY_TOKEN_BUF) {
    const cand = Buffer.from(token, 'utf8');
    if (cand.length === LEGACY_TOKEN_BUF.length && crypto.timingSafeEqual(cand, LEGACY_TOKEN_BUF)) {
      return { userId: 'legacy_admin', username: 'admin', tokenHash: '', isLegacy: true };
    }
  }
  return null;
}

function userDirs(userId) {
  if (!USER_ID_RE.test(userId)) throw new Error('Invalid userId');
  const root = path.resolve(USERS_DIR, userId);
  if (!root.startsWith(USERS_DIR + path.sep)) throw new Error('User path escape');
  const blobs = path.join(root, 'blobs');
  fs.mkdirSync(blobs, { recursive: true, mode: 0o700 });
  return { root, blobs, indexFile: path.join(root, 'index.json') };
}

function loadUserIndex(userId) {
  const { indexFile } = userDirs(userId);
  const data = readJsonOrDefault(indexFile, { schemaVersion: 1, retention: RETENTION, backups: [] });
  if (!Array.isArray(data.backups)) return [];
  return data.backups.filter((item) => item && typeof item.id === 'string' && ID_RE.test(item.id));
}

function saveUserIndexAtomic(userId, backups) {
  const { indexFile } = userDirs(userId);
  writeJsonAtomic(indexFile, { schemaVersion: 1, retention: RETENTION, backups });
}

function userBlobPath(userId, id) {
  if (!ID_RE.test(id)) throw new Error('Invalid backup id');
  const { blobs } = userDirs(userId);
  const resolved = path.resolve(blobs, `${id}.pabak`);
  if (!resolved.startsWith(blobs + path.sep)) throw new Error('Path escape rejected');
  return resolved;
}

function writeUserBlobAtomic(userId, id, buffer) {
  const target = userBlobPath(userId, id);
  const tmp = `${target}.tmp-${process.pid}-${Date.now()}`;
  const fd = fs.openSync(tmp, 'w', 0o600);
  try {
    fs.writeFileSync(fd, buffer);
    fs.fsyncSync(fd);
  } finally {
    fs.closeSync(fd);
  }
  fs.renameSync(tmp, target);
}

function readBodyLimited(req, maxBytes) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let settled = false;
    req.on('data', (chunk) => {
      if (settled) return;
      total += chunk.length;
      if (total > maxBytes) {
        settled = true;
        const err = new Error('PAYLOAD_TOO_LARGE');
        err.code = 'PAYLOAD_TOO_LARGE';
        reject(err);
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (settled) return;
      settled = true;
      resolve(Buffer.concat(chunks, total));
    });
    req.on('error', (err) => {
      if (settled) return;
      settled = true;
      reject(err);
    });
  });
}

async function readJsonBody(req, maxBytes = 16 * 1024) {
  const buf = await readBodyLimited(req, maxBytes);
  return JSON.parse(buf.toString('utf8'));
}

function userWorkbenchDir(userId) {
  const { root } = userDirs(userId);
  const wb = path.join(root, 'workbench');
  const tasks = path.join(wb, 'tasks');
  const files = path.join(wb, 'files');
  const rpc = path.join(wb, 'rpc');
  fs.mkdirSync(tasks, { recursive: true, mode: 0o700 });
  fs.mkdirSync(files, { recursive: true, mode: 0o700 });
  fs.mkdirSync(rpc, { recursive: true, mode: 0o700 });
  return { wb, tasks, files, rpc, filesIndex: path.join(files, 'index.json'), deviceFile: path.join(wb, 'device.json') };
}

const RPC_ID_RE = /^rpc_[a-f0-9]{16}$/;
const rpcWaiters = new Map();

function notifyRpcWaiters(callId, callObj) {
  const set = rpcWaiters.get(callId);
  if (!set || set.size === 0) return;
  for (const fn of Array.from(set)) {
    try {
      fn(callObj);
    } catch {}
  }
}

function waitForRpcUpdate(userId, callId, waitMs, predicate) {
  if (!waitMs || waitMs <= 0) {
    return Promise.resolve(loadRpcCall(userId, callId));
  }
  return new Promise((resolve) => {
    let settled = false;
    let timer = null;
    const finish = (obj) => {
      if (settled) return;
      settled = true;
      if (timer) clearTimeout(timer);
      const set = rpcWaiters.get(callId);
      if (set) {
        set.delete(onUpdate);
        if (set.size === 0) rpcWaiters.delete(callId);
      }
      resolve(obj);
    };
    const onUpdate = (obj) => {
      if (!predicate || predicate(obj)) {
        finish(obj);
      }
    };
    let set = rpcWaiters.get(callId);
    if (!set) {
      set = new Set();
      rpcWaiters.set(callId, set);
    }
    set.add(onUpdate);
    timer = setTimeout(() => {
      finish(loadRpcCall(userId, callId));
    }, Math.min(20_000, Math.max(200, waitMs)));
  });
}

function listRpcCalls(userId) {
  const { rpc } = userWorkbenchDir(userId);
  const out = [];
  for (const name of fs.readdirSync(rpc)) {
    if (!name.endsWith('.json')) continue;
    const item = readJsonOrDefault(path.join(rpc, name), null);
    if (item && typeof item === 'object' && item.id) out.push(item);
  }
  return out.sort((a, b) => String(a.createdAt || '').localeCompare(String(b.createdAt || '')));
}

function loadRpcCall(userId, callId) {
  if (!RPC_ID_RE.test(callId)) return null;
  const { rpc } = userWorkbenchDir(userId);
  return readJsonOrDefault(path.join(rpc, `${callId}.json`), null);
}

function saveRpcCallAtomic(userId, call) {
  const { rpc } = userWorkbenchDir(userId);
  writeJsonAtomic(path.join(rpc, `${call.id}.json`), call);
}

function loadWorkbenchFilesIndex(userId) {
  const { filesIndex } = userWorkbenchDir(userId);
  const data = readJsonOrDefault(filesIndex, { files: [] });
  return Array.isArray(data.files) ? data.files : [];
}

function saveWorkbenchFilesIndexAtomic(userId, list) {
  const { filesIndex } = userWorkbenchDir(userId);
  writeJsonAtomic(filesIndex, { files: list });
}

function sanitizeTransferFileName(raw) {
  let decoded = '';
  try {
    decoded = decodeURIComponent(String(raw || ''));
  } catch {
    decoded = String(raw || '');
  }
  const base = path.basename(decoded.replace(/\\/g, '/')).replace(/[\x00-\x1f\x7f<>:"/\\|?*]/g, '_').trim();
  return (base || 'file.bin').slice(0, 120);
}

function loadWorkbenchDevice(userId) {
  const { deviceFile } = userWorkbenchDir(userId);
  const data = readJsonOrDefault(deviceFile, null);
  if (!data || typeof data !== 'object') return null;
  const ageMs = Date.now() - Date.parse(data.lastSeenAt || 0);
  return {
    host: String(data.host || ''),
    codingRunner: String(data.codingRunner || 'dsh'),
    workspace: String(data.workspace || ''),
    lastSeenAt: String(data.lastSeenAt || ''),
    connectors: data.connectors && typeof data.connectors === 'object' ? data.connectors : null,
    ongoingTasks: Array.isArray(data.ongoingTasks) ? data.ongoingTasks : [],
    recentTraces: Array.isArray(data.recentTraces) ? data.recentTraces : [],
    online: Number.isFinite(ageMs) && ageMs >= 0 && ageMs <= 45_000,
  };
}

function listWorkbenchTasks(userId) {
  const { tasks } = userWorkbenchDir(userId);
  const out = [];
  for (const name of fs.readdirSync(tasks)) {
    if (!name.endsWith('.json')) continue;
    const item = readJsonOrDefault(path.join(tasks, name), null);
    if (item && typeof item === 'object' && item.id) out.push(item);
  }
  return out.sort((a, b) => String(a.createdAt || '').localeCompare(String(b.createdAt || '')));
}

function loadWorkbenchTask(userId, taskId) {
  if (!/^[a-zA-Z0-9_-]{4,80}$/.test(taskId)) return null;
  const { tasks } = userWorkbenchDir(userId);
  return readJsonOrDefault(path.join(tasks, `${taskId}.json`), null);
}

function saveWorkbenchTaskAtomic(userId, task) {
  const { tasks } = userWorkbenchDir(userId);
  writeJsonAtomic(path.join(tasks, `${task.id}.json`), task);
}

function workbenchCardsFile(userId) {
  const { wb } = userWorkbenchDir(userId);
  return path.join(wb, 'cards.json');
}

function loadWorkbenchCards(userId) {
  const arr = readJsonOrDefault(workbenchCardsFile(userId), []);
  return Array.isArray(arr) ? arr.filter((c) => c && typeof c === 'object' && c.id) : [];
}

function saveWorkbenchCardsAtomic(userId, cards) {
  const sorted = (Array.isArray(cards) ? cards : [])
    .slice()
    .sort((a, b) => String(b.updatedAt || '').localeCompare(String(a.updatedAt || '')))
    .slice(0, 40);
  writeJsonAtomic(workbenchCardsFile(userId), sorted);
}

function makeBackupId() {
  const stamp = new Date().toISOString().replace(/[-:T.Z]/g, '').slice(0, 14);
  const rand = crypto.randomBytes(6).toString('hex');
  return `bk_${stamp}_${rand}`;
}

function clientIp(req) {
  return sanitizeHeader(req.headers['x-real-ip'] || req.socket.remoteAddress || 'unknown', 64);
}

const weixinManager = createWeixinManager({
  usersDir: USERS_DIR,
  userDirs,
  readJsonOrDefault,
  writeJsonAtomic,
  withLock,
  loadWorkbenchDevice,
  createWorkbenchTaskFromWeixin: async (userId, title, prompt) => {
    return withLock(async () => {
      const nowIso = new Date().toISOString();
      const created = {
        id: `wb_${crypto.randomBytes(8).toString('hex')}`,
        requestId: `wx_${Date.now()}`,
        title: String(title || '微信任务').slice(0, 200),
        prompt: String(prompt || '').slice(0, 16000),
        kind: 'coding',
        domain: 'projects',
        status: 'queued',
        final: '',
        error: '',
        artifacts: null,
        createdAt: nowIso,
        updatedAt: nowIso,
      };
      saveWorkbenchTaskAtomic(userId, created);
      return created;
    });
  },
  saveAssistantFileFromWeixin: async (userId, name, buf, mime, note) => {
    const fileId = `wf_${crypto.randomBytes(8).toString('hex')}`;
    const cleanName = sanitizeTransferFileName(name);
    const sha = sha256Hex(buf);
    return withLock(async () => {
      const { files } = userWorkbenchDir(userId);
      const existing = loadWorkbenchFilesIndex(userId);
      const target = path.join(files, `${fileId}.bin`);
      const tmp = `${target}.tmp-${process.pid}-${Date.now()}`;
      const fd = fs.openSync(tmp, 'w', 0o600);
      try {
        fs.writeFileSync(fd, buf);
        fs.fsyncSync(fd);
      } finally {
        fs.closeSync(fd);
      }
      fs.renameSync(tmp, target);
      const rec = {
        id: fileId,
        name: cleanName,
        mime: mime || 'text/plain',
        size: buf.length,
        sha256: sha,
        sourceHost: '微信 ClawBot',
        note: note || '',
        createdAt: new Date().toISOString(),
      };
      const updated = [rec, ...existing].slice(0, 30);
      saveWorkbenchFilesIndexAtomic(userId, updated);
      return rec;
    });
  },
  listAssistantFiles: (userId) => loadWorkbenchFilesIndex(userId),
  readAssistantFileById: (userId, fileId) => {
    const list = loadWorkbenchFilesIndex(userId);
    const meta = list.find((f) => f.id === fileId);
    if (!meta) return null;
    const { files } = userWorkbenchDir(userId);
    const binPath = path.join(files, `${fileId}.bin`);
    if (!fs.existsSync(binPath)) return null;
    return { meta, buf: fs.readFileSync(binPath) };
  },
  countAssistantFiles: (userId) => loadWorkbenchFilesIndex(userId).length,
});

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
    const pathname = url.pathname;
    const method = (req.method || 'GET').toUpperCase();

    if (method === 'GET' && pathname === '/v1/health') {
      return sendJson(res, 200, { ok: true, service: 'pa-cloud-backup', version: 2, auth: 'account-split-key', retention: RETENTION });
    }

    // --- Account Authentication Endpoints (CR-029) ---
    if (method === 'POST' && pathname === '/v1/auth/register') {
      let body;
      try {
        body = await readJsonBody(req);
      } catch {
        return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
      }
      const username = typeof body.username === 'string' ? body.username.trim().toLowerCase() : '';
      const authVerifier = typeof body.authVerifier === 'string' ? body.authVerifier.trim() : '';
      const deviceLabel = sanitizeHeader(body.deviceLabel || '', 64);
      const rateKey = `reg:${clientIp(req)}`;
      if (!checkAuthRateLimit(rateKey)) {
        return sendJson(res, 429, { error: 'RATE_LIMITED', message: '操作过于频繁，请 15 分钟后再试' });
      }
      if (!USERNAME_RE.test(username)) {
        recordAuthFailure(rateKey);
        return sendJson(res, 400, { error: 'INVALID_USERNAME', message: '用户名需为 3～40 位字母、数字或 . _ @ -' });
      }
      if (!VERIFIER_RE.test(authVerifier)) {
        recordAuthFailure(rateKey);
        return sendJson(res, 400, { error: 'INVALID_VERIFIER', message: '登录凭证格式无效' });
      }

      const result = await withLock(async () => {
        const users = loadUsers();
        if (users.some((u) => u.username === username)) {
          return { conflict: true };
        }
        if (users.length >= MAX_ACCOUNTS) {
          return { full: true };
        }
        const saltHex = crypto.randomBytes(16).toString('hex');
        const user = {
          id: `u_${crypto.randomBytes(8).toString('hex')}`,
          username,
          salt: saltHex,
          verifierHash: hashVerifier(authVerifier, saltHex),
          createdAt: new Date().toISOString(),
        };
        saveUsers([...users, user]);
        userDirs(user.id);
        const token = issueSessionLocked(user, deviceLabel);
        return { user, token };
      });

      if (result.conflict) {
        return sendJson(res, 409, { error: 'USERNAME_EXISTS', message: '该用户名已注册，请直接登录' });
      }
      if (result.full) {
        return sendJson(res, 403, { error: 'ACCOUNT_LIMIT', message: '服务器账号数量已达上限' });
      }
      clearAuthFailures(rateKey);
      return sendJson(res, 201, {
        ok: true,
        token: result.token,
        user: { id: result.user.id, username: result.user.username, createdAt: result.user.createdAt },
      });
    }

    if (method === 'POST' && pathname === '/v1/auth/login') {
      let body;
      try {
        body = await readJsonBody(req);
      } catch {
        return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
      }
      const username = typeof body.username === 'string' ? body.username.trim().toLowerCase() : '';
      const authVerifier = typeof body.authVerifier === 'string' ? body.authVerifier.trim() : '';
      const deviceLabel = sanitizeHeader(body.deviceLabel || '', 64);
      const rateKey = `login:${clientIp(req)}:${username}`;
      if (!checkAuthRateLimit(rateKey)) {
        return sendJson(res, 429, { error: 'RATE_LIMITED', message: '登录失败次数过多，请 15 分钟后再试' });
      }
      if (!USERNAME_RE.test(username) || !VERIFIER_RE.test(authVerifier)) {
        recordAuthFailure(rateKey);
        return sendJson(res, 401, { error: 'INVALID_CREDENTIALS', message: '用户名或密码错误' });
      }

      const result = await withLock(async () => {
        const users = loadUsers();
        const user = users.find((u) => u.username === username);
        if (!user || !verifySecret(authVerifier, user.salt, user.verifierHash)) {
          return null;
        }
        const token = issueSessionLocked(user, deviceLabel);
        return { user, token };
      });

      if (!result) {
        recordAuthFailure(rateKey);
        return sendJson(res, 401, { error: 'INVALID_CREDENTIALS', message: '用户名或密码错误' });
      }
      clearAuthFailures(rateKey);
      return sendJson(res, 200, {
        ok: true,
        token: result.token,
        user: { id: result.user.id, username: result.user.username, createdAt: result.user.createdAt },
      });
    }

    // --- Authenticated Endpoints ---
    const principal = authenticate(req);
    if (!principal) {
      return sendJson(res, 401, { error: 'UNAUTHORIZED', message: '登录已失效或 Token 无效，请重新登录' });
    }

    if (method === 'GET' && pathname === '/v1/auth/me') {
      return sendJson(res, 200, { ok: true, user: { id: principal.userId, username: principal.username } });
    }

    if (method === 'POST' && pathname === '/v1/auth/logout') {
      if (!principal.isLegacy && principal.tokenHash) {
        await withLock(async () => {
          const sessions = loadSessions().filter((s) => s.tokenHash !== principal.tokenHash);
          saveSessions(sessions);
        });
      }
      return sendJson(res, 200, { ok: true });
    }

    if (method === 'GET' && pathname === '/v1/backups') {
      const backups = await withLock(async () => {
        const current = loadUserIndex(principal.userId);
        return current.filter((item) => {
          try {
            return fs.existsSync(userBlobPath(principal.userId, item.id));
          } catch {
            return false;
          }
        });
      });
      return sendJson(res, 200, { ok: true, username: principal.username, retention: RETENTION, maxBytes: MAX_UPLOAD_BYTES, backups });
    }

    if (method === 'POST' && pathname === '/v1/backups') {
      let body;
      try {
        body = await readBodyLimited(req, MAX_UPLOAD_BYTES);
      } catch (err) {
        if (err && err.code === 'PAYLOAD_TOO_LARGE') {
          return sendJson(res, 413, { error: 'PAYLOAD_TOO_LARGE', message: `Backup exceeds ${MAX_UPLOAD_BYTES} bytes limit` });
        }
        return sendJson(res, 400, { error: 'READ_FAILED', message: 'Failed to read upload body' });
      }
      if (body.length < 54) {
        return sendJson(res, 400, { error: 'INVALID_FORMAT', message: 'Encrypted backup payload is too small' });
      }
      if (!body.subarray(0, MAGIC.length).equals(MAGIC)) {
        return sendJson(res, 400, { error: 'ENCRYPTION_REQUIRED', message: 'Only PABK v1 client-encrypted backups are accepted' });
      }
      const actualSha = sha256Hex(body);
      const expectedSha = sanitizeHeader(req.headers['x-backup-sha256'], 64).toLowerCase();
      if (!SHA256_RE.test(expectedSha) || expectedSha !== actualSha) {
        return sendJson(res, 400, { error: 'SHA256_MISMATCH', message: 'Ciphertext SHA-256 verification failed' });
      }
      const plaintextSha = sanitizeHeader(req.headers['x-plaintext-sha256'], 64).toLowerCase();
      const triggerRaw = sanitizeHeader(req.headers['x-backup-trigger'], 32);
      const trigger = ['manual', 'auto_wifi', 'pre_restore_safety'].includes(triggerRaw) ? triggerRaw : 'manual';

      const entry = {
        id: makeBackupId(),
        createdAt: new Date().toISOString(),
        format: 'pabk-v1-aes256gcm',
        appVersion: sanitizeHeader(req.headers['x-app-version'], 40),
        deviceLabel: sanitizeHeader(req.headers['x-device-label'], 64),
        trigger,
        cipherBytes: body.length,
        cipherSha256: actualSha,
        plaintextSha256: SHA256_RE.test(plaintextSha) ? plaintextSha : '',
        documents: parseNonNegInt(req.headers['x-doc-count']),
        todos: parseNonNegInt(req.headers['x-todo-count']),
        events: parseNonNegInt(req.headers['x-event-count']),
      };

      const result = await withLock(async () => {
        writeUserBlobAtomic(principal.userId, entry.id, body);
        const existing = loadUserIndex(principal.userId).filter((item) => item.id !== entry.id);
        const updated = [entry, ...existing];
        const kept = updated.slice(0, RETENTION);
        const pruned = updated.slice(RETENTION);
        saveUserIndexAtomic(principal.userId, kept);
        for (const old of pruned) {
          try {
            fs.unlinkSync(userBlobPath(principal.userId, old.id));
          } catch {
            // ignore missing old blob
          }
        }
        return { entry, keptCount: kept.length, prunedIds: pruned.map((p) => p.id) };
      });

      return sendJson(res, 201, { ok: true, backup: result.entry, keptCount: result.keptCount, retention: RETENTION, prunedIds: result.prunedIds });
    }

    const itemMatch = pathname.match(/^\/v1\/backups\/([a-zA-Z0-9_-]{8,64})$/);
    if (itemMatch) {
      const id = itemMatch[1];
      if (method === 'GET') {
        const record = await withLock(async () => {
          const entry = loadUserIndex(principal.userId).find((item) => item.id === id);
          if (!entry) return null;
          const file = userBlobPath(principal.userId, id);
          if (!fs.existsSync(file)) return null;
          return { entry, data: fs.readFileSync(file) };
        });
        if (!record) {
          return sendJson(res, 404, { error: 'NOT_FOUND', message: 'Backup snapshot not found' });
        }
        res.writeHead(200, {
          'Content-Type': 'application/octet-stream',
          'Content-Length': record.data.length,
          'X-Backup-Id': record.entry.id,
          'X-Backup-Sha256': record.entry.cipherSha256,
          'Cache-Control': 'no-store',
          'X-Content-Type-Options': 'nosniff',
        });
        res.end(record.data);
        return;
      }

      if (method === 'DELETE') {
        const deleted = await withLock(async () => {
          const existing = loadUserIndex(principal.userId);
          const filtered = existing.filter((item) => item.id !== id);
          if (filtered.length === existing.length) return false;
          saveUserIndexAtomic(principal.userId, filtered);
          try {
            fs.unlinkSync(userBlobPath(principal.userId, id));
          } catch {
            // ignore missing blob
          }
          return true;
        });
        if (!deleted) {
          return sendJson(res, 404, { error: 'NOT_FOUND', message: 'Backup snapshot not found' });
        }
        return sendJson(res, 200, { ok: true, deletedId: id });
      }
    }

    // --- Same-Account Workbench Relay Endpoints (R6.2 / R6.3) ---
    if (method === 'POST' && pathname === '/v1/workbench/heartbeat') {
      let body;
      try {
        body = await readJsonBody(req, 16 * 1024);
      } catch {
        return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
      }
      const record = await withLock(async () => {
        const { deviceFile } = userWorkbenchDir(principal.userId);
        const rec = {
          host: sanitizeHeader(body.host || 'Windows-PC', 80),
          codingRunner: sanitizeHeader(body.coding_runner || body.codingRunner || 'dsh', 32),
          workspace: sanitizeHeader(body.workspace || '', 240),
          connectors: body.connectors && typeof body.connectors === 'object' ? body.connectors : null,
          ongoingTasks: Array.isArray(body.ongoing_tasks) ? body.ongoing_tasks.slice(0, 15) : [],
          recentTraces: Array.isArray(body.recent_traces) ? body.recent_traces.slice(0, 25) : [],
          lastSeenAt: new Date().toISOString(),
        };
        writeJsonAtomic(deviceFile, rec);
        return rec;
      });
      return sendJson(res, 200, { ok: true, device: { ...record, online: true } });
    }

    if (method === 'GET' && pathname === '/v1/workbench/status') {
      const device = await withLock(async () => loadWorkbenchDevice(principal.userId));
      return sendJson(res, 200, {
        ok: true,
        username: principal.username,
        online: Boolean(device && device.online),
        host: device ? device.host : '',
        coding_runner: device ? device.codingRunner : '',
        workspace: device ? device.workspace : '',
        last_seen_at: device ? device.lastSeenAt : '',
        connectors: device ? device.connectors : null,
        rag: device?.connectors?.rag || null,
      });
    }

    if (method === 'GET' && pathname === '/v1/workbench/ongoing') {
      const snap = await withLock(async () => {
        const device = loadWorkbenchDevice(principal.userId);
        const allTasks = listWorkbenchTasks(principal.userId).slice().reverse();
        const activeCloud = allTasks.filter((t) => ['queued', 'running', 'cancelling'].includes(t.status));
        const recentDone = allTasks.filter((t) => !['queued', 'running', 'cancelling'].includes(t.status)).slice(0, 8);
        const cloudTasks = [...activeCloud, ...recentDone].slice(0, 12).map((t) => {
          const evs = Array.isArray(t.events) ? t.events : [];
          const aprs = Array.isArray(t.approvals) ? t.approvals : [];
          const lastEv = evs.length ? evs[evs.length - 1] : null;
          return {
            id: t.id,
            title: t.title,
            kind: t.kind,
            role: t.role || 'implement',
            pipeline: Boolean(t.pipeline),
            status: t.status,
            eventsCount: evs.length,
            latestEvent: lastEv
              ? {
                  type: lastEv.type,
                  tool: lastEv.tool || '',
                  status: lastEv.status || '',
                  content: String(lastEv.content || lastEv.arguments || '').slice(0, 220),
                  createdAt: lastEv.createdAt || '',
                }
              : null,
            pendingApprovals: aprs.filter((a) => a.status === 'pending'),
            updatedAt: t.updatedAt || t.createdAt || '',
          };
        });
        const rpcCalls = listRpcCalls(principal.userId).slice(-20).reverse().map((c) => ({
          id: c.id,
          action: c.action,
          status: c.status,
          ok: Boolean(c.ok),
          summary: String(c.summary || '').slice(0, 220),
          error: String(c.error || '').slice(0, 200),
          approval: c.approval || null,
          updatedAt: c.updatedAt || c.createdAt || '',
        }));
        return {
          ok: true,
          online: Boolean(device && device.online),
          host: device ? device.host : '',
          coding_runner: device ? device.codingRunner : '',
          last_seen_at: device ? device.lastSeenAt : '',
          connectors: device ? device.connectors : null,
          rag: device?.connectors?.rag || null,
          cloud_tasks: cloudTasks,
          desktop_ongoing: Array.isArray(device?.ongoingTasks) ? device.ongoingTasks : [],
          rpc_calls: rpcCalls,
          desktop_traces: Array.isArray(device?.recentTraces) ? device.recentTraces : [],
        };
      });
      return sendJson(res, 200, snap);
    }

    if (method === 'POST' && pathname === '/v1/workbench/tasks') {
      let body;
      try {
        body = await readJsonBody(req, 64 * 1024);
      } catch {
        return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
      }
      const title = String(body.title || '').trim().slice(0, 200);
      const prompt = String(body.prompt || '').trim().slice(0, 16000);
      const kind = String(body.kind || 'coding').trim();
      const domain = String(body.domain || 'projects').trim();
      const requestId = String(body.request_id || '').trim().slice(0, 128);
      const rawRole = String(body.role || 'implement').trim().toLowerCase();
      const role = ['explore', 'plan', 'verification', 'implement'].includes(rawRole) ? rawRole : 'implement';
      const pipeline = Boolean(body.pipeline);
      const rawScopes = Array.isArray(body.scopePaths || body.scope_paths) ? (body.scopePaths || body.scope_paths) : [];
      const scopePaths = rawScopes.map((s) => String(s || '').trim().slice(0, 160)).filter(Boolean).slice(0, 20);
      if (!title || !prompt) {
        return sendJson(res, 400, { error: 'INVALID_TASK', message: '任务标题和需求不能为空' });
      }
      const task = await withLock(async () => {
        const existingList = listWorkbenchTasks(principal.userId);
        if (requestId) {
          const hit = existingList.find((t) => t.requestId === requestId);
          if (hit) return hit;
        }
        // Keep last 40 tasks per account to bound disk usage.
        if (existingList.length >= 40) {
          const { tasks } = userWorkbenchDir(principal.userId);
          for (const old of existingList.slice(0, existingList.length - 39)) {
            if (old.status !== 'queued' && old.status !== 'running') {
              try { fs.unlinkSync(path.join(tasks, `${old.id}.json`)); } catch {}
            }
          }
        }
        const nowIso = new Date().toISOString();
        const created = {
          id: `wb_${crypto.randomBytes(8).toString('hex')}`,
          requestId,
          title,
          prompt,
          kind,
          domain,
          role,
          pipeline,
          scopePaths,
          status: 'queued',
          final: '',
          error: '',
          artifacts: null,
          events: [],
          steers: [],
          approvals: [],
          createdAt: nowIso,
          updatedAt: nowIso,
        };
        saveWorkbenchTaskAtomic(principal.userId, created);
        return created;
      });
      return sendJson(res, 200, { ok: true, id: task.id, task });
    }

    if (method === 'POST' && pathname === '/v1/workbench/claim') {
      const claimed = await withLock(async () => {
        const all = listWorkbenchTasks(principal.userId);
        const nowIso = new Date().toISOString();
        const cancellingIds = all.filter((t) => t.status === 'cancelling').map((t) => t.id);
        const activeControls = [];
        for (const item of all) {
          if (item.status !== 'running') continue;
          const freshSteers = (item.steers || []).filter((s) => !s.deliveredAt);
          const freshApprovals = (item.approvals || []).filter((a) => (a.status === 'approved' || a.status === 'denied') && !a.deliveredAt);
          if (freshSteers.length || freshApprovals.length) {
            freshSteers.forEach((s) => { s.deliveredAt = nowIso; });
            freshApprovals.forEach((a) => { a.deliveredAt = nowIso; });
            saveWorkbenchTaskAtomic(principal.userId, item);
            activeControls.push({
              task_id: item.id,
              steers: freshSteers.map((s) => ({ id: s.id, message: s.message, mode: s.mode })),
              approvals: freshApprovals.map((a) => ({ token_id: a.tokenId, status: a.status })),
            });
          }
        }
        const next = all.find((t) => t.status === 'queued') || null;
        if (next) {
          next.status = 'running';
          next.updatedAt = nowIso;
          saveWorkbenchTaskAtomic(principal.userId, next);
        }

        const allRpcs = listRpcCalls(principal.userId);
        const connectorCalls = [];
        const connectorApprovals = [];
        for (const call of allRpcs) {
          if (call.status === 'queued') {
            call.status = 'running';
            call.updatedAt = nowIso;
            saveRpcCallAtomic(principal.userId, call);
            connectorCalls.push({
              id: call.id,
              action: call.action,
              args: call.args || {},
              source: call.source || 'relay_5g',
            });
          } else if (
            call.status === 'waiting_approval' &&
            call.approval &&
            (call.approval.status === 'approved' || call.approval.status === 'denied') &&
            !call.approval.deliveredAt
          ) {
            call.approval.deliveredAt = nowIso;
            saveRpcCallAtomic(principal.userId, call);
            connectorApprovals.push({
              call_id: call.id,
              token_id: call.approval.tokenId,
              status: call.approval.status,
            });
          }
        }
        return { task: next, cancellingIds, activeControls, connectorCalls, connectorApprovals };
      });
      return sendJson(res, 200, {
        ok: true,
        task: claimed.task,
        cancelling_ids: claimed.cancellingIds,
        active_controls: claimed.activeControls,
        connector_calls: claimed.connectorCalls,
        connector_approvals: claimed.connectorApprovals,
      });
    }

    // --- Controlled Desktop Connectors 5G RPC ---
    if (method === 'POST' && pathname === '/v1/workbench/connectors/invoke') {
      let body;
      try {
        body = await readJsonBody(req, 32 * 1024);
      } catch {
        return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
      }
      const action = sanitizeHeader(body.action || '', 64);
      if (!action) return sendJson(res, 400, { error: 'INVALID_ACTION', message: '缺少连接器动作名' });
      const args = body.args && typeof body.args === 'object' ? body.args : {};
      const waitMs = Math.max(0, Math.min(20_000, parseNonNegInt(body.waitMs ?? 15000)));
      const device = await withLock(async () => loadWorkbenchDevice(principal.userId));
      if (!device || !device.online) {
        return sendJson(res, 200, {
          ok: true,
          call: {
            id: '',
            action,
            status: 'offline',
            ok: false,
            error: '电脑端当前离线，请确认个人助理桌面端在线',
          },
        });
      }
      const call = await withLock(async () => {
        const all = listRpcCalls(principal.userId);
        if (all.length >= 30) {
          const { rpc } = userWorkbenchDir(principal.userId);
          for (const old of all.slice(0, all.length - 29)) {
            if (!['queued', 'running', 'waiting_approval'].includes(old.status)) {
              try { fs.unlinkSync(path.join(rpc, `${old.id}.json`)); } catch {}
            }
          }
        }
        const nowIso = new Date().toISOString();
        const created = {
          id: `rpc_${crypto.randomBytes(8).toString('hex')}`,
          action,
          args,
          source: sanitizeHeader(body.source || 'android', 32) || 'android',
          status: 'queued',
          ok: false,
          summary: '',
          data: null,
          approval: null,
          error: '',
          createdAt: nowIso,
          updatedAt: nowIso,
        };
        saveRpcCallAtomic(principal.userId, created);
        return created;
      });
      const terminalSet = new Set(['completed', 'failed', 'denied', 'disabled', 'blocked', 'timeout', 'waiting_approval']);
      let current = call;
      if (waitMs > 0) {
        current = await waitForRpcUpdate(principal.userId, call.id, waitMs, (c) => c && terminalSet.has(c.status)) || call;
      }
      return sendJson(res, 200, { ok: true, call: current });
    }

    const rpcMatch = pathname.match(/^\/v1\/workbench\/connectors\/calls\/(rpc_[a-f0-9]{16})(?:\/(approve|complete))?$/);
    if (rpcMatch) {
      const callId = rpcMatch[1];
      const subAction = rpcMatch[2] || '';
      if (method === 'GET' && !subAction) {
        const waitMs = Math.max(0, Math.min(20_000, parseNonNegInt(url.searchParams.get('waitMs') || 0)));
        const afterApproval = url.searchParams.get('afterApproval') === '1';
        let current = await withLock(async () => loadRpcCall(principal.userId, callId));
        if (!current) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到连接器调用记录' });
        const terminalSet = afterApproval
          ? new Set(['completed', 'failed', 'denied', 'disabled', 'blocked', 'timeout'])
          : new Set(['completed', 'failed', 'denied', 'disabled', 'blocked', 'timeout', 'waiting_approval']);
        if (waitMs > 0 && !terminalSet.has(current.status)) {
          current = await waitForRpcUpdate(principal.userId, callId, waitMs, (c) => c && terminalSet.has(c.status)) || current;
        }
        return sendJson(res, 200, { ok: true, call: current });
      }
      if (method === 'POST' && subAction === 'approve') {
        let body;
        try {
          body = await readJsonBody(req, 8 * 1024);
        } catch {
          return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
        }
        const decision = String(body.decision || '').trim().toLowerCase();
        if (!['approve', 'deny'].includes(decision)) {
          return sendJson(res, 400, { error: 'INVALID_DECISION', message: '审批决策必须为 approve 或 deny' });
        }
        const updated = await withLock(async () => {
          const cur = loadRpcCall(principal.userId, callId);
          if (!cur) return null;
          if (!cur.approval) cur.approval = { tokenId: sanitizeHeader(body.tokenId || '', 48) };
          cur.approval.status = decision === 'approve' ? 'approved' : 'denied';
          cur.approval.resolvedAt = new Date().toISOString();
          delete cur.approval.deliveredAt;
          cur.updatedAt = cur.approval.resolvedAt;
          saveRpcCallAtomic(principal.userId, cur);
          return cur;
        });
        if (!updated) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到连接器调用记录' });
        notifyRpcWaiters(callId, updated);
        return sendJson(res, 200, { ok: true, call: updated });
      }
      if (method === 'POST' && subAction === 'complete') {
        let body;
        try {
          body = await readJsonBody(req, 2 * 1024 * 1024);
        } catch {
          return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误或超过 2 MB' });
        }
        const updated = await withLock(async () => {
          const cur = loadRpcCall(principal.userId, callId);
          if (!cur) return null;
          const allowed = new Set(['completed', 'failed', 'denied', 'disabled', 'blocked', 'timeout', 'waiting_approval']);
          const nextSt = allowed.has(String(body.status || '')) ? String(body.status) : 'failed';
          cur.status = nextSt;
          cur.ok = Boolean(body.ok);
          cur.summary = String(body.summary || '').slice(0, 1000);
          cur.error = String(body.error || '').slice(0, 500);
          if (body.data !== undefined) cur.data = body.data;
          if (body.approval && typeof body.approval === 'object') {
            cur.approval = { ...body.approval, status: 'pending' };
          }
          cur.updatedAt = new Date().toISOString();
          saveRpcCallAtomic(principal.userId, cur);
          return cur;
        });
        if (!updated) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到连接器调用记录' });
        notifyRpcWaiters(callId, updated);
        return sendJson(res, 200, { ok: true, call: updated });
      }
    }

    const wbApprovalMatch = pathname.match(/^\/v1\/workbench\/tasks\/([a-zA-Z0-9_-]{4,80})\/approvals\/([a-zA-Z0-9_-]{4,80})$/);
    if (wbApprovalMatch && method === 'POST') {
      const taskId = wbApprovalMatch[1];
      const tokenId = wbApprovalMatch[2];
      let body;
      try {
        body = await readJsonBody(req, 8 * 1024);
      } catch {
        return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
      }
      const decision = String(body.decision || '').trim().toLowerCase();
      if (!['approve', 'deny'].includes(decision)) {
        return sendJson(res, 400, { error: 'INVALID_DECISION', message: '审批决策必须为 approve 或 deny' });
      }
      const resData = await withLock(async () => {
        const cur = loadWorkbenchTask(principal.userId, taskId);
        if (!cur) return null;
        cur.approvals = Array.isArray(cur.approvals) ? cur.approvals : [];
        const target = cur.approvals.find((a) => a.tokenId === tokenId);
        if (!target) return { notFoundToken: true };
        if (target.status === 'pending') {
          target.status = decision === 'approve' ? 'approved' : 'denied';
          target.resolvedAt = new Date().toISOString();
          cur.events = Array.isArray(cur.events) ? cur.events : [];
          cur.events.push({
            type: 'approval_resolved',
            tokenId,
            tool: target.tool,
            status: target.status,
            content: `${target.tool} 审批结果：${target.status}`,
            createdAt: target.resolvedAt,
          });
          if (cur.events.length > 120) cur.events = cur.events.slice(-120);
          cur.updatedAt = target.resolvedAt;
          saveWorkbenchTaskAtomic(principal.userId, cur);
        }
        return { task: cur, approval: target };
      });
      if (!resData) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到该云中继任务' });
      if (resData.notFoundToken) return sendJson(res, 404, { error: 'APPROVAL_NOT_FOUND', message: '未找到待审批令牌' });
      return sendJson(res, 200, { ok: true, approval: resData.approval, task: resData.task });
    }

    const wbTaskMatch = pathname.match(/^\/v1\/workbench\/tasks\/([a-zA-Z0-9_-]{4,80})(?:\/(cancel|complete|events|steer|approvals))?$/);
    if (wbTaskMatch) {
      const taskId = wbTaskMatch[1];
      const action = wbTaskMatch[2] || '';
      if (method === 'GET' && !action) {
        const task = await withLock(async () => loadWorkbenchTask(principal.userId, taskId));
        if (!task) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到该云中继任务' });
        return sendJson(res, 200, { ok: true, task, artifacts: task.artifacts || null });
      }
      if (method === 'POST' && action === 'events') {
        let body;
        try {
          body = await readJsonBody(req, 32 * 1024);
        } catch {
          return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
        }
        const task = await withLock(async () => {
          const cur = loadWorkbenchTask(principal.userId, taskId);
          if (!cur) return null;
          cur.events = Array.isArray(cur.events) ? cur.events : [];
          cur.events.push({
            type: sanitizeHeader(body.type || 'state', 32) || 'state',
            tool: sanitizeHeader(body.tool || '', 48),
            status: sanitizeHeader(body.status || '', 24),
            arguments: String(body.arguments || '').slice(0, 600),
            content: String(body.content || '').slice(0, 4000),
            createdAt: String(body.createdAt || new Date().toISOString()),
          });
          if (cur.events.length > 120) cur.events = cur.events.slice(-120);
          cur.updatedAt = new Date().toISOString();
          saveWorkbenchTaskAtomic(principal.userId, cur);
          return cur;
        });
        if (!task) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到该云中继任务' });
        return sendJson(res, 200, { ok: true, count: task.events.length });
      }
      if (method === 'POST' && action === 'steer') {
        let body;
        try {
          body = await readJsonBody(req, 16 * 1024);
        } catch {
          return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
        }
        const message = String(body.message || '').trim().slice(0, 4000);
        const mode = String(body.mode || 'queue').trim().toLowerCase();
        if (!message) return sendJson(res, 400, { error: 'EMPTY_STEER', message: '纠偏指令不能为空' });
        if (!['queue', 'interrupt'].includes(mode)) return sendJson(res, 400, { error: 'INVALID_MODE', message: '纠偏模式必须为 queue 或 interrupt' });
        const result = await withLock(async () => {
          const cur = loadWorkbenchTask(principal.userId, taskId);
          if (!cur) return null;
          if (!['queued', 'running'].includes(cur.status)) return { conflict: true };
          const nowIso = new Date().toISOString();
          const item = { id: `st_${crypto.randomBytes(6).toString('hex')}`, message, mode, createdAt: nowIso };
          cur.steers = Array.isArray(cur.steers) ? cur.steers : [];
          cur.steers.push(item);
          cur.events = Array.isArray(cur.events) ? cur.events : [];
          cur.events.push({ type: 'steer', mode, content: message, createdAt: nowIso });
          if (cur.events.length > 120) cur.events = cur.events.slice(-120);
          cur.updatedAt = nowIso;
          saveWorkbenchTaskAtomic(principal.userId, cur);
          return { task: cur, steer: item };
        });
        if (!result) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到该云中继任务' });
        if (result.conflict) return sendJson(res, 409, { error: 'TASK_NOT_ACTIVE', message: '仅排队或运行中的任务可注入纠偏指令' });
        return sendJson(res, 200, { ok: true, steer: result.steer, task: result.task });
      }
      if (method === 'POST' && action === 'approvals') {
        let body;
        try {
          body = await readJsonBody(req, 16 * 1024);
        } catch {
          return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
        }
        const tokenId = String(body.tokenId || body.token_id || '').trim();
        const tool = sanitizeHeader(body.tool || '', 48);
        if (!tokenId || !tool) return sendJson(res, 400, { error: 'INVALID_APPROVAL', message: '缺少审批令牌编号或工具名' });
        const task = await withLock(async () => {
          const cur = loadWorkbenchTask(principal.userId, taskId);
          if (!cur) return null;
          const nowIso = new Date().toISOString();
          cur.approvals = Array.isArray(cur.approvals) ? cur.approvals : [];
          const existing = cur.approvals.find((a) => a.tokenId === tokenId);
          if (!existing) {
            cur.approvals.push({
              tokenId,
              tool,
              argsSummary: String(body.argsSummary || body.args_summary || '').slice(0, 300),
              reason: String(body.reason || '').slice(0, 300),
              status: 'pending',
              expiresAt: body.expiresAt || body.expires_at || null,
              createdAt: nowIso,
            });
            cur.events = Array.isArray(cur.events) ? cur.events : [];
            cur.events.push({
              type: 'approval_required',
              tokenId,
              tool,
              arguments: String(body.argsSummary || body.args_summary || '').slice(0, 300),
              content: `等待手机/桌面端确认：${tool}（${String(body.reason || '').slice(0, 120)}）`,
              createdAt: nowIso,
            });
            if (cur.events.length > 120) cur.events = cur.events.slice(-120);
            cur.updatedAt = nowIso;
            saveWorkbenchTaskAtomic(principal.userId, cur);
          }
          return cur;
        });
        if (!task) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到该云中继任务' });
        return sendJson(res, 200, { ok: true, approvals: task.approvals });
      }
      if (method === 'POST' && action === 'cancel') {
        const task = await withLock(async () => {
          const cur = loadWorkbenchTask(principal.userId, taskId);
          if (!cur) return null;
          if (cur.status === 'queued') {
            cur.status = 'cancelled';
            cur.error = '用户已取消排队任务';
          } else if (cur.status === 'running') {
            cur.status = 'cancelling';
          }
          cur.updatedAt = new Date().toISOString();
          saveWorkbenchTaskAtomic(principal.userId, cur);
          return cur;
        });
        if (!task) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到该云中继任务' });
        return sendJson(res, 200, { ok: true, task });
      }
      if (method === 'POST' && action === 'complete') {
        let body;
        try {
          body = await readJsonBody(req, 256 * 1024);
        } catch {
          return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误或超过 256 KB' });
        }
        const task = await withLock(async () => {
          const cur = loadWorkbenchTask(principal.userId, taskId);
          if (!cur) return null;
          const nextStatus = ['completed', 'failed', 'cancelled'].includes(String(body.status)) ? String(body.status) : 'completed';
          cur.status = nextStatus;
          cur.final = String(body.final || '').slice(0, 40_000);
          cur.error = String(body.error || '').slice(0, 2000);
          cur.artifacts = body.artifacts && typeof body.artifacts === 'object' ? body.artifacts : null;
          cur.updatedAt = new Date().toISOString();
          saveWorkbenchTaskAtomic(principal.userId, cur);
          return cur;
        });
        if (!task) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到该云中继任务' });
        weixinManager.onTaskCompleted(principal.userId, task).catch(() => {});
        return sendJson(res, 200, { ok: true, task });
      }
    }

    // --- Cross-Device Unified Interactive Cards (A2UI / PA Card Bridge) ---
    if (method === 'GET' && pathname === '/v1/workbench/cards') {
      const cards = await withLock(async () => loadWorkbenchCards(principal.userId));
      return sendJson(res, 200, { ok: true, cards });
    }

    if (method === 'POST' && pathname === '/v1/workbench/cards') {
      let body;
      try {
        body = await readJsonBody(req, 128 * 1024);
      } catch {
        return sendJson(res, 400, { error: 'INVALID_JSON', message: '卡片内容格式错误或超过 128 KB' });
      }
      const id = sanitizeHeader(body.id || '', 80) || `card_${crypto.randomBytes(6).toString('hex')}`;
      const title = String(body.title || '').trim().slice(0, 120);
      const kind = String(body.kind || 'a2ui').trim().toLowerCase();
      if (!title || !['a2ui', 'html'].includes(kind)) {
        return sendJson(res, 400, { error: 'INVALID_CARD', message: '缺少卡片标题或类型不合法' });
      }
      const card = await withLock(async () => {
        const cards = loadWorkbenchCards(principal.userId);
        const existing = cards.find((c) => c.id === id);
        const nowIso = body.updatedAt ? String(body.updatedAt) : new Date().toISOString();
        const nextCard = {
          id,
          title,
          kind,
          spec: body.spec && typeof body.spec === 'object' ? body.spec : (existing?.spec || {}),
          html: typeof body.html === 'string' ? body.html.slice(0, 100_000) : (existing?.html || ''),
          state: body.state && typeof body.state === 'object' ? body.state : (existing?.state || {}),
          source: sanitizeHeader(body.source || 'cloud', 32) || 'cloud',
          pinned: body.pinned !== undefined ? Boolean(body.pinned) : true,
          events: Array.isArray(existing?.events) ? existing.events : [],
          updatedAt: nowIso,
        };
        const rest = cards.filter((c) => c.id !== id);
        rest.unshift(nextCard);
        saveWorkbenchCardsAtomic(principal.userId, rest);
        return nextCard;
      });
      return sendJson(res, 200, { ok: true, card });
    }

    const wbCardMatch = pathname.match(/^\/v1\/workbench\/cards\/([a-zA-Z0-9_-]{3,80})\/(event|delete)$/);
    if (wbCardMatch && method === 'POST') {
      const cardId = wbCardMatch[1];
      const cardAct = wbCardMatch[2];
      if (cardAct === 'delete') {
        const removed = await withLock(async () => {
          const cards = loadWorkbenchCards(principal.userId);
          const next = cards.filter((c) => c.id !== cardId);
          if (next.length === cards.length) return false;
          saveWorkbenchCardsAtomic(principal.userId, next);
          return true;
        });
        if (!removed) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到该交互卡片' });
        return sendJson(res, 200, { ok: true, id: cardId });
      }
      let body;
      try {
        body = await readJsonBody(req, 32 * 1024);
      } catch {
        return sendJson(res, 400, { error: 'INVALID_JSON', message: '卡片事件数据过大或格式错误' });
      }
      const updated = await withLock(async () => {
        const cards = loadWorkbenchCards(principal.userId);
        const target = cards.find((c) => c.id === cardId);
        if (!target) return null;
        const nowIso = new Date().toISOString();
        if (body.state && typeof body.state === 'object') {
          target.state = { ...(target.state || {}), ...body.state };
        }
        target.events = Array.isArray(target.events) ? target.events : [];
        target.events.unshift({
          eventName: sanitizeHeader(body.eventName || body.type || 'emit', 64),
          payload: body.payload && typeof body.payload === 'object' ? body.payload : {},
          source: sanitizeHeader(body.source || 'android', 32),
          at: nowIso,
        });
        if (target.events.length > 20) target.events = target.events.slice(0, 20);
        target.updatedAt = nowIso;
        saveWorkbenchCardsAtomic(principal.userId, cards);
        return target;
      });
      if (!updated) return sendJson(res, 404, { error: 'NOT_FOUND', message: '未找到该交互卡片' });
      return sendJson(res, 200, { ok: true, card: updated });
    }

    // --- Same-Account PC-to-Phone Assistant Folder File Relay (R7.2) ---
    if (method === 'GET' && pathname === '/v1/workbench/files') {
      const files = await withLock(async () => loadWorkbenchFilesIndex(principal.userId));
      return sendJson(res, 200, { ok: true, files });
    }

    if (method === 'POST' && pathname === '/v1/workbench/files') {
      const maxFileBytes = 15 * 1024 * 1024;
      let buf;
      try {
        buf = await readBodyLimited(req, maxFileBytes);
      } catch (err) {
        if (err && err.code === 'PAYLOAD_TOO_LARGE') {
          return sendJson(res, 413, { error: 'PAYLOAD_TOO_LARGE', message: '单个文件最大支持 15 MB' });
        }
        return sendJson(res, 400, { error: 'INVALID_BODY', message: '读取上传文件失败' });
      }
      if (!buf || buf.length === 0) {
        return sendJson(res, 400, { error: 'EMPTY_FILE', message: '文件内容不能为空' });
      }
      const fileName = sanitizeTransferFileName(req.headers['x-file-name'] || 'untitled.bin');
      const mimeType = sanitizeHeader(req.headers['x-file-mime'] || 'application/octet-stream', 100) || 'application/octet-stream';
      const sourceHost = sanitizeHeader(req.headers['x-source-host'] || 'Windows-PC', 80);
      const note = sanitizeHeader(req.headers['x-file-note'] || '', 160);
      const fileId = `wf_${crypto.randomBytes(8).toString('hex')}`;
      const sha = sha256Hex(buf);
      const record = await withLock(async () => {
        const { files } = userWorkbenchDir(principal.userId);
        const existing = loadWorkbenchFilesIndex(principal.userId);
        const target = path.join(files, `${fileId}.bin`);
        const tmp = `${target}.tmp-${process.pid}-${Date.now()}`;
        const fd = fs.openSync(tmp, 'w', 0o600);
        try {
          fs.writeFileSync(fd, buf);
          fs.fsyncSync(fd);
        } finally {
          fs.closeSync(fd);
        }
        fs.renameSync(tmp, target);
        const rec = {
          id: fileId,
          name: fileName,
          mime: mimeType,
          size: buf.length,
          sha256: sha,
          sourceHost,
          note,
          createdAt: new Date().toISOString(),
        };
        const updated = [rec, ...existing];
        const kept = updated.slice(0, 30);
        for (const dropped of updated.slice(30)) {
          try { fs.unlinkSync(path.join(files, `${dropped.id}.bin`)); } catch {}
        }
        saveWorkbenchFilesIndexAtomic(principal.userId, kept);
        return rec;
      });
      return sendJson(res, 200, { ok: true, file: record });
    }

    const wbFileMatch = pathname.match(/^\/v1\/workbench\/files\/(wf_[a-f0-9]{16})$/);
    if (wbFileMatch) {
      const fileId = wbFileMatch[1];
      if (method === 'GET') {
        const found = await withLock(async () => {
          const list = loadWorkbenchFilesIndex(principal.userId);
          const meta = list.find((f) => f.id === fileId);
          if (!meta) return null;
          const { files } = userWorkbenchDir(principal.userId);
          const binPath = path.join(files, `${fileId}.bin`);
          if (!fs.existsSync(binPath)) return null;
          return { meta, buf: fs.readFileSync(binPath) };
        });
        if (!found) return sendJson(res, 404, { error: 'NOT_FOUND', message: '文件不存在或已过期' });
        res.writeHead(200, {
          'Content-Type': found.meta.mime || 'application/octet-stream',
          'Content-Length': found.buf.length,
          'X-File-Name': encodeURIComponent(found.meta.name),
          'X-File-Sha256': found.meta.sha256,
          'Cache-Control': 'no-store',
        });
        res.end(found.buf);
        return;
      }
      if (method === 'DELETE') {
        const removed = await withLock(async () => {
          const list = loadWorkbenchFilesIndex(principal.userId);
          const next = list.filter((f) => f.id !== fileId);
          if (next.length === list.length) return false;
          const { files } = userWorkbenchDir(principal.userId);
          try { fs.unlinkSync(path.join(files, `${fileId}.bin`)); } catch {}
          saveWorkbenchFilesIndexAtomic(principal.userId, next);
          return true;
        });
        if (!removed) return sendJson(res, 404, { error: 'NOT_FOUND', message: '文件不存在' });
        return sendJson(res, 200, { ok: true, id: fileId });
      }
    }

    // --- Official WeChat iLink (OpenClaw ClawBot) 24x7 Gateway Endpoints ---
    if (method === 'GET' && pathname === '/v1/weixin/status') {
      return sendJson(res, 200, { ok: true, ...weixinManager.getStatus(principal.userId) });
    }
    if (method === 'POST' && pathname === '/v1/weixin/login/start') {
      try {
        const resQr = await weixinManager.startQrLogin(principal.userId);
        return sendJson(res, 200, { ok: true, ...resQr });
      } catch (err) {
        return sendJson(res, 502, { error: 'WEIXIN_QR_FAILED', message: String(err?.message || err) });
      }
    }
    if (method === 'POST' && pathname === '/v1/weixin/login/poll') {
      let body;
      try { body = await readJsonBody(req, 8 * 1024); } catch { body = {}; }
      const sessionId = String(body.sessionId || body.session_id || '').trim();
      const verifyCode = String(body.verifyCode || body.verify_code || '').trim();
      const result = await weixinManager.pollQrLogin(principal.userId, sessionId, verifyCode);
      return sendJson(res, 200, { ok: true, ...result });
    }
    if (method === 'POST' && pathname === '/v1/weixin/llm') {
      let body;
      try { body = await readJsonBody(req, 16 * 1024); } catch {
        return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
      }
      try {
        const out = await weixinManager.saveLlmConfig(principal.userId, body || {});
        return sendJson(res, 200, out);
      } catch (err) {
        return sendJson(res, 400, { error: 'WEIXIN_LLM_INVALID', message: String(err?.message || err) });
      }
    }
    if (method === 'POST' && pathname === '/v1/weixin/send') {
      let body;
      try { body = await readJsonBody(req, 16 * 1024); } catch {
        return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
      }
      try {
        const out = await weixinManager.sendManualMessage(principal.userId, String(body?.text || ''));
        return sendJson(res, 200, out);
      } catch (err) {
        return sendJson(res, 400, { error: 'WEIXIN_SEND_FAILED', message: String(err?.message || err) });
      }
    }
    if (method === 'POST' && pathname === '/v1/weixin/send-file') {
      let body;
      try { body = await readJsonBody(req, 16 * 1024); } catch {
        return sendJson(res, 400, { error: 'INVALID_JSON', message: '请求体格式错误' });
      }
      const fileId = String(body?.fileId || body?.file_id || '').trim();
      const caption = String(body?.caption || '').trim().slice(0, 400);
      if (!fileId) return sendJson(res, 400, { error: 'MISSING_FILE_ID', message: '缺少文件编号' });
      const found = await withLock(async () => {
        const list = loadWorkbenchFilesIndex(principal.userId);
        const meta = list.find((f) => f.id === fileId);
        if (!meta) return null;
        const { files } = userWorkbenchDir(principal.userId);
        const binPath = path.join(files, `${fileId}.bin`);
        if (!fs.existsSync(binPath)) return null;
        return { meta, buf: fs.readFileSync(binPath) };
      });
      if (!found) return sendJson(res, 404, { error: 'NOT_FOUND', message: '文件不存在或已过期' });
      try {
        const out = await weixinManager.sendManualFile(principal.userId, found.meta.name, found.buf, caption || `来自电脑端的文件：${found.meta.name}`);
        return sendJson(res, 200, out);
      } catch (err) {
        return sendJson(res, 400, { error: 'WEIXIN_SEND_FILE_FAILED', message: String(err?.message || err) });
      }
    }
    if (method === 'POST' && pathname === '/v1/weixin/disconnect') {
      const out = await weixinManager.disconnect(principal.userId);
      return sendJson(res, 200, out);
    }

    return sendJson(res, 404, { error: 'NOT_FOUND', message: 'Endpoint not found' });
  } catch (err) {
    console.error('Unhandled request error:', err);
    return sendJson(res, 500, { error: 'INTERNAL_ERROR', message: 'Server error' });
  }
});

server.listen(PORT, HOST, () => {
  console.log(`pa-cloud-backup v2 (multi-account + weixin-ilink) listening on http://${HOST}:${PORT} (retention=${RETENTION}, dir=${DATA_DIR})`);
  weixinManager.startAllMonitors();
});
