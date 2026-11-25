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

function makeBackupId() {
  const stamp = new Date().toISOString().replace(/[-:T.Z]/g, '').slice(0, 14);
  const rand = crypto.randomBytes(6).toString('hex');
  return `bk_${stamp}_${rand}`;
}

function clientIp(req) {
  return sanitizeHeader(req.headers['x-real-ip'] || req.socket.remoteAddress || 'unknown', 64);
}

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

    return sendJson(res, 404, { error: 'NOT_FOUND', message: 'Endpoint not found' });
  } catch (err) {
    console.error('Unhandled request error:', err);
    return sendJson(res, 500, { error: 'INTERNAL_ERROR', message: 'Server error' });
  }
});

server.listen(PORT, HOST, () => {
  console.log(`pa-cloud-backup v2 (multi-account) listening on http://${HOST}:${PORT} (retention=${RETENTION}, dir=${DATA_DIR})`);
});
