"""Local hybrid semantic + FTS5 RAG index for Personal Assistant.

Indexes:
1. Explicitly whitelisted desktop folders (via DesktopConnectorManager, honoring all
   sensitive-file / symlink / root boundaries).
2. Personal library Markdown/text notes (`workbench.library`).
3. Non-chat workbench task prompts & final outputs (`workbench.tasks()`).

Retrieval combines SQLite FTS5 BM25 lexical matching with deterministic bilingual
feature-hashed float32 cosine vectors (plus optional OpenAI-compatible dense
embeddings when configured), without requiring external vector database processes.
"""
from __future__ import annotations

import hashlib
import json
import math
import os
import re
import sqlite3
import threading
import time
import uuid
from collections import Counter, deque
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import numpy as np
import requests

try:
    from connectors import (
        SKIP_WALK_DIRS,
        _is_link_or_junction,
        _read_text_best_effort,
        is_sensitive_path,
    )
except ImportError:
    from apps.cowork.connectors import (
        SKIP_WALK_DIRS,
        _is_link_or_junction,
        _read_text_best_effort,
        is_sensitive_path,
    )

VECTOR_DIM = 384
MAX_DOCS_TOTAL = 2000
MAX_FILES_PER_ROOT = 800
MAX_CHUNKS_PER_DOC = 30
TEXT_EXTS = frozenset({
    '.md', '.txt', '.py', '.ts', '.tsx', '.js', '.jsx', '.kt', '.java', '.rs',
    '.json', '.yaml', '.yml', '.toml', '.csv', '.html', '.css', '.sql', '.log',
})
RICH_EXTS = frozenset({'.pdf', '.docx', '.xlsx', '.xlsm'})
SUPPORTED_EXTS = TEXT_EXTS | RICH_EXTS
VALID_SOURCE_TYPES = frozenset({'', 'whitelist', 'library', 'task'})


def _utc_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec='seconds').replace('+00:00', 'Z')


def _atomic_write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f'.{path.name}.{uuid.uuid4().hex}.tmp')
    try:
        with tmp.open('w', encoding='utf-8', newline='\n') as f:
            f.write(text)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    finally:
        tmp.unlink(missing_ok=True)


def _tokenize_bilingual(text: str) -> tuple[list[tuple[str, float]], list[str]]:
    """Return weighted semantic tokens and FTS-friendly token list."""
    src = (text or '').strip().lower()
    if not src:
        return [], []
    weighted: list[tuple[str, float]] = []
    fts_tokens: list[str] = []

    for m in re.finditer(r'[a-z0-9_]{2,}', src):
        tok = m.group(0)
        weighted.append((f'w:{tok}', 1.4))
        fts_tokens.append(tok)
        if len(tok) >= 4:
            padded = f' {tok} '
            for i in range(len(padded) - 2):
                weighted.append((f'c3:{padded[i:i+3]}', 0.45))

    for m in re.finditer(r'[\u4e00-\u9fff]+', src):
        seg = m.group(0)
        n = len(seg)
        if n == 1:
            weighted.append((f'z1:{seg}', 1.0))
            fts_tokens.append(seg)
        else:
            for i in range(n):
                weighted.append((f'z1:{seg[i]}', 0.7))
                if i == 0 or i == n - 1:
                    fts_tokens.append(seg[i])
            for i in range(n - 1):
                bg = seg[i:i + 2]
                weighted.append((f'z2:{bg}', 2.0))
                fts_tokens.append(bg)

    return weighted, fts_tokens


def _hash_feature(token: str) -> tuple[int, float]:
    digest = hashlib.blake2b(token.encode('utf-8'), digest_size=8).digest()
    val = int.from_bytes(digest, 'little', signed=False)
    bucket = val % VECTOR_DIM
    sign = 1.0 if ((val >> 16) & 1) == 0 else -1.0
    return bucket, sign


def _local_embed(text: str) -> np.ndarray:
    weighted, _ = _tokenize_bilingual(text)
    vec = np.zeros(VECTOR_DIM, dtype=np.float32)
    if not weighted:
        return vec
    tf: Counter[str] = Counter()
    weights: dict[str, float] = {}
    for tok, w in weighted:
        tf[tok] += 1
        if tok not in weights or w > weights[tok]:
            weights[tok] = w
    for tok, cnt in tf.items():
        bucket, sign = _hash_feature(tok)
        vec[bucket] += sign * weights[tok] * (1.0 + math.log(cnt))
    norm = float(np.linalg.norm(vec))
    if norm > 1e-8:
        vec /= norm
    return vec


def _chunk_text(title: str, text: str, max_chars: int = 620, overlap: int = 90) -> list[tuple[str, str]]:
    clean = (text or '').replace('\r\n', '\n').strip()
    if not clean:
        return []
    sections: list[tuple[str, str]] = []
    cur_heading = title or '正文'
    cur_lines: list[str] = []
    for line in clean.splitlines():
        hd = re.match(r'^#{1,4}\s+(.+)$', line.strip())
        if hd:
            if cur_lines:
                body = '\n'.join(cur_lines).strip()
                if body:
                    sections.append((cur_heading, body))
                cur_lines = []
            cur_heading = hd.group(1).strip()[:120]
        else:
            cur_lines.append(line)
    if cur_lines:
        body = '\n'.join(cur_lines).strip()
        if body:
            sections.append((cur_heading, body))

    chunks: list[tuple[str, str]] = []
    for heading, sec_body in sections:
        paras = [p.strip() for p in re.split(r'\n{2,}', sec_body) if p.strip()]
        buf = ''
        for para in paras:
            if len(para) > max_chars:
                if buf:
                    chunks.append((heading, buf))
                    buf = ''
                step = max(120, max_chars - overlap)
                start = 0
                while start < len(para):
                    piece = para[start:start + max_chars].strip()
                    if piece:
                        chunks.append((heading, piece))
                    if len(chunks) >= MAX_CHUNKS_PER_DOC:
                        return chunks
                    start += step
                continue
            cand = f'{buf}\n\n{para}' if buf else para
            if len(cand) <= max_chars:
                buf = cand
            else:
                if buf:
                    chunks.append((heading, buf))
                    if len(chunks) >= MAX_CHUNKS_PER_DOC:
                        return chunks
                    tail = buf[-overlap:].strip() if overlap > 0 and len(buf) > overlap else ''
                    buf = f'{tail}\n{para}'.strip() if tail and len(tail) + len(para) + 1 <= max_chars else para
                else:
                    buf = para
        if buf:
            chunks.append((heading, buf))
            if len(chunks) >= MAX_CHUNKS_PER_DOC:
                return chunks
    return chunks


class LocalRagIndex:
    """Hybrid FTS5 + vector semantic RAG over whitelisted PC files, library & tasks."""

    def __init__(self, data_dir: Path, workbench: Any = None, connectors: Any = None) -> None:
        self.data_dir = Path(data_dir)
        self.workbench = workbench
        self.connectors = connectors
        self.db_path = self.data_dir / 'rag-index.sqlite3'
        self.config_path = self.data_dir / 'rag-config.json'

        self._db_lock = threading.Lock()
        self._build_lock = threading.Lock()
        self._indexing = False
        self._last_error = ''
        self._recent_queries: deque[dict[str, Any]] = deque(maxlen=60)
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self._ensure_config()
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.db_path, timeout=15)
        conn.row_factory = sqlite3.Row
        conn.execute('PRAGMA foreign_keys = ON')
        conn.execute('PRAGMA journal_mode = WAL')
        return conn

    def _init_db(self) -> None:
        with self._db_lock:
            conn = self._connect()
            try:
                with conn:
                    conn.executescript('''
                        CREATE TABLE IF NOT EXISTS rag_docs (
                            doc_id TEXT PRIMARY KEY,
                            source_type TEXT NOT NULL,
                            source_path TEXT NOT NULL,
                            title TEXT NOT NULL,
                            mtime REAL NOT NULL,
                            size INTEGER NOT NULL,
                            content_hash TEXT NOT NULL,
                            chunk_count INTEGER NOT NULL,
                            indexed_at TEXT NOT NULL
                        );
                        CREATE TABLE IF NOT EXISTS rag_chunks (
                            chunk_id INTEGER PRIMARY KEY AUTOINCREMENT,
                            doc_id TEXT NOT NULL,
                            chunk_index INTEGER NOT NULL,
                            heading TEXT NOT NULL,
                            text TEXT NOT NULL,
                            vec_blob BLOB NOT NULL,
                            embed_blob BLOB,
                            FOREIGN KEY(doc_id) REFERENCES rag_docs(doc_id) ON DELETE CASCADE
                        );
                        CREATE VIRTUAL TABLE IF NOT EXISTS rag_fts USING fts5(
                            chunk_id UNINDEXED,
                            title,
                            heading,
                            text,
                            cjk_tokens
                        );
                        CREATE TABLE IF NOT EXISTS rag_meta (
                            key TEXT PRIMARY KEY,
                            value TEXT NOT NULL
                        );
                    ''')
            finally:
                conn.close()

    def _default_config(self) -> dict[str, Any]:
        return {
            'include_whitelist': True,
            'include_library': True,
            'include_tasks': True,
            'embedding_base_url': '',
            'embedding_model': '',
            'embedding_api_key': '',
        }

    def _read_raw_config(self) -> dict[str, Any]:
        base = self._default_config()
        if not self.config_path.is_file():
            return base
        try:
            raw = json.loads(self.config_path.read_text(encoding='utf-8'))
            if isinstance(raw, dict):
                for k in ('include_whitelist', 'include_library', 'include_tasks'):
                    if k in raw:
                        base[k] = bool(raw[k])
                for k in ('embedding_base_url', 'embedding_model', 'embedding_api_key'):
                    if isinstance(raw.get(k), str):
                        base[k] = raw[k].strip()
        except Exception:
            pass
        return base

    def _ensure_config(self) -> None:
        if not self.config_path.is_file():
            _atomic_write_text(self.config_path, json.dumps(self._default_config(), ensure_ascii=False, indent=2))

    def get_config(self) -> dict[str, Any]:
        cfg = self._read_raw_config()
        return {
            'include_whitelist': cfg['include_whitelist'],
            'include_library': cfg['include_library'],
            'include_tasks': cfg['include_tasks'],
            'embedding_base_url': cfg['embedding_base_url'],
            'embedding_model': cfg['embedding_model'],
            'has_embedding_key': bool(cfg['embedding_api_key']),
            'status': self.status(),
        }

    def update_config(
        self,
        *,
        include_whitelist: bool | None = None,
        include_library: bool | None = None,
        include_tasks: bool | None = None,
        embedding_base_url: str | None = None,
        embedding_model: str | None = None,
        embedding_api_key: str | None = None,
        clear_embedding_key: bool = False,
    ) -> dict[str, Any]:
        cfg = self._read_raw_config()
        if include_whitelist is not None:
            cfg['include_whitelist'] = bool(include_whitelist)
        if include_library is not None:
            cfg['include_library'] = bool(include_library)
        if include_tasks is not None:
            cfg['include_tasks'] = bool(include_tasks)
        if embedding_base_url is not None:
            url = str(embedding_base_url).strip().rstrip('/')
            if url and not (url.startswith('http://') or url.startswith('https://')):
                raise ValueError('向量模型 API 地址必须以 http:// 或 https:// 开头')
            cfg['embedding_base_url'] = url[:512]
        if embedding_model is not None:
            cfg['embedding_model'] = str(embedding_model).strip()[:160]
        if clear_embedding_key:
            cfg['embedding_api_key'] = ''
        elif embedding_api_key is not None and embedding_api_key.strip():
            cfg['embedding_api_key'] = embedding_api_key.strip()[:512]
        _atomic_write_text(self.config_path, json.dumps(cfg, ensure_ascii=False, indent=2))
        return self.get_config()

    def status(self) -> dict[str, Any]:
        cfg = self._read_raw_config()
        embed_mode = 'dense+hybrid' if (cfg['embedding_base_url'] and cfg['embedding_model']) else 'local-hybrid'
        with self._db_lock:
            conn = self._connect()
            try:
                doc_count = int(conn.execute('SELECT COUNT(*) FROM rag_docs').fetchone()[0])
                chunk_count = int(conn.execute('SELECT COUNT(*) FROM rag_chunks').fetchone()[0])
                by_source: dict[str, int] = {'whitelist': 0, 'library': 0, 'task': 0}
                for r in conn.execute('SELECT source_type, COUNT(*) AS cnt FROM rag_docs GROUP BY source_type'):
                    by_source[str(r['source_type'])] = int(r['cnt'])
                meta = {str(r['key']): str(r['value']) for r in conn.execute('SELECT key, value FROM rag_meta')}
            finally:
                conn.close()
        return {
            'doc_count': doc_count,
            'chunk_count': chunk_count,
            'by_source': by_source,
            'indexing': self._indexing,
            'embed_mode': embed_mode,
            'last_indexed_at': meta.get('last_indexed_at', ''),
            'last_duration_ms': int(meta.get('last_duration_ms') or 0),
            'last_error': self._last_error,
        }

    def list_docs(self, source_type: str = '', limit: int = 120) -> list[dict[str, Any]]:
        clean_src = source_type.strip()
        lim = max(1, min(300, int(limit)))
        with self._db_lock:
            conn = self._connect()
            try:
                if clean_src in ('whitelist', 'library', 'task'):
                    rows = conn.execute(
                        'SELECT doc_id, source_type, source_path, title, size, chunk_count, indexed_at '
                        'FROM rag_docs WHERE source_type=? ORDER BY indexed_at DESC LIMIT ?',
                        (clean_src, lim),
                    ).fetchall()
                else:
                    rows = conn.execute(
                        'SELECT doc_id, source_type, source_path, title, size, chunk_count, indexed_at '
                        'FROM rag_docs ORDER BY indexed_at DESC LIMIT ?',
                        (lim,),
                    ).fetchall()
            finally:
                conn.close()
        return [
            {
                'doc_id': r['doc_id'],
                'source_type': r['source_type'],
                'source_path': r['source_path'],
                'title': r['title'],
                'size': int(r['size']),
                'chunk_count': int(r['chunk_count']),
                'indexed_at': r['indexed_at'],
            }
            for r in rows
        ]

    def recent_queries(self, limit: int = 30) -> list[dict[str, Any]]:
        return list(self._recent_queries)[:max(1, min(60, int(limit)))]

    def _embed_texts(self, texts: list[str], cfg: dict[str, Any]) -> list[np.ndarray] | None:
        base = str(cfg.get('embedding_base_url') or '').strip().rstrip('/')
        model = str(cfg.get('embedding_model') or '').strip()
        if not base or not model or not texts:
            return None
        if base.endswith('/embeddings'):
            url = base
        elif base.endswith('/v1'):
            url = f'{base}/embeddings'
        else:
            url = f'{base}/v1/embeddings'
        headers = {'Content-Type': 'application/json'}
        api_key = str(cfg.get('embedding_api_key') or '').strip()
        if api_key:
            headers['Authorization'] = f'Bearer {api_key}'
        try:
            out: list[np.ndarray] = []
            for i in range(0, len(texts), 16):
                batch = [t[:2000] for t in texts[i:i + 16]]
                resp = requests.post(
                    url,
                    headers=headers,
                    json={'model': model, 'input': batch},
                    timeout=18,
                )
                if not resp.ok:
                    return None
                payload = resp.json()
                data = payload.get('data')
                if not isinstance(data, list) or len(data) != len(batch):
                    return None
                data_sorted = sorted(data, key=lambda x: int(x.get('index', 0)))
                for item in data_sorted:
                    raw_vec = item.get('embedding')
                    if not isinstance(raw_vec, list) or not raw_vec:
                        return None
                    arr = np.asarray(raw_vec, dtype=np.float32)
                    norm = float(np.linalg.norm(arr))
                    if norm > 1e-8:
                        arr /= norm
                    out.append(arr)
            return out
        except Exception:
            return None

    def _collect_candidates(self, cfg: dict[str, Any]) -> list[dict[str, Any]]:
        candidates: list[dict[str, Any]] = []

        if cfg.get('include_whitelist') and self.connectors is not None:
            try:
                roots = self.connectors._allowed_roots_resolved()
            except Exception:
                roots = []
            for root in roots:
                if len(candidates) >= MAX_DOCS_TOTAL:
                    break
                count_in_root = 0
                for base, dirs, files in os.walk(root, followlinks=False):
                    if count_in_root >= MAX_FILES_PER_ROOT or len(candidates) >= MAX_DOCS_TOTAL:
                        break
                    bp = Path(base)
                    if is_sensitive_path(bp):
                        dirs[:] = []
                        continue
                    rel_depth = len(bp.relative_to(root).parts)
                    if rel_depth >= 6:
                        dirs[:] = []
                    else:
                        dirs[:] = [
                            d for d in sorted(dirs)
                            if d.lower() not in SKIP_WALK_DIRS
                            and not d.startswith('.')
                            and not _is_link_or_junction(bp / d)
                            and not is_sensitive_path(bp / d)
                        ]
                    for fname in sorted(files):
                        if count_in_root >= MAX_FILES_PER_ROOT or len(candidates) >= MAX_DOCS_TOTAL:
                            break
                        fp = bp / fname
                        ext = fp.suffix.lower()
                        if ext not in SUPPORTED_EXTS:
                            continue
                        if _is_link_or_junction(fp) or is_sensitive_path(fp):
                            continue
                        try:
                            resolved = fp.resolve()
                            st = resolved.stat()
                        except OSError:
                            continue
                        max_sz = 10 * 1024 * 1024 if ext in RICH_EXTS else 2 * 1024 * 1024
                        if st.st_size <= 0 or st.st_size > max_sz:
                            continue
                        key_s = str(resolved).lower()
                        doc_id = 'wl:' + hashlib.sha256(key_s.encode('utf-8')).hexdigest()[:24]
                        candidates.append({
                            'doc_id': doc_id,
                            'source_type': 'whitelist',
                            'source_path': str(resolved),
                            'title': resolved.name,
                            'mtime': float(st.st_mtime),
                            'size': int(st.st_size),
                            'loader': lambda p=resolved: _read_text_best_effort(p, 24000)[0],
                        })
                        count_in_root += 1

        if cfg.get('include_library') and self.workbench is not None:
            lib_root = Path(getattr(self.workbench, 'library', ''))
            if lib_root.is_dir() and not _is_link_or_junction(lib_root):
                for base, dirs, files in os.walk(lib_root, followlinks=False):
                    if len(candidates) >= MAX_DOCS_TOTAL:
                        break
                    bp = Path(base)
                    dirs[:] = [
                        d for d in sorted(dirs)
                        if not d.startswith('.') and not _is_link_or_junction(bp / d)
                    ]
                    for fname in sorted(files):
                        if len(candidates) >= MAX_DOCS_TOTAL:
                            break
                        if fname.startswith('.'):
                            continue
                        fp = bp / fname
                        if fp.suffix.lower() not in ('.md', '.txt'):
                            continue
                        if _is_link_or_junction(fp):
                            continue
                        try:
                            rel = fp.relative_to(lib_root).as_posix()
                            st = fp.stat()
                        except OSError:
                            continue
                        if st.st_size <= 0 or st.st_size > 1024 * 1024:
                            continue
                        doc_id = 'lib:' + hashlib.sha256(rel.lower().encode('utf-8')).hexdigest()[:24]
                        candidates.append({
                            'doc_id': doc_id,
                            'source_type': 'library',
                            'source_path': rel,
                            'title': fp.stem if rel == fp.name else rel,
                            'mtime': float(st.st_mtime),
                            'size': int(st.st_size),
                            'loader': lambda p=fp: _read_text_best_effort(p, 24000)[0],
                        })

        if cfg.get('include_tasks') and self.workbench is not None:
            try:
                tasks = self.workbench.tasks()
            except Exception:
                tasks = []
            for t in tasks:
                if len(candidates) >= MAX_DOCS_TOTAL:
                    break
                if t.get('kind') == 'chat':
                    continue
                tid = str(t.get('id') or '').strip()
                if not tid:
                    continue
                prompt = str(t.get('prompt') or '').strip()
                final = str(t.get('final') or '').strip()
                if not prompt and not final:
                    continue
                title = str(t.get('title') or tid).strip()
                combined = f'# {title}\n\n## 任务需求\n{prompt[:4000]}\n\n## 执行结果\n{final[:16000]}'.strip()
                chash = hashlib.sha256(combined.encode('utf-8')).hexdigest()[:24]
                candidates.append({
                    'doc_id': f'task:{tid}',
                    'source_type': 'task',
                    'source_path': tid,
                    'title': title,
                    'mtime': 0.0,
                    'size': len(combined.encode('utf-8')),
                    'precomputed_hash': chash,
                    'loader': lambda txt=combined: txt,
                })

        return candidates

    def rebuild(self, *, force: bool = False) -> dict[str, Any]:
        with self._build_lock:
            t0 = time.monotonic()
            self._indexing = True
            self._last_error = ''
            added = 0
            updated = 0
            skipped = 0
            removed = 0
            try:
                cfg = self._read_raw_config()
                candidates = self._collect_candidates(cfg)
                cand_ids = {c['doc_id'] for c in candidates}

                with self._db_lock:
                    conn = self._connect()
                    try:
                        existing = {
                            r['doc_id']: {
                                'mtime': float(r['mtime']),
                                'size': int(r['size']),
                                'content_hash': str(r['content_hash']),
                            }
                            for r in conn.execute('SELECT doc_id, mtime, size, content_hash FROM rag_docs')
                        }
                    finally:
                        conn.close()

                stale_ids = [did for did in existing if did not in cand_ids]
                if stale_ids:
                    with self._db_lock:
                        conn = self._connect()
                        try:
                            with conn:
                                for did in stale_ids:
                                    cids = [r[0] for r in conn.execute('SELECT chunk_id FROM rag_chunks WHERE doc_id=?', (did,))]
                                    for cid in cids:
                                        conn.execute('DELETE FROM rag_fts WHERE chunk_id=?', (cid,))
                                    conn.execute('DELETE FROM rag_docs WHERE doc_id=?', (did,))
                                    removed += 1
                        finally:
                            conn.close()

                for cand in candidates:
                    did = cand['doc_id']
                    prev = existing.get(did)
                    if not force and prev is not None:
                        pre_hash = cand.get('precomputed_hash')
                        if pre_hash and pre_hash == prev['content_hash']:
                            skipped += 1
                            continue
                        if not pre_hash and abs(prev['mtime'] - cand['mtime']) < 1e-3 and prev['size'] == cand['size']:
                            skipped += 1
                            continue
                    try:
                        text = cand['loader']()
                    except Exception:
                        continue
                    text = (text or '').strip()
                    if not text:
                        continue
                    chash = cand.get('precomputed_hash') or hashlib.sha256(text.encode('utf-8')).hexdigest()[:24]
                    if not force and prev is not None and prev['content_hash'] == chash:
                        with self._db_lock:
                            conn = self._connect()
                            try:
                                with conn:
                                    conn.execute('UPDATE rag_docs SET mtime=?, size=? WHERE doc_id=?', (cand['mtime'], cand['size'], did))
                            finally:
                                conn.close()
                        skipped += 1
                        continue

                    chunks = _chunk_text(cand['title'], text)
                    if not chunks:
                        continue
                    chunk_vecs = [_local_embed(f"{cand['title']}\n{h}\n{body}") for h, body in chunks]
                    dense_vecs = self._embed_texts([f"{cand['title']}\n{h}\n{body}" for h, body in chunks], cfg)

                    with self._db_lock:
                        conn = self._connect()
                        try:
                            with conn:
                                old_cids = [r[0] for r in conn.execute('SELECT chunk_id FROM rag_chunks WHERE doc_id=?', (did,))]
                                for cid in old_cids:
                                    conn.execute('DELETE FROM rag_fts WHERE chunk_id=?', (cid,))
                                conn.execute('DELETE FROM rag_docs WHERE doc_id=?', (did,))
                                now_iso = _utc_iso()
                                conn.execute(
                                    'INSERT INTO rag_docs (doc_id, source_type, source_path, title, mtime, size, content_hash, chunk_count, indexed_at) '
                                    'VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)',
                                    (did, cand['source_type'], cand['source_path'], cand['title'], cand['mtime'], cand['size'], chash, len(chunks), now_iso),
                                )
                                for idx, ((heading, body), lvec) in enumerate(zip(chunks, chunk_vecs)):
                                    eblob = dense_vecs[idx].tobytes() if (dense_vecs and idx < len(dense_vecs)) else None
                                    cur = conn.execute(
                                        'INSERT INTO rag_chunks (doc_id, chunk_index, heading, text, vec_blob, embed_blob) '
                                        'VALUES (?, ?, ?, ?, ?, ?)',
                                        (did, idx, heading, body, lvec.tobytes(), eblob),
                                    )
                                    cid = int(cur.lastrowid)
                                    _, fts_toks = _tokenize_bilingual(f"{cand['title']} {heading} {body}")
                                    conn.execute(
                                        'INSERT INTO rag_fts (chunk_id, title, heading, text, cjk_tokens) VALUES (?, ?, ?, ?, ?)',
                                        (cid, cand['title'], heading, body, ' '.join(fts_toks[:600])),
                                    )
                        finally:
                            conn.close()
                    if prev is None:
                        added += 1
                    else:
                        updated += 1

                dur_ms = int((time.monotonic() - t0) * 1000)
                with self._db_lock:
                    conn = self._connect()
                    try:
                        with conn:
                            conn.execute('INSERT OR REPLACE INTO rag_meta (key, value) VALUES (?, ?)', ('last_indexed_at', _utc_iso()))
                            conn.execute('INSERT OR REPLACE INTO rag_meta (key, value) VALUES (?, ?)', ('last_duration_ms', str(dur_ms)))
                    finally:
                        conn.close()
                st = self.status()
                st.update({'added': added, 'updated': updated, 'skipped': skipped, 'removed': removed, 'duration_ms': dur_ms})
                return st
            except Exception as exc:
                self._last_error = str(exc)[:240]
                raise
            finally:
                self._indexing = False

    def rebuild_async(self, *, force: bool = False) -> bool:
        if self._indexing:
            return False

        def _worker() -> None:
            try:
                self.rebuild(force=force)
            except Exception:
                pass

        threading.Thread(target=_worker, name='pa-rag-reindex', daemon=True).start()
        return True

    def search(
        self,
        query: str,
        *,
        top_k: int = 6,
        source_type: str = '',
        source: str = 'desktop',
    ) -> dict[str, Any]:
        q = (query or '').strip()
        if not q:
            raise ValueError('检索关键词不能为空')
        clean_src = source_type.strip()
        if clean_src not in VALID_SOURCE_TYPES:
            clean_src = ''
        k = max(1, min(15, int(top_k or 6)))

        t0 = time.monotonic()
        st = self.status()
        if st['doc_count'] == 0 and not self._indexing:
            try:
                self.rebuild(force=False)
                st = self.status()
            except Exception:
                pass

        cfg = self._read_raw_config()
        q_local = _local_embed(q)
        dense_list = self._embed_texts([q], cfg)
        q_dense = dense_list[0] if dense_list else None

        _, q_fts_tokens = _tokenize_bilingual(q)
        # Deduplicate preserving order cleanly
        seen_toks: set[str] = set()
        uniq_toks: list[str] = []
        for tok in q_fts_tokens:
            if tok and tok not in seen_toks:
                seen_toks.add(tok)
                uniq_toks.append(tok)
                if len(uniq_toks) >= 20:
                    break
        fts_expr = ' OR '.join('"' + tok.replace('"', '') + '"' for tok in uniq_toks)

        fts_ranks: dict[int, int] = {}
        with self._db_lock:
            conn = self._connect()
            try:
                if fts_expr:
                    try:
                        frows = conn.execute(
                            'SELECT chunk_id, bm25(rag_fts, 3.0, 2.0, 1.0, 1.5) AS r '
                            'FROM rag_fts WHERE rag_fts MATCH ? ORDER BY r LIMIT 50',
                            (fts_expr,),
                        ).fetchall()
                        for rank_idx, fr in enumerate(frows, 1):
                            fts_ranks[int(fr['chunk_id'])] = rank_idx
                    except sqlite3.OperationalError:
                        pass

                if clean_src:
                    crows = conn.execute(
                        'SELECT c.chunk_id, c.doc_id, c.heading, c.text, c.vec_blob, c.embed_blob, '
                        'd.source_type, d.source_path, d.title, d.indexed_at '
                        'FROM rag_chunks c JOIN rag_docs d ON d.doc_id = c.doc_id WHERE d.source_type=?',
                        (clean_src,),
                    ).fetchall()
                else:
                    crows = conn.execute(
                        'SELECT c.chunk_id, c.doc_id, c.heading, c.text, c.vec_blob, c.embed_blob, '
                        'd.source_type, d.source_path, d.title, d.indexed_at '
                        'FROM rag_chunks c JOIN rag_docs d ON d.doc_id = c.doc_id',
                    ).fetchall()
            finally:
                conn.close()

        hits: list[dict[str, Any]] = []
        if crows:
            vecs = np.vstack([np.frombuffer(r['vec_blob'], dtype=np.float32) for r in crows])
            local_sims = vecs @ q_local

            dense_sims = None
            if q_dense is not None:
                dim = len(q_dense)
                valid_idx = [i for i, r in enumerate(crows) if r['embed_blob'] is not None and len(r['embed_blob']) == dim * 4]
                if valid_idx:
                    d_arr = np.zeros(len(crows), dtype=np.float32)
                    d_mat = np.vstack([np.frombuffer(crows[i]['embed_blob'], dtype=np.float32) for i in valid_idx])
                    d_arr[valid_idx] = d_mat @ q_dense
                    dense_sims = d_arr

            q_low = q.lower()
            scored: list[tuple[float, str, sqlite3.Row]] = []
            for idx, r in enumerate(crows):
                cid = int(r['chunk_id'])
                l_sim = float(max(0.0, float(local_sims[idx])))
                d_sim = float(max(0.0, float(dense_sims[idx]))) if dense_sims is not None else 0.0
                sem_sim = (0.65 * d_sim + 0.35 * l_sim) if dense_sims is not None else l_sim
                fts_rank = fts_ranks.get(cid)
                rrf = (1.0 / (60.0 + fts_rank)) * 12.0 if fts_rank else 0.0
                title_hit = (q_low in str(r['title']).lower()) or (q_low in str(r['source_path']).lower())
                exact_in_text = q_low in str(r['text']).lower()
                title_bonus = (0.25 if title_hit else 0.0) + (0.15 if exact_in_text else 0.0)
                total = sem_sim * 0.85 + rrf + title_bonus
                if fts_rank or title_hit or exact_in_text or sem_sim >= 0.14 or total >= 0.12:
                    mode_tag = 'dense+fts' if (dense_sims is not None and fts_rank) else ('hybrid' if fts_rank and sem_sim >= 0.08 else ('fts5' if fts_rank else 'semantic'))
                    scored.append((total, mode_tag, r))

            scored.sort(key=lambda x: x[0], reverse=True)
            per_doc_counts: dict[str, int] = {}
            for score, mode_tag, r in scored:
                did = str(r['doc_id'])
                cnt = per_doc_counts.get(did, 0)
                if cnt >= 2:
                    continue
                per_doc_counts[did] = cnt + 1
                hits.append({
                    'doc_id': did,
                    'source_type': str(r['source_type']),
                    'source_path': str(r['source_path']),
                    'title': str(r['title']),
                    'heading': str(r['heading']),
                    'snippet': str(r['text'])[:560],
                    'score': round(float(score), 4),
                    'match_mode': mode_tag,
                    'indexed_at': str(r['indexed_at']),
                })
                if len(hits) >= k:
                    break

        dur_ms = int((time.monotonic() - t0) * 1000)
        mode = 'dense+hybrid' if q_dense is not None else 'local-hybrid'
        self._recent_queries.appendleft({
            'id': f'rq_{uuid.uuid4().hex[:10]}',
            'at': _utc_iso(),
            'source': source,
            'query': q[:120],
            'source_type': clean_src or 'all',
            'hit_count': len(hits),
            'mode': mode,
            'duration_ms': dur_ms,
        })
        return {
            'query': q,
            'mode': mode,
            'doc_count': st['doc_count'],
            'chunk_count': st['chunk_count'],
            'duration_ms': dur_ms,
            'hits': hits,
        }
