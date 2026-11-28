"""Local personal workbench. CowAgent remains the model/tool execution backend.
Only loopback HTTP is supported. Per-task agents isolate context and memory;
this is not an OS sandbox. No secrets are read from CowAgent configuration.
"""
from __future__ import annotations

import hashlib
import hmac
import ipaddress
import json
import os
import re
import sqlite3
import threading
import time
import uuid
from contextlib import asynccontextmanager, contextmanager
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlparse

import requests
from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

try:
    from agent_guards import ApprovalTokenRegistry, BranchLockCollision, BranchLockManager, TaskPacket, VALID_ROLES
except ImportError:
    from apps.cowork.agent_guards import ApprovalTokenRegistry, BranchLockCollision, BranchLockManager, TaskPacket, VALID_ROLES

try:
    from firecrawl_client import firecrawl_search, save_firecrawl_config, view_firecrawl_config
except ImportError:
    from apps.cowork.firecrawl_client import firecrawl_search, save_firecrawl_config, view_firecrawl_config

try:
    from relay_worker import DEFAULT_ENDPOINT as RELAY_DEFAULT_ENDPOINT, RelayManager
except ImportError:
    from apps.cowork.relay_worker import DEFAULT_ENDPOINT as RELAY_DEFAULT_ENDPOINT, RelayManager

try:
    from mobile_gateway import LanGatewayManager
except ImportError:
    from apps.cowork.mobile_gateway import LanGatewayManager

try:
    from connectors import DesktopConnectorManager
except ImportError:
    from apps.cowork.connectors import DesktopConnectorManager

try:
    from rag_index import LocalRagIndex
except ImportError:
    from apps.cowork.rag_index import LocalRagIndex

try:
    from cards import InteractiveCardStore
except ImportError:
    from apps.cowork.cards import InteractiveCardStore

DEFAULT_TOOL_POLICIES: dict[str, str] = {
    'run_command': 'auto',
    'write_file': 'auto',
    'edit_file': 'auto',
    'web_search': 'auto',
    'web_scrape': 'auto',
    'network_external': 'ask',
    'destructive_git': 'ask',
}
VALID_POLICY_MODES = frozenset({'auto', 'ask', 'deny'})

APP_ROOT = Path(__file__).resolve().parent
WORKSPACE = APP_ROOT.parent.parent
DATA = WORKSPACE / 'cowork-data'
LIBRARY = WORKSPACE / 'trials' / 'cowagent-workspace' / 'personal'
COW_URL = os.environ.get('COWORK_COW_URL', 'http://127.0.0.1:9899').rstrip('/')
MAX_PARALLEL = 2
MAX_TEXT = 256 * 1024
TERMINAL = {'draft', 'completed', 'failed', 'cancelled', 'needs_review'}


def now():
    return datetime.now(timezone.utc).isoformat(timespec='seconds')


def atomic_text(path: Path, content: str):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name('.' + path.name + '.' + uuid.uuid4().hex + '.tmp')
    try:
        with tmp.open('x', encoding='utf-8', newline='\n') as f:
            f.write(content)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    finally:
        tmp.unlink(missing_ok=True)


def safe_path(root: Path, raw: str):
    # Strict paths also prevent Windows drive/ADS/UNC and hidden state access.
    if not raw or '\\' in raw or ':' in raw or raw.startswith('/'):
        raise HTTPException(400, '路径格式无效')
    parts = raw.split('/')
    if any(p in ('', '.', '..') or p.startswith('.') or p.endswith((' ', '.')) for p in parts):
        raise HTTPException(400, '路径格式无效')
    if any(re.fullmatch(r'(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\..*)?', p, re.I) for p in parts):
        raise HTTPException(400, '保留文件名')
    # Include the root and its ancestors: an executor may replace outputs itself.
    root = root.absolute()
    for ancestor in (root, *root.parents):
        if ancestor.is_symlink() or (hasattr(ancestor, 'is_junction') and ancestor.is_junction()):
            raise HTTPException(400, '目录边界含链接，请使用普通目录')
    root = root.resolve()
    target = root.joinpath(*parts)
    current = target
    while current != root:
        if current.is_symlink() or (hasattr(current, 'is_junction') and current.is_junction()):
            raise HTTPException(400, '请使用普通文件目录')
        current = current.parent
    if not target.resolve().is_relative_to(root):
        raise HTTPException(400, '路径超出工作区')
    return target


def text_snapshot(path: Path):
    if not path.is_file():
        raise HTTPException(404, '文件不存在')
    if path.stat().st_size > MAX_TEXT:
        raise HTTPException(413, '文本过大，请在原版工作区打开')
    raw = path.read_bytes()
    if b'\x00' in raw:
        raise HTTPException(415, '此处仅支持 UTF-8 文本')
    try:
        content = raw.decode('utf-8-sig')
    except UnicodeDecodeError:
        raise HTTPException(415, '此处仅支持 UTF-8 文本')
    return {'content': content, 'revision': hashlib.sha256(raw).hexdigest()}


def list_files(root: Path):
    out = []
    if not root.exists():
        return out
    safe_path(root, '__boundary_check__')
    for base, dirs, files in os.walk(root, followlinks=False):
        dirs[:] = [d for d in dirs if not d.startswith('.') and not Path(base, d).is_symlink() and not (hasattr(Path(base, d), 'is_junction') and Path(base, d).is_junction())]
        for name in sorted(files):
            if name.startswith('.'):
                continue
            path = Path(base, name)
            rel = path.relative_to(root).as_posix()
            try:
                safe_path(root, rel)
                out.append({'path': rel, 'size': path.stat().st_size})
            except (HTTPException, OSError):
                continue
            if len(out) >= 500:
                return out
    return sorted(out, key=lambda f: f['path'])


class Cow:
    def __init__(self, base=COW_URL):
        self.base = base

    def post(self, path, payload):
        r = requests.post(self.base + path, json=payload, timeout=25)
        if r.status_code in (401, 403):
            raise RuntimeError('CowAgent 登录状态已变化，请在原版核对配置')
        r.raise_for_status()
        data = r.json()
        if data.get('status') != 'success':
            raise RuntimeError(str(data.get('message', 'CowAgent 请求失败'))[:400])
        return data

    def stream(self, request_id, cursor):
        return requests.get(self.base + '/stream', params={'request_id': request_id, 'after_seq': cursor}, stream=True, timeout=(10, 30))


class Workbench:
    def __init__(self, data=DATA, library=LIBRARY, cow=None):
        self.data = Path(data)
        self.library = Path(library)
        self.cow = cow or Cow()
        self.db_path = self.data / 'state.sqlite3'
        self.lock = threading.RLock()
        self.provision_lock = threading.Lock()
        self.wake = threading.Event()
        self.stopping = threading.Event()
        self.scheduler = None
        self.threads = set()
        self.branch_locks = BranchLockManager()
        self.steer_queues: dict[str, list[str]] = {}
        self.interrupt_events: dict[str, threading.Event] = {}
        self.approval_registry = ApprovalTokenRegistry()
        self.pending_approvals: dict[str, dict[str, dict]] = {}
        self.data.mkdir(parents=True, exist_ok=True)
        self.library.mkdir(parents=True, exist_ok=True)
        with self.db() as db:
            db.executescript('''
                CREATE TABLE IF NOT EXISTS tasks (
                    id TEXT PRIMARY KEY, title TEXT NOT NULL, prompt TEXT NOT NULL,
                    kind TEXT NOT NULL, domain TEXT NOT NULL, status TEXT NOT NULL,
                    created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
                    session_id TEXT NOT NULL, agent_id TEXT NOT NULL, request_id TEXT,
                    message TEXT, run_token TEXT, create_token TEXT UNIQUE,
                    final TEXT DEFAULT '', error TEXT DEFAULT '', provisioned INTEGER DEFAULT 0,
                    archived INTEGER DEFAULT 0,
                    role TEXT DEFAULT 'implement',
                    scope_paths TEXT DEFAULT '[]',
                    pipeline INTEGER DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, task_id TEXT NOT NULL,
                    type TEXT NOT NULL, payload TEXT NOT NULL, created_at TEXT NOT NULL,
                    upstream_key TEXT, UNIQUE(task_id, upstream_key)
                );
                CREATE TABLE IF NOT EXISTS commands (
                    token TEXT PRIMARY KEY, task_id TEXT NOT NULL, action TEXT NOT NULL,
                    fingerprint TEXT NOT NULL
                );
            ''')
            cols = {r['name'] for r in db.execute('PRAGMA table_info(tasks)')}
            if 'archived' not in cols:
                db.execute('ALTER TABLE tasks ADD COLUMN archived INTEGER DEFAULT 0')
            if 'role' not in cols:
                db.execute("ALTER TABLE tasks ADD COLUMN role TEXT DEFAULT 'implement'")
            if 'scope_paths' not in cols:
                db.execute("ALTER TABLE tasks ADD COLUMN scope_paths TEXT DEFAULT '[]'")
            if 'pipeline' not in cols:
                db.execute('ALTER TABLE tasks ADD COLUMN pipeline INTEGER DEFAULT 0')
        self.seed_library()

    @contextmanager
    def db(self):
        db = sqlite3.connect(self.db_path, timeout=10)
        db.row_factory = sqlite3.Row
        try:
            with db:
                yield db
        finally:
            db.close()

    def seed_library(self):
        sections = {'learning': '学习', 'life': '生活', 'projects': '项目', 'todo/active': '待办', 'todo/archived': '已归档待办', 'journal': '日记', 'inbox': '待整理', 'attachments': '附件', 'tasks': '工作任务记录'}
        for folder, label in sections.items():
            path = self.library / folder / 'index.md'
            path.parent.mkdir(parents=True, exist_ok=True)
            if not path.exists():
                try:
                    with path.open('x', encoding='utf-8') as f:
                        f.write(f'# {label}\n\n此目录等待你的真实内容。不会自动生成个人事实。\n')
                except FileExistsError:
                    pass
        for name, content in {
            'index.md': '# 个人资料\n\n' + '\n'.join(f'- [{label}]({folder}/index.md)' for folder, label in sections.items()) + '\n',
            'profile.md': '# 个人偏好\n\n仅保存经确认的稳定偏好；每次修改应说明来源。\n',
        }.items():
            path = self.library / name
            if not path.exists():
                try:
                    with path.open('x', encoding='utf-8') as f:
                        f.write(content)
                except FileExistsError:
                    pass

    def get(self, task_id):
        with self.db() as db:
            row = db.execute('SELECT * FROM tasks WHERE id=?', (task_id,)).fetchone()
        if row is None:
            raise HTTPException(404, '任务不存在')
        return dict(row)

    def tasks(self):
        with self.db() as db:
            return [dict(r) for r in db.execute('SELECT * FROM tasks ORDER BY created_at DESC, id DESC')]

    def main_chat(self):
        chat_id = 'assistant-main'
        with self.lock, self.db() as db:
            db.execute('INSERT OR IGNORE INTO tasks(id,title,prompt,kind,domain,status,created_at,updated_at,session_id,agent_id,provisioned) VALUES(?,?,?,?,?,?,?,?,?,?,?)', (chat_id, '个人助理', '主助理对话', 'chat', 'life', 'draft', now(), now(), 'cowork-assistant-main', 'default', 1))
        return self.get(chat_id)

    def send_chat(self, message, token):
        t = self.main_chat()
        # queue() persists the message and deduplicates the execution. The user
        # event has the same token so refreshing/retrying never duplicates bubbles.
        with self.lock:
            result = self.queue(t['id'], message, token)
            self.event(t['id'], 'user', upstream_key='user:' + token, content=message)
            return result

    def update(self, task_id, **values):
        values['updated_at'] = now()
        with self.db() as db:
            db.execute('UPDATE tasks SET ' + ','.join(k + '=?' for k in values) + ' WHERE id=?', (*values.values(), task_id))
        self.mirror(task_id)

    def event(self, task_id, kind, upstream_key=None, **payload):
        with self.db() as db:
            db.execute('INSERT OR IGNORE INTO events(task_id,type,payload,created_at,upstream_key) VALUES(?,?,?,?,?)', (task_id, kind, json.dumps(payload, ensure_ascii=False), now(), upstream_key))

    def mirror(self, task_id):
        if task_id == 'assistant-main':
            return  # Conversation history stays in events/CowAgent, not a task card.
        t = self.get(task_id)
        # JSON strings are valid YAML scalars; metadata remains readable in Markdown.
        meta = '\n'.join(k + ': ' + json.dumps(t[k], ensure_ascii=False) for k in ['id', 'title', 'kind', 'domain', 'status', 'session_id', 'agent_id', 'updated_at'])
        content = '---\n' + meta + '\n---\n\n## 需求\n\n' + t['prompt'] + '\n\n## 最近结果\n\n' + (t['final'] or '尚无结果。') + '\n'
        if t['error']:
            content += '\n## 状态说明\n\n' + t['error'] + '\n'
        with self.lock:
            atomic_text(self.library / 'tasks' / task_id / 'task.md', content)

    def tool_policies(self) -> dict[str, str]:
        cfg_file = self.data / 'tool-permissions.json'
        out = dict(DEFAULT_TOOL_POLICIES)
        if cfg_file.is_file():
            try:
                saved = json.loads(cfg_file.read_text(encoding='utf-8'))
                if isinstance(saved, dict):
                    for k, v in saved.items():
                        if k in out and v in VALID_POLICY_MODES:
                            out[k] = v
            except Exception:
                pass
        return out

    def set_tool_policies(self, updates: dict[str, str]) -> dict[str, str]:
        with self.lock:
            cur = self.tool_policies()
            for k, v in (updates or {}).items():
                if k not in DEFAULT_TOOL_POLICIES:
                    raise HTTPException(400, f'不支持的权限配置项：{k}')
                if v not in VALID_POLICY_MODES:
                    raise HTTPException(400, f'权限模式必须为 auto / ask / deny：{v}')
                cur[k] = v
            atomic_text(self.data / 'tool-permissions.json', json.dumps(cur, ensure_ascii=False, indent=2))
            return cur

    def list_approvals(self, task_id: str) -> list[dict]:
        with self.lock:
            bucket = self.pending_approvals.get(task_id, {})
            out = []
            for item in bucket.values():
                out.append({
                    'token_id': item['token_id'],
                    'tool': item['tool'],
                    'args_summary': item['args_summary'],
                    'reason': item['reason'],
                    'status': item['status'],
                    'expires_at': item['expires_at'],
                    'created_at': item['created_at'],
                })
            return out

    def resolve_approval(self, task_id: str, token_id: str, decision: str) -> dict:
        clean_dec = (decision or '').strip().lower()
        if clean_dec not in ('approve', 'deny'):
            raise HTTPException(400, '审批决策必须为 approve 或 deny')
        with self.lock:
            self.get(task_id)
            item = self.pending_approvals.get(task_id, {}).get(token_id)
            if not item:
                raise HTTPException(404, '审批令牌不存在或已过期')
            if item['status'] != 'pending':
                return {'ok': True, 'token_id': token_id, 'status': item['status']}
            if clean_dec == 'approve':
                granted = self.approval_registry.grant(token_id)
                if not granted:
                    item['status'] = 'expired'
                    item['event'].set()
                    raise HTTPException(409, '审批令牌已过期')
                item['status'] = 'approved'
            else:
                self.approval_registry.revoke(token_id)
                item['status'] = 'denied'
            item['event'].set()
            self.event(task_id, 'approval_resolved', token_id=token_id, tool=item['tool'], status=item['status'], content=f"{item['tool']} 审批结果：{item['status']}")
            return {'ok': True, 'token_id': token_id, 'status': item['status']}

    def _request_approval(
        self,
        task_id: str,
        tool_name: str,
        args: dict,
        reason: str,
        timeout_s: float = 120.0,
        remote_hook=None,
    ) -> bool:
        tok = self.approval_registry.issue(tool_name, args, ttl_seconds=timeout_s)
        token_id = tok['token_id']
        ev = threading.Event()
        args_summary = json.dumps(args, ensure_ascii=False)[:240]
        record = {
            'token_id': token_id,
            'tool': tool_name,
            'args': args,
            'args_summary': args_summary,
            'reason': reason,
            'status': 'pending',
            'created_at': tok['created_at'],
            'expires_at': tok['expires_at'],
            'event': ev,
        }
        with self.lock:
            self.pending_approvals.setdefault(task_id, {})[token_id] = record
        self.event(
            task_id,
            'approval_required',
            token_id=token_id,
            tool=tool_name,
            arguments=args_summary,
            reason=reason,
            expires_at=tok['expires_at'],
            content=f'等待确认：{tool_name}（{reason}）',
        )
        if remote_hook is not None:
            try:
                remote_hook(record)
            except Exception:
                pass

        deadline = time.monotonic() + timeout_s
        while not ev.is_set():
            if self.stopping.is_set():
                break
            cur_task = self.get(task_id)
            if cur_task['status'] == 'cancelling':
                break
            if time.monotonic() >= deadline:
                break
            ev.wait(0.25)

        with self.lock:
            if record['status'] != 'approved':
                if record['status'] == 'pending':
                    self.approval_registry.revoke(token_id)
                    record['status'] = 'timed_out'
                    self.event(task_id, 'approval_resolved', token_id=token_id, tool=tool_name, status='timed_out', content=f'{tool_name} 审批超时已自动拒绝')
                return False
            consumed, _ = self.approval_registry.consume(token_id, tool_name, args)
            if consumed:
                record['status'] = 'consumed'
            return consumed

    def create(self, title, prompt, kind, domain, token, role='implement', scope_paths=None, pipeline=False):
        norm_role = role if role in VALID_ROLES else 'implement'
        norm_scopes = [str(p).strip() for p in (scope_paths or []) if str(p).strip()]
        scopes_json = json.dumps(norm_scopes, ensure_ascii=False)
        is_pipe = 1 if pipeline else 0
        fingerprint = json.dumps([title, prompt, kind, domain], ensure_ascii=False)
        with self.lock, self.db() as db:
            old = db.execute('SELECT * FROM tasks WHERE create_token=?', (token,)).fetchone()
            if old:
                if [old[k] for k in ['title', 'prompt', 'kind', 'domain']] != [title, prompt, kind, domain]:
                    raise HTTPException(409, '请求编号已用于不同内容')
                return dict(old)
            task_id = 'task-' + uuid.uuid4().hex[:16]
            ts = now()
            agent_id = 'cw-' + task_id[5:]
            db.execute(
                'INSERT INTO tasks(id,title,prompt,kind,domain,status,created_at,updated_at,session_id,agent_id,create_token,role,scope_paths,pipeline) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)',
                (task_id, title, prompt, kind, domain, 'draft', ts, ts, 'cowork-' + task_id, agent_id, token, norm_role, scopes_json, is_pipe),
            )
        self.event(task_id, 'state', content='任务草稿已创建，尚未调用模型')
        self.mirror(task_id)
        return self.get(task_id)

    def steer(self, task_id: str, message: str, mode: str = 'queue'):
        clean = message.strip()
        if not clean:
            raise HTTPException(400, '纠偏指令不能为空')
        norm_mode = (mode or 'queue').strip().lower()
        if norm_mode not in ('queue', 'interrupt'):
            raise HTTPException(400, '纠偏模式必须为 queue 或 interrupt')
        with self.lock:
            t = self.get(task_id)
            if t['status'] not in ('running', 'queued'):
                raise HTTPException(409, '仅运行中或排队中的任务可注入实时纠偏指令')
            self.steer_queues.setdefault(task_id, []).append(clean)
            if norm_mode == 'interrupt':
                self.interrupt_events.setdefault(task_id, threading.Event()).set()
            self.event(task_id, 'steer', mode=norm_mode, content=clean)
        return {'ok': True, 'task_id': task_id, 'mode': norm_mode, 'queued': len(self.steer_queues.get(task_id, []))}

    def is_interrupted(self, task_id: str) -> bool:
        ev = self.interrupt_events.get(task_id)
        return bool(ev is not None and ev.is_set())

    def _pop_steers(self, task_id: str) -> list[str]:
        with self.lock:
            ev = self.interrupt_events.get(task_id)
            if ev is not None:
                ev.clear()
            items = self.steer_queues.pop(task_id, [])
            return list(items)

    def queue(self, task_id, message, token):
        fingerprint = json.dumps(message or '', ensure_ascii=False)
        with self.lock, self.db() as db:
            old = db.execute('SELECT * FROM commands WHERE token=?', (token,)).fetchone()
            if old:
                if old['task_id'] != task_id or old['fingerprint'] != fingerprint:
                    raise HTTPException(409, '请求编号冲突')
                return self.get(task_id)
            t = self.get(task_id)
            if t['status'] not in TERMINAL:
                raise HTTPException(409, '任务正在运行或排队')
            if t['status'] == 'needs_review':
                raise HTTPException(409, '上次执行状态待核对，请先在原版核对并取消该任务，再显式继续')
            if t['status'] != 'draft' and not message:
                raise HTTPException(400, '继续任务时请填写补充要求，避免重复执行')
            db.execute('INSERT INTO commands VALUES(?,?,?,?)', (token, task_id, 'run', fingerprint))
            db.execute("UPDATE tasks SET status='queued',message=?,run_token=?,request_id=NULL,final='',error='',updated_at=? WHERE id=?", (message or t['prompt'], token, now(), task_id))
        self.event(task_id, 'state', content='任务已排队')
        self.mirror(task_id)
        self.wake.set()
        return self.get(task_id)

    def cancel(self, task_id):
        with self.lock:
            t = self.get(task_id)
            if t['status'] in ('draft', 'queued'):
                self.update(task_id, status='cancelled')
            elif t['status'] in ('running', 'cancelling', 'needs_review'):
                # Keep a running slot until executor reaches a checkpoint.
                self.update(task_id, status='cancelling')
                if not self.use_local_coding(t):
                    try:
                        self.cow.post('/cancel', {'session_id': t['session_id'], 'request_id': t['request_id'] or '', 'agent_id': t['agent_id']})
                        if t['status'] == 'needs_review':
                            self.update(task_id, status='needs_review', error='已请求取消，但尚无终止回执；保持占位，请到原版核对。')
                    except Exception:
                        self.update(task_id, status='needs_review', error='取消结果待确认，请在 CowAgent 原版核对。')
            self.event(task_id, 'state', content='收到停止请求；已产生的文件和外部操作保留')
        self.wake.set()
        return self.get(task_id)

    def coding_runner_mode(self):
        mode = os.environ.get('COWORK_CODING_RUNNER', 'auto').strip().lower()
        if mode == 'auto':
            from coding_runner import get_preferred_runner
            if getattr(self, 'dsh_command_override', None):
                return 'dsh'
            return get_preferred_runner(self.data)
        return mode

    def use_local_coding(self, task):
        return task['kind'] == 'coding' and self.coding_runner_mode() in ('dsh', 'claude', 'codex', 'local')

    def set_archived(self, task_id, archived: bool):
        with self.lock:
            t = self.get(task_id)
            if archived and t['status'] in ('running', 'queued', 'cancelling'):
                raise HTTPException(409, '执行中的任务暂不能归档')
            self.update(task_id, archived=1 if archived else 0)
        return self.get(task_id)

    def reconcile(self, task_id, confirmed=False):
        with self.lock:
            t = self.get(task_id)
            if t['status'] != 'needs_review':
                raise HTTPException(409, '仅待核对任务需要此操作')
            if any(th.is_alive() and th.name == task_id for th in self.threads):
                raise HTTPException(409, '旧执行线程仍在处理，请稍后核对')
            # Reuse retained upstream events. Never resend the original command.
            final = None
            if t['request_id']:
                try:
                    with requests.get(self.cow.base + '/stream', params={'request_id': t['request_id']}, stream=True, timeout=(3, 3)) as response:
                        response.raise_for_status()
                        for raw in response.iter_lines(chunk_size=1):
                            if raw.startswith(b'data: '):
                                e = json.loads(raw[6:])
                                if e.get('type') == 'done':
                                    final = e.get('content', '')
                                    break
                                if e.get('type') in ('resync_required', 'stream_end', 'error'):
                                    break
                except (requests.RequestException, ValueError):
                    pass
            if final is not None:
                self.update(task_id, status='completed', final=final, error='已从上游保留结果恢复。')
                self.event(task_id, 'state', content='核对上游完成回执后恢复')
            elif confirmed:
                # A human explicitly checked the original CowAgent execution. Invalidate
                # generation before reopening capacity; this is not a cancel ACK.
                self.update(task_id, status='cancelled', run_token=uuid.uuid4().hex, error='用户确认上游已结束；已保留原请求与产物。')
                self.event(task_id, 'state', content='用户手动确认已在原版核对执行结束，解除占位')
            else:
                raise HTTPException(409, '尚未读到完成回执。请到原版确认执行已结束，再使用“确认已结束”。')
        self.wake.set()
        return self.get(task_id)

    def prepare(self, t):
        if t['kind'] == 'chat':
            # Main assistant follows the existing default CowAgent identity and
            # its memory. Dedicated job agents never borrow this conversation.
            self.cow.post('/api/sessions/' + t['session_id'] + '/settings', {'agent_id': t['agent_id'], 'permission': 'workspace-write', 'members': []})
            return None
        root = self.data / 'workers' / t['id']
        with self.provision_lock:
            if not t['provisioned']:
                # Reconcile previous uncertain provision receipt instead of cloning twice.
                r = requests.get(self.cow.base + '/api/agents', timeout=15)
                r.raise_for_status()
                roster = r.json()
                if roster.get('status') != 'success':
                    raise RuntimeError('读取执行后端目录失败')
                # Agent snapshot schema is a list under agents.
                existing = next((a for a in roster.get('agents', []) if a['id'] == t['agent_id']), None)
                if existing:
                    if Path(existing['workspace']).resolve() != root.resolve():
                        raise RuntimeError('执行目录与已登记目录不一致')
                else:
                    self.cow.post('/api/agents', {'action': 'create', 'id': t['agent_id'], 'name': '个人助理执行器', 'workspace': str(root), 'description': f"工作台任务 {t['id']}，{t['kind']}", 'skills': [], 'knowledge': [], 'knowledge_mode': 'own', 'revision': roster.get('revision')})
                (root / 'outputs').mkdir(parents=True, exist_ok=True)
                atomic_text(root / 'USER.md', '# 任务上下文\n\n只使用本任务明确提供的信息。\n')
                atomic_text(root / 'TASK.md', '# 当前任务\n\n' + t['prompt'] + '\n')
                # Per-worker memory starts empty; no default Agent memory is cloned.
                atomic_text(root / 'RULE.md', '# 执行边界\n\n你是唯一主助理的后台执行单元，不向用户另立身份。仅处理当前任务。\n只在本工作区 outputs/ 写入产物。不要读取其他任务、配置、凭据或用户目录。\n不修改共享记忆和知识库；需要更新时在最终结果提出建议。\n不自动 git commit、push 或部署。不要创建定时任务或调用其他 Agent。\n任务涉及代码时先检查和测试，明确未验证项。\n')
                self.update(t['id'], provisioned=1)
            self.cow.post('/api/sessions/' + t['session_id'] + '/settings', {'agent_id': t['agent_id'], 'permission': 'workspace-write', 'members': []})
        return root

    def start(self):
        with self.lock, self.db() as db:
            db.execute("UPDATE tasks SET status='needs_review',error='工作台重启；上次执行结果待核对，未自动重发。',updated_at=? WHERE status IN ('running','cancelling')", (now(),))
        for t in self.tasks():
            self.mirror(t['id'])
        self.scheduler = threading.Thread(target=self.loop, daemon=True, name='cowork-scheduler')
        self.scheduler.start()

    def stop(self):
        self.stopping.set()
        self.wake.set()
        if self.scheduler:
            self.scheduler.join(timeout=3)
        # Do not blindly cancel/replay upstream operations on server shutdown.

    def loop(self):
        while not self.stopping.is_set():
            launch = []
            with self.lock, self.db() as db:
                # needs_review conservatively consumes capacity until explicitly reconciled.
                active = db.execute("SELECT COUNT(*) FROM tasks WHERE status IN ('running','cancelling','needs_review')").fetchone()[0]
                queued = db.execute("SELECT id FROM tasks WHERE status='queued' ORDER BY updated_at LIMIT ?", (max(0, MAX_PARALLEL-active),)).fetchall()
                for row in queued:
                    db.execute("UPDATE tasks SET status='running',updated_at=? WHERE id=? AND status='queued'", (now(), row['id']))
                    launch.append(row['id'])
            for task_id in launch:
                thread = threading.Thread(target=self.run, args=(task_id,), daemon=True, name=task_id)
                self.threads.add(thread)
                thread.start()
            self.wake.wait(1)
            self.wake.clear()

    def run(self, task_id):
        accepted = False
        generation = self.get(task_id)['run_token']
        def finish(**values):
            with self.lock:
                if self.get(task_id)['run_token'] == generation:
                    self.update(task_id, **values)
        try:
            t = self.get(task_id)
            if self.use_local_coding(t):
                from coding_runner import (
                    run_dsh_coding_task,
                    run_external_cli_coding_task,
                    run_local_coding_task,
                    run_verified_coding_pipeline,
                )
                worker_dir = self.data / 'workers' / task_id
                llm_override = getattr(self, 'coding_llm_call', None)
                dsh_override = getattr(self, 'dsh_command_override', None)
                mode = self.coding_runner_mode()
                task_role = t.get('role') or 'implement'
                task_pipeline = bool(t.get('pipeline'))
                try:
                    task_scopes = json.loads(t.get('scope_paths') or '[]')
                    if not isinstance(task_scopes, list):
                        task_scopes = []
                except ValueError:
                    task_scopes = []
                ws_key = f'local:{task_id}' if (mode == 'local' or llm_override is not None) else 'dsh-inbox'
                cancel_cb = lambda: self.stopping.is_set() or self.get(task_id)['status'] == 'cancelling' or self.get(task_id)['run_token'] != generation
                cli_abort_cb = lambda: cancel_cb() or self.is_interrupted(task_id)
                event_cb = lambda kind, payload: self.event(task_id, kind, **payload)
                policies = self.tool_policies()
                approval_cb = lambda tname, targs, reason: self._request_approval(task_id, tname, targs, reason)
                self.branch_locks.acquire(task_id, ws_key, role=task_role, scope_paths=task_scopes)
                try:
                    if mode in ('dsh', 'claude', 'codex') and llm_override is None:
                        active_prompt = t['message']
                        outcome = None
                        for cli_pass in range(4):
                            interrupted_only = False
                            try:
                                if mode == 'dsh':
                                    outcome = run_dsh_coding_task(
                                        task_id=task_id,
                                        title=t['title'],
                                        prompt=active_prompt,
                                        worker_dir=worker_dir,
                                        on_event=event_cb,
                                        is_cancelled=cli_abort_cb,
                                        dsh_command=dsh_override,
                                    )
                                else:
                                    outcome = run_external_cli_coding_task(
                                        runner_id=mode,
                                        task_id=task_id,
                                        title=t['title'],
                                        prompt=active_prompt,
                                        worker_dir=worker_dir,
                                        on_event=event_cb,
                                        is_cancelled=cli_abort_cb,
                                    )
                            except RuntimeError:
                                if self.is_interrupted(task_id) and not cancel_cb():
                                    interrupted_only = True
                                else:
                                    raise
                            if cancel_cb():
                                break
                            pending_steers = self._pop_steers(task_id)
                            if not pending_steers:
                                break
                            steer_body = '\n'.join(f'- {s}' for s in pending_steers)
                            tag = '收到打断纠偏，正带新指令续接会话重跑…' if interrupted_only else '收到排队纠偏，自动续接同会话执行…'
                            self.event(task_id, 'state', content=tag)
                            active_prompt = f'用户实时补充纠偏指令：\n{steer_body}\n\n请基于当前工作区现状继续执行上述调整。'
                        if outcome is None:
                            raise RuntimeError('用户已停止任务')
                    else:
                        if task_pipeline:
                            outcome = run_verified_coding_pipeline(
                                task_id=task_id,
                                title=t['title'],
                                prompt=t['message'],
                                worker_dir=worker_dir,
                                on_event=event_cb,
                                is_cancelled=cancel_cb,
                                llm_call=llm_override,
                                scope_paths=task_scopes,
                                steer_queue=lambda: self._pop_steers(task_id),
                                tool_policies=policies,
                                approval_handler=approval_cb,
                            )
                        else:
                            pkt = TaskPacket(
                                task_id=task_id,
                                role=task_role,
                                goal=t['message'],
                                scope_paths=task_scopes,
                            )
                            outcome = run_local_coding_task(
                                task_id=task_id,
                                title=t['title'],
                                prompt=t['message'],
                                worker_dir=worker_dir,
                                on_event=event_cb,
                                is_cancelled=cancel_cb,
                                llm_call=llm_override,
                                role=task_role,
                                task_packet=pkt,
                                steer_queue=lambda: self._pop_steers(task_id),
                                tool_policies=policies,
                                approval_handler=approval_cb,
                            )
                finally:
                    self.branch_locks.release(task_id)
                state = 'cancelled' if self.get(task_id)['status'] == 'cancelling' else 'completed'
                self.event(task_id, 'reply', content=outcome.summary)
                finish(status=state, final=outcome.summary)
                return
            self.event(task_id, 'state', content='正在连接主助理' if t['kind'] == 'chat' else '正在准备独立执行上下文')
            self.prepare(t)
            current = self.get(task_id)
            if current['status'] != 'running' or current['run_token'] != t['run_token']:
                if current['status'] == 'cancelling':
                    self.update(task_id, status='cancelled')
                return
            prompt = (f"任务 {task_id}；类型 {t['kind']}；领域 {t['domain']}。你代表同一个个人助理。\n"
                      '仅处理下面的当前任务，不访问其他任务或任何配置、密钥。只在当前工作区 outputs/ 内生成文件。'
                      '禁止自动提交、推送或部署；不要修改长期记忆或创建定时任务。需要共享资料时先说明所需路径，不自行跨目录读取。\n\n' + t['message'])
            if t['kind'] == 'chat':
                prompt = ('你是用户唯一的个人助理。请直接回应本条消息，延续当前主对话。'
                          '后台工作任务拥有独立上下文；你尚未接通自动创建工作台任务的工具，'
                          '需要并行执行时请说明可在工作页新建任务，不声称已经分派。'
                          '不自动创建定时提醒、提交代码或部署。\n\n' + t['message'])
            # Serialize cancel vs dispatch; never resend /message after an uncertain result.
            with self.lock:
                current = self.get(task_id)
                if current['status'] != 'running' or current['run_token'] != t['run_token']:
                    if current['status'] == 'cancelling':
                        self.update(task_id, status='cancelled')
                    return
                accepted = True  # even a timeout may have reached CowAgent
                receipt = self.cow.post('/message', {'session_id': t['session_id'], 'agent_id': t['agent_id'], 'message': prompt, 'stream': True, 'lang': 'zh'})
                rid = receipt.get('request_id')
                if not rid:
                    self.update(task_id, status='completed', final=receipt.get('inline_reply', ''))
                    return
                self.update(task_id, request_id=rid)
            self.event(task_id, 'state', content='模型执行中，关闭页面后后端继续')
            cursor = 0
            deadline = time.monotonic() + 600
            while time.monotonic() < deadline and not self.stopping.is_set():
                try:
                    with self.cow.stream(rid, cursor) as stream:
                        stream.raise_for_status()
                        for raw in stream.iter_lines(chunk_size=1):
                            if self.stopping.is_set():
                                return
                            if self.get(task_id)['run_token'] != generation:
                                return
                            if time.monotonic() > deadline:
                                raise TimeoutError('任务超时')
                            if not raw.startswith(b'data: '):
                                continue
                            e = json.loads(raw[6:])
                            seq = e.get('seq')
                            if seq:
                                cursor = max(cursor, seq)
                            kind = e.get('type')
                            key = f'{rid}:{seq}' if seq else None
                            if kind == 'reasoning':
                                continue
                            if kind in ('tool_start', 'tool_end', 'tool_progress'):
                                self.event(task_id, kind, upstream_key=key, tool=e.get('tool'), arguments=e.get('arguments'), status=e.get('status'), content=str(e.get('result') or e.get('content') or '')[:6000])
                            elif kind == 'done':
                                self.event(task_id, 'reply', upstream_key=key, content=e.get('content', ''))
                                state = 'cancelled' if self.get(task_id)['status'] == 'cancelling' else 'completed'
                                finish(status=state, final=e.get('content', ''))
                                return
                            elif kind in ('error', 'resync_required'):
                                raise RuntimeError('执行流状态待核对：' + str(e.get('message') or e.get('reason') or e.get('content') or kind)[:350])
                            elif kind == 'stream_end':
                                state = 'cancelled' if self.get(task_id)['status'] == 'cancelling' else 'needs_review'
                                finish(status=state, error='执行流已结束；未收到完整结果。')
                                return
                    # Stream close without terminal receipt: replay from cursor, not message.
                except (requests.ConnectionError, requests.Timeout):
                    self.event(task_id, 'state', content='执行流连接中断，尝试读取已有结果，不重发任务')
                    self.stopping.wait(2)
            if self.stopping.is_set():
                return
            self.cow.post('/cancel', {'session_id': t['session_id'], 'agent_id': t['agent_id'], 'request_id': rid})
            finish(status='needs_review', error='超过执行时间，已请求停止，请核对结果。')
        except Exception as exc:
            # Never send raw HTTP response bodies/headers or config values to the UI.
            message = str(exc)[:500]
            if isinstance(exc, requests.RequestException):
                message = 'CowAgent 连接或请求失败，请检查原版服务和登录状态。'
            self.event(task_id, 'error', content=message)
            finish(status='needs_review' if accepted else 'failed', error=message)
        finally:
            self.threads.discard(threading.current_thread())
            self.wake.set()

    def dsh_inbox_dir(self):
        return Path(os.environ.get('COWORK_DSH_WORKSPACE') or (self.data / 'dsh-inbox')).resolve()

    def upsert_relay_task(self, task_id, title, prompt, status, final='', error='', event_type=None, event_content=None):
        ts = now()
        with self.lock, self.db() as db:
            row = db.execute('SELECT id FROM tasks WHERE id=?', (task_id,)).fetchone()
            if not row:
                db.execute(
                    'INSERT INTO tasks(id,title,prompt,kind,domain,status,created_at,updated_at,session_id,agent_id,final,error) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)',
                    (task_id, title or f'手机电脑任务 {task_id}', prompt or '', 'coding', 'projects', status, ts, ts, 'relay-' + task_id, 'relay-' + task_id, final or '', error or ''),
                )
            else:
                db.execute(
                    'UPDATE tasks SET title=COALESCE(NULLIF(?, ""), title), prompt=COALESCE(NULLIF(?, ""), prompt), status=?, final=?, error=?, updated_at=? WHERE id=?',
                    (title or '', prompt or '', status, final or '', error or '', ts, task_id),
                )
        if event_type and event_content:
            self.event(task_id, event_type, content=event_content)
        self.mirror(task_id)

    def import_existing_dsh_inbox_tasks(self):
        tasks_root = self.dsh_inbox_dir() / 'tasks'
        workers_root = self.data / 'workers'
        ids = set()
        if tasks_root.is_dir():
            ids.update(p.name for p in tasks_root.iterdir() if p.is_dir() and p.name.startswith('wb_'))
        if workers_root.is_dir():
            ids.update(p.name for p in workers_root.iterdir() if p.is_dir() and p.name.startswith('wb_'))
        for tid in sorted(ids):
            tdir = tasks_root / tid
            out_dir = workers_root / tid / 'outputs'
            files = sorted([p.name for p in tdir.iterdir() if p.is_file()]) if tdir.is_dir() else []
            inferred_title = ''
            readme = tdir / 'README.md'
            if readme.is_file():
                for line in readme.read_text(encoding='utf-8', errors='replace').splitlines():
                    if line.strip().startswith('#'):
                        inferred_title = line.strip().lstrip('#').strip()[:60]
                        break
            if not inferred_title and files:
                primary = next((f for f in files if not f.lower().startswith('test')), files[0])
                inferred_title = f'电脑任务 · {primary}'
            if not inferred_title:
                inferred_title = f'手机派发任务 · {tid[-6:]}'
            summary_file = out_dir / 'summary.md'
            summary = summary_file.read_text(encoding='utf-8', errors='replace').strip() if summary_file.is_file() else ''
            if not summary:
                summary = (f'产出文件：\n' + '\n'.join(f'- `{f}`' for f in files[:20])) if files else '任务已完成（未生成独立文件）。'
            with self.db() as db:
                row = db.execute('SELECT title FROM tasks WHERE id=?', (tid,)).fetchone()
                if row and not str(row['title']).startswith('手机派发任务（wb_'):
                    continue
            self.upsert_relay_task(
                tid,
                title=inferred_title,
                prompt=f'手机端经同账号云中继派发至本机执行（目录：{tdir}）',
                status='completed',
                final=summary,
            )

    def detail(self, task_id):
        t = self.get(task_id)
        with self.db() as db:
            events = [dict(id=r['id'], type=r['type'], created_at=r['created_at'], **json.loads(r['payload'])) for r in db.execute('SELECT * FROM events WHERE task_id=? ORDER BY id DESC LIMIT 500', (task_id,))]
        files = list_files(self.data / 'workers' / task_id / 'outputs')
        for f in files:
            f['path'] = 'outputs/' + f['path']
        ws_dir = self.dsh_inbox_dir() / 'tasks' / task_id
        if ws_dir.is_dir():
            for f in list_files(ws_dir):
                f['path'] = 'workspace/' + f['path']
                files.append(f)
        artifacts = self.read_coding_artifacts(task_id)
        return {
            'task': t,
            'events': list(reversed(events)),
            'files': files,
            'artifacts': artifacts,
            'pending_approvals': self.list_approvals(task_id),
        }

    def read_coding_artifacts(self, task_id):
        outputs = self.data / 'workers' / task_id / 'outputs'
        meta_path = outputs / 'artifacts.json'
        if not meta_path.is_file():
            return None
        try:
            meta = json.loads(meta_path.read_text(encoding='utf-8'))
        except Exception:
            meta = {}
        diff_path = outputs / 'changes.diff'
        log_path = outputs / 'test.log'
        diff_text = diff_path.read_text(encoding='utf-8', errors='replace')[:80_000] if diff_path.is_file() else ''
        test_log = log_path.read_text(encoding='utf-8', errors='replace')[:40_000] if log_path.is_file() else ''
        return {
            'workspace': meta.get('workspace', f'workers/{task_id}/workspace'),
            'role': meta.get('role', 'implement'),
            'changed_files': meta.get('changed_files', []),
            'tests_passed': meta.get('tests_passed'),
            'compaction_stats': meta.get('compaction_stats') or {},
            'hook_events_count': meta.get('hook_events_count', 0),
            'diff': diff_text.strip(),
            'test_log': test_log.strip(),
        }

    def file_path(self, task_id, rel):
        self.get(task_id)
        if rel.startswith('outputs/'):
            return safe_path(self.data / 'workers' / task_id / 'outputs', rel[len('outputs/'):])
        if rel.startswith('workspace/'):
            return safe_path(self.dsh_inbox_dir() / 'tasks' / task_id, rel[len('workspace/'):])
        raise HTTPException(400, '仅允许查看本任务 outputs 或 workspace 产物')

    def library_path(self, rel):
        if not rel.endswith('.md'):
            raise HTTPException(400, '资料编辑仅支持 Markdown')
        if rel.split('/')[0].casefold() == 'tasks':
            raise HTTPException(400, '任务记录由执行状态生成，请通过任务界面操作')
        return safe_path(self.library, rel)

    def save(self, path, content, revision):
        if len(content.encode('utf-8')) > MAX_TEXT:
            raise HTTPException(413, '文本内容过大')
        with self.lock:
            actual = text_snapshot(path)['revision'] if path.exists() else None
            if actual != revision:
                raise HTTPException(409, '文件已变化，请重新读取后保存')
            atomic_text(path, content)
        return text_snapshot(path)


class NewTask(BaseModel):
    title: str = Field(min_length=1, max_length=160)
    prompt: str = Field(min_length=1, max_length=16000)
    kind: str = 'general'
    domain: str = 'projects'
    request_id: str | None = Field(default=None, max_length=128)
    role: str = Field(default='implement', max_length=32)
    scope_paths: list[str] = Field(default_factory=list)
    pipeline: bool = False


class SteerTask(BaseModel):
    message: str = Field(min_length=1, max_length=4000)
    mode: str = Field(default='queue', max_length=16)


class ToolPermissionsUpdate(BaseModel):
    policies: dict[str, str] = Field(default_factory=dict)
    firecrawl_base_url: str | None = Field(default=None, max_length=512)
    firecrawl_api_key: str | None = Field(default=None, max_length=512)
    clear_firecrawl_key: bool = False


class ApprovalDecision(BaseModel):
    decision: str = Field(min_length=3, max_length=16)


class RunTask(BaseModel):
    message: str | None = Field(default=None, max_length=16000)
    request_id: str | None = Field(default=None, max_length=128)


class ChatMessage(BaseModel):
    message: str = Field(min_length=1, max_length=16000)
    request_id: str | None = Field(default=None, max_length=128)


class ReconcileTask(BaseModel):
    confirmed_stopped: bool = False


class SaveFile(BaseModel):
    path: str
    content: str = Field(max_length=MAX_TEXT)
    revision: str | None = None


class PairClaim(BaseModel):
    code: str = Field(min_length=6, max_length=12)


class RelayLoginBody(BaseModel):
    username: str = Field(min_length=3, max_length=64)
    password: str = Field(min_length=6, max_length=256)
    endpoint: str | None = Field(default=None, max_length=512)


class ToggleBody(BaseModel):
    enabled: bool


class WebSearchBody(BaseModel):
    query: str = Field(min_length=1, max_length=256)
    limit: int = Field(default=5, ge=1, le=8)


class ConnectorConfigUpdate(BaseModel):
    policies: dict[str, str] | None = None
    allowed_roots: list[str] | None = None


class ConnectorInvokeBody(BaseModel):
    action: str = Field(min_length=1, max_length=64)
    args: dict = Field(default_factory=dict)
    source: str = Field(default='desktop', max_length=32)
    non_blocking: bool = False


class RagSearchBody(BaseModel):
    query: str = Field(min_length=1, max_length=512)
    top_k: int = Field(default=6, ge=1, le=15)
    source_type: str = Field(default='', max_length=32)


class RagReindexBody(BaseModel):
    force: bool = False
    sync: bool = False


class RagConfigUpdate(BaseModel):
    include_whitelist: bool | None = None
    include_library: bool | None = None
    include_tasks: bool | None = None
    embedding_base_url: str | None = Field(default=None, max_length=512)
    embedding_model: str | None = Field(default=None, max_length=160)
    embedding_api_key: str | None = Field(default=None, max_length=512)
    clear_embedding_key: bool = False


class CardUpsertBody(BaseModel):
    id: str | None = Field(default=None, max_length=80)
    template_id: str | None = Field(default=None, max_length=64)
    title: str = Field(default='', max_length=160)
    kind: str = Field(default='a2ui', max_length=16)
    spec: dict = Field(default_factory=dict)
    html: str = Field(default='', max_length=131072)
    state: dict | None = None
    source: str = Field(default='desktop', max_length=32)
    source_ref: str = Field(default='', max_length=160)
    pinned: bool = True
    sync_cloud: bool = False


class CardEventBody(BaseModel):
    type: str = Field(min_length=1, max_length=32)
    payload: dict = Field(default_factory=dict)
    source: str = Field(default='desktop', max_length=32)
    task_id: str | None = Field(default=None, max_length=80)


_SINGLE_INSTANCE_LOCK_FH = None


def _acquire_single_instance_lock(data_dir: Path) -> bool:
    global _SINGLE_INSTANCE_LOCK_FH
    data_dir.mkdir(parents=True, exist_ok=True)
    lock_path = data_dir / 'workbench.lock'
    fh = lock_path.open('a+', encoding='utf-8')
    try:
        if os.name == 'nt':
            import msvcrt
            msvcrt.locking(fh.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        fh.close()
        return False
    _SINGLE_INSTANCE_LOCK_FH = fh
    return True


def _upload_bytes_to_phone(service, name: str, raw: bytes, mime: str = 'application/octet-stream', note: str = ''):
    import socket
    from urllib.parse import quote
    from relay_worker import load_session
    sess = load_session(service.data / 'account-session.json')
    if not sess:
        raise HTTPException(400, '尚未登录云账号，无法传送文件到手机')
    clean_name = Path(name.replace('\\', '/')).name.strip() or 'file.bin'
    clean_name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', '_', clean_name)[:120]
    if not raw:
        raise HTTPException(400, '文件内容为空')
    if len(raw) > 15 * 1024 * 1024:
        raise HTTPException(413, '单个文件不能超过 15 MB')
    outbox = service.data / 'assistant-outbox'
    outbox.mkdir(parents=True, exist_ok=True)
    try:
        (outbox / clean_name).write_bytes(raw)
    except OSError:
        pass
    url = sess['endpoint'].rstrip('/') + '/workbench/files'
    resp = requests.post(
        url,
        data=raw,
        headers={
            'Authorization': f"Bearer {sess['token']}",
            'Content-Type': mime or 'application/octet-stream',
            'X-File-Name': quote(clean_name, safe=''),
            'X-File-Mime': mime or 'application/octet-stream',
            'X-Source-Host': socket.gethostname(),
            'X-File-Note': quote(note[:120], safe=''),
        },
        timeout=60,
    )
    data = resp.json() if resp.content else {}
    if not resp.ok or not data.get('ok'):
        raise HTTPException(resp.status_code if resp.status_code >= 400 else 502, data.get('message') or '上传文件到手机失败')
    return data


def make_app(service=None, lan=False, token=None, enable_embedded_services=None):
    @asynccontextmanager
    async def lifespan(app):
        app.state.service = service or Workbench()
        app.state.service.start()
        app.state.connectors = getattr(app.state.service, 'connectors', None) or DesktopConnectorManager(app.state.service.data, workspace=WORKSPACE)
        app.state.service.connectors = app.state.connectors
        app.state.connectors.set_upload_callback(lambda name, raw, mime, note: _upload_bytes_to_phone(app.state.service, name, raw, mime, note))
        app.state.rag = getattr(app.state.service, 'rag', None) or LocalRagIndex(
            app.state.service.data,
            workbench=app.state.service,
            connectors=app.state.connectors,
        )
        app.state.service.rag = app.state.rag
        app.state.connectors.set_rag_index(app.state.rag)
        app.state.cards = getattr(app.state.service, 'cards', None) or InteractiveCardStore(app.state.service.data)
        app.state.service.cards = app.state.cards
        app.state.connectors.set_card_store(app.state.cards)
        embed = (
            bool(enable_embedded_services)
            if enable_embedded_services is not None
            else (os.environ.get('COWORK_EMBEDDED_SERVICES') == '1')
        )
        app.state.embedded_services = bool(embed and not lan)
        app.state.relay = RelayManager(app.state.service, connectors=app.state.connectors)
        app.state.lan_gateway = LanGatewayManager(app.state.service.data)
        if app.state.embedded_services:
            app.state.relay.start()
            app.state.lan_gateway.start()
        try:
            yield
        finally:
            app.state.lan_gateway.stop()
            app.state.relay.stop()
            app.state.connectors.stop()
            app.state.service.stop()

    app = FastAPI(lifespan=lifespan)

    @app.middleware('http')
    async def loopback_guard(request: Request, call_next):
        host = request.headers.get('host', '')
        hostname = urlparse('http://' + host).hostname or ''
        loopback_host = hostname in ('localhost', '127.0.0.1', '::1', '10.0.2.2')
        private_host = False
        try:
            private_host = ipaddress.ip_address(hostname).is_private
        except ValueError:
            pass
        if not (loopback_host or (lan and private_host)):
            return JSONResponse({'error': '请使用本机或局域网地址'}, status_code=403)
        if lan and request.url.path.startswith('/api/'):
            expected = token or ''
            auth = request.headers.get('authorization', '')
            if not expected or not hmac.compare_digest(auth.encode(), ('Bearer ' + expected).encode()):
                return JSONResponse({'error': '请在手机设置中填写电脑连接令牌'}, status_code=401)
        is_binary_upload = request.method == 'POST' and request.url.path == '/api/phone-files/upload'
        if request.method not in ('GET', 'HEAD', 'OPTIONS'):
            origin = request.headers.get('origin')
            if origin and urlparse(origin).netloc != host:
                return JSONResponse({'error': '请在工作台页面内操作'}, status_code=403)
            if request.headers.get('sec-fetch-site') == 'cross-site':
                return JSONResponse({'error': '跨站请求已阻止'}, status_code=403)
            if not is_binary_upload and request.method != 'DELETE' and 'application/json' not in request.headers.get('content-type', ''):
                return JSONResponse({'error': '请使用 JSON 请求'}, status_code=415)
        max_len = 15 * 1024 * 1024 if is_binary_upload else 2 * MAX_TEXT
        if request.headers.get('content-length', '').isdigit() and int(request.headers['content-length']) > max_len:
            return JSONResponse({'error': '请求过大（单文件上限 15 MB）' if is_binary_upload else '请求过大'}, status_code=413)
        response = await call_next(request)
        if request.url.path == '/' or request.url.path.startswith('/static/'):
            response.headers['Cache-Control'] = 'no-store'
        response.headers['X-Content-Type-Options'] = 'nosniff'
        response.headers['Content-Security-Policy'] = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; frame-src 'self'; child-src 'self'; frame-ancestors 'self' http://127.0.0.1:49571"
        return response

    @app.exception_handler(HTTPException)
    async def http_error(request, exc):
        return JSONResponse({'error': str(exc.detail)}, status_code=exc.status_code)

    def svc(request):
        return request.app.state.service

    @app.get('/')
    def home():
        return FileResponse(APP_ROOT / 'static' / 'index.html')

    @app.get('/connect')
    def connect_page():
        return FileResponse(APP_ROOT / 'static' / 'connect.html')

    pair_lock = threading.Lock()
    pair_state = {'code': '', 'expires_at': 0.0, 'attempts': 0}

    def lan_addresses():
        import socket
        ips = set()
        for entry in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = entry[4][0]
            if ipaddress.ip_address(ip).is_private and not ip.startswith('127.'):
                ips.add(ip)
        return ['http://' + ip + ':9901' for ip in sorted(ips)]

    @app.get('/api/connection')
    def connection():
        # Only loopback workbench exposes pairing information. The LAN gateway
        # deliberately blocks this endpoint and never forwards its own token.
        from mobile_gateway import mobile_token
        return JSONResponse({'token': mobile_token(), 'addresses': lan_addresses(), 'note': '选择电脑当前 Wi-Fi 对应地址；仅同一局域网。'}, headers={'Cache-Control': 'no-store'})

    @app.post('/api/pair/start')
    def pair_start():
        import secrets
        code = f'{secrets.randbelow(1_000_000):06d}'
        with pair_lock:
            pair_state['code'] = code
            pair_state['expires_at'] = time.monotonic() + 300.0
            pair_state['attempts'] = 0
        return JSONResponse({'code': code, 'expires_in': 300, 'addresses': lan_addresses()}, headers={'Cache-Control': 'no-store'})

    @app.post('/api/pair/claim')
    def pair_claim(body: PairClaim, request: Request):
        import socket
        from mobile_gateway import mobile_token
        candidate = body.code.strip()
        with pair_lock:
            active_code = pair_state['code']
            if not active_code or time.monotonic() > pair_state['expires_at']:
                pair_state['code'] = ''
                raise HTTPException(401, '配对码不存在或已过期，请在电脑端重新生成')
            if pair_state['attempts'] >= 5:
                pair_state['code'] = ''
                raise HTTPException(429, '配对码尝试次数过多已失效，请在电脑端重新生成')
            if not hmac.compare_digest(candidate.encode(), active_code.encode()):
                pair_state['attempts'] += 1
                raise HTTPException(401, '配对码错误')
            pair_state['code'] = ''
            pair_state['expires_at'] = 0.0
            pair_state['attempts'] = 0
        return JSONResponse(
            {
                'token': mobile_token(),
                'host': socket.gethostname(),
                'coding_runner': svc(request).coding_runner_mode(),
            },
            headers={'Cache-Control': 'no-store'},
        )

    @app.get('/api/runners')
    def runners_get(request: Request):
        from coding_runner import detect_available_runners, get_preferred_runner
        return {
            'available': detect_available_runners(),
            'active': svc(request).coding_runner_mode(),
            'preferred': get_preferred_runner(svc(request).data),
        }

    @app.post('/api/runners')
    async def runners_set(request: Request):
        from coding_runner import detect_available_runners, set_preferred_runner
        body = await request.json()
        runner_id = str((body or {}).get('runner') or '').strip().lower()
        try:
            active = set_preferred_runner(runner_id, svc(request).data)
        except ValueError as exc:
            raise HTTPException(400, str(exc))
        return {'active': active, 'available': detect_available_runners()}

    @app.post('/api/tasks/{task_id}/archive')
    async def archive_task(task_id: str, request: Request):
        body = await request.json()
        archived = bool((body or {}).get('archived', True))
        return svc(request).set_archived(task_id, archived)

    @app.post('/api/tasks/{task_id}/open-folder')
    def open_task_folder(task_id: str, request: Request):
        import subprocess
        service = svc(request)
        service.get(task_id)
        ws = service.dsh_inbox_dir() / 'tasks' / task_id
        target = ws if ws.is_dir() else service.dsh_inbox_dir()
        target.mkdir(parents=True, exist_ok=True)
        if os.name == 'nt':
            subprocess.Popen(['explorer.exe', str(target)])
        return {'ok': True, 'path': str(target)}

    @app.get('/api/health')
    def health(request: Request):
        import socket
        mode = svc(request).coding_runner_mode()
        relay_st = request.app.state.relay.status_view()
        lan_st = request.app.state.lan_gateway.status_view()
        return {
            'status': 'ok',
            'host': socket.gethostname(),
            'execution': f'{mode}+cowagent',
            'coding_runner': mode,
            'isolation': 'dsh workspace-write + per-task git workspace' if mode == 'dsh' else 'per-task git workspace; not OS sandbox',
            'unified': True,
            'relay_status': relay_st['status'],
            'lan_running': lan_st['running'],
        }

    def _connectivity_payload(request: Request) -> dict:
        import socket
        return {
            'relay': request.app.state.relay.status_view(),
            'lan': request.app.state.lan_gateway.status_view(lan_addresses()),
            'host': socket.gethostname(),
            'embedded': bool(getattr(request.app.state, 'embedded_services', False)),
        }

    @app.get('/api/connectivity')
    def connectivity_get(request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端访问')
        return _connectivity_payload(request)

    @app.post('/api/relay/login')
    def relay_login(body: RelayLoginBody, request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端操作')
        try:
            request.app.state.relay.login(
                body.username,
                body.password,
                endpoint=(body.endpoint or RELAY_DEFAULT_ENDPOINT),
            )
        except ValueError as exc:
            raise HTTPException(400, str(exc))
        except RuntimeError as exc:
            raise HTTPException(401, str(exc))
        except Exception as exc:
            raise HTTPException(502, f'云账号登录失败：{str(exc)[:140]}')
        if getattr(request.app.state, 'embedded_services', False):
            request.app.state.relay.start()
        return _connectivity_payload(request)

    @app.post('/api/relay/logout')
    def relay_logout(request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端操作')
        request.app.state.relay.logout()
        return _connectivity_payload(request)

    @app.post('/api/relay/toggle')
    def relay_toggle(body: ToggleBody, request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端操作')
        request.app.state.relay.set_enabled(body.enabled)
        if body.enabled and getattr(request.app.state, 'embedded_services', False):
            request.app.state.relay.start()
        return _connectivity_payload(request)

    @app.post('/api/lan/toggle')
    def lan_toggle(body: ToggleBody, request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端操作')
        request.app.state.lan_gateway.set_enabled(body.enabled)
        return _connectivity_payload(request)

    @app.get('/api/desktop/summary')
    def desktop_summary(request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端访问')
        service = svc(request)
        tasks = [t for t in service.tasks() if t.get('kind') != 'chat']
        by_id = {t['id']: t for t in tasks}
        ongoing = [
            {'id': t['id'], 'title': t['title'], 'status': t['status']}
            for t in tasks
            if t.get('status') in ('running', 'queued', 'cancelling')
        ][:10]
        finished = sorted(
            [t for t in tasks if t.get('status') in ('completed', 'failed')],
            key=lambda x: str(x.get('updated_at') or ''),
            reverse=True,
        )[:20]
        recent_finished = [
            {'id': t['id'], 'title': t['title'], 'status': t['status'], 'updated_at': t.get('updated_at') or ''}
            for t in finished
        ]
        pending_approvals = []
        with service.lock:
            for tid, bucket in service.pending_approvals.items():
                tmeta = by_id.get(tid) or {}
                ttitle = str(tmeta.get('title') or tid)
                for item in bucket.values():
                    if item.get('status') == 'pending':
                        pending_approvals.append({
                            'task_id': tid,
                            'task_title': ttitle,
                            'token_id': item['token_id'],
                            'tool': item['tool'],
                            'args_summary': item['args_summary'],
                            'reason': item['reason'],
                        })
        pending_approvals.extend(request.app.state.connectors.pending_approvals())
        relay_st = request.app.state.relay.status_view()
        lan_st = request.app.state.lan_gateway.status_view()
        return {
            'status': 'ok',
            'relay': {
                'status': relay_st['status'],
                'username': relay_st['username'],
                'enabled': relay_st['enabled'],
                'active_tasks': relay_st['active_tasks'],
            },
            'lan': {
                'running': lan_st['running'],
                'enabled': lan_st['enabled'],
                'port': lan_st['port'],
            },
            'connectors': request.app.state.connectors.status_summary(),
            'rag': request.app.state.rag.status(),
            'ongoing_tasks': ongoing,
            'recent_finished': recent_finished,
            'pending_approvals': pending_approvals,
        }

    @app.get('/api/rag/status')
    def rag_status(request: Request):
        return request.app.state.rag.status()

    @app.post('/api/rag/search')
    async def rag_search(body: RagSearchBody, request: Request):
        from starlette.concurrency import run_in_threadpool
        try:
            return await run_in_threadpool(
                request.app.state.rag.search,
                body.query,
                top_k=body.top_k,
                source_type=body.source_type,
                source=('lan' if lan else 'desktop'),
            )
        except ValueError as exc:
            raise HTTPException(400, str(exc))

    @app.get('/api/rag/docs')
    def rag_docs(request: Request, source_type: str = '', limit: int = 120):
        if lan:
            raise HTTPException(403, '仅限本机桌面端查看知识库文档清单')
        return {
            'docs': request.app.state.rag.list_docs(source_type=source_type, limit=limit),
            'status': request.app.state.rag.status(),
        }

    @app.get('/api/rag/config')
    def rag_config_get(request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端访问知识库配置')
        return request.app.state.rag.get_config()

    @app.post('/api/rag/config')
    def rag_config_set(body: RagConfigUpdate, request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端修改知识库配置')
        try:
            return request.app.state.rag.update_config(
                include_whitelist=body.include_whitelist,
                include_library=body.include_library,
                include_tasks=body.include_tasks,
                embedding_base_url=body.embedding_base_url,
                embedding_model=body.embedding_model,
                embedding_api_key=body.embedding_api_key,
                clear_embedding_key=body.clear_embedding_key,
            )
        except ValueError as exc:
            raise HTTPException(400, str(exc))

    @app.post('/api/rag/reindex')
    async def rag_reindex(body: RagReindexBody, request: Request):
        from starlette.concurrency import run_in_threadpool
        if lan:
            raise HTTPException(403, '仅限本机桌面端重建本地知识库索引')
        if body.sync:
            st = await run_in_threadpool(request.app.state.rag.rebuild, force=body.force)
            return {'ok': True, 'started': True, 'status': st}
        started = request.app.state.rag.rebuild_async(force=body.force)
        return {'ok': True, 'started': started, 'status': request.app.state.rag.status()}

    @app.get('/api/debug/stream')
    def debug_stream(request: Request, limit: int = 80):
        service = svc(request)
        lim = max(10, min(150, int(limit)))
        tasks = [t for t in service.tasks() if t.get('kind') != 'chat']
        by_id = {str(t['id']): t for t in tasks}
        event_counts: dict[str, int] = {}
        latest_events: dict[str, str] = {}
        traces: list[dict] = []

        with service.db() as db:
            for r in db.execute('SELECT task_id, COUNT(*) AS cnt FROM events GROUP BY task_id'):
                event_counts[str(r['task_id'])] = int(r['cnt'])
            rows = db.execute(
                'SELECT id, task_id, type, payload, created_at FROM events ORDER BY id DESC LIMIT ?',
                (lim,),
            ).fetchall()

        for r in rows:
            tid = str(r['task_id'] or '')
            if tid == '__main_chat__':
                continue
            try:
                p = json.loads(r['payload'] or '{}')
            except Exception:
                p = {}
            summary = str(p.get('content') or p.get('arguments') or '').strip()
            if tid not in latest_events and summary:
                latest_events[tid] = summary[:140]
            ev_type = str(r['type'] or 'state')
            ev_status = str(p.get('status') or '')
            cat = 'approval' if ('approval' in ev_type or ev_status in ('denied', 'blocked')) else ('steer' if ev_type == 'steer' else 'agent_tool')
            traces.append({
                'id': f"ev_{r['id']}",
                'category': cat,
                'source': 'workbench',
                'task_id': tid,
                'task_title': str((by_id.get(tid) or {}).get('title') or tid)[:80],
                'type': ev_type,
                'tool': str(p.get('tool') or ''),
                'status': ev_status,
                'arguments': str(p.get('arguments') or '')[:240],
                'summary': summary[:320],
                'at': str(r['created_at'] or ''),
            })

        pending_approvals = []
        approvals_per_task: dict[str, int] = {}
        with service.lock:
            for tid, bucket in service.pending_approvals.items():
                ttitle = str((by_id.get(tid) or {}).get('title') or tid)
                for item in bucket.values():
                    if item.get('status') == 'pending':
                        approvals_per_task[tid] = approvals_per_task.get(tid, 0) + 1
                        pending_approvals.append({
                            'task_id': tid,
                            'task_title': ttitle,
                            'token_id': item['token_id'],
                            'tool': item['tool'],
                            'args_summary': item['args_summary'],
                            'reason': item['reason'],
                            'expires_at': item.get('expires_at') or '',
                        })
        conn_pending = request.app.state.connectors.pending_approvals()
        pending_approvals.extend(conn_pending)

        for au in request.app.state.connectors.get_config().get('audit', [])[:30]:
            st = str(au.get('status') or '')
            traces.append({
                'id': f"aud_{au.get('id') or ''}",
                'category': 'approval' if st in ('blocked', 'denied', 'timeout') else 'connector',
                'source': str(au.get('source') or 'desktop'),
                'task_id': '__connectors__',
                'task_title': '桌面个人连接器',
                'type': 'connector',
                'tool': str(au.get('action') or ''),
                'status': st,
                'arguments': '',
                'summary': str(au.get('summary') or '')[:260],
                'at': str(au.get('at') or ''),
            })

        for rq in request.app.state.rag.recent_queries(limit=20):
            traces.append({
                'id': str(rq.get('id') or ''),
                'category': 'rag',
                'source': str(rq.get('source') or 'desktop'),
                'task_id': '__rag__',
                'task_title': '本地知识库检索',
                'type': 'rag_search',
                'tool': f"rag.search ({rq.get('mode') or 'local'})",
                'status': 'completed',
                'arguments': '',
                'summary': f"「{rq.get('query') or ''}」命中 {rq.get('hit_count', 0)} 条 · {rq.get('duration_ms', 0)}ms",
                'at': str(rq.get('at') or ''),
            })

        for cev in request.app.state.cards.recent_events(limit=20):
            traces.append({
                'id': str(cev.get('id') or ''),
                'category': 'card',
                'source': str(cev.get('source') or 'desktop'),
                'task_id': str(cev.get('card_id') or '__cards__'),
                'task_title': f"卡片 · {cev.get('card_title') or '交互卡片'}",
                'type': str(cev.get('type') or 'emit'),
                'tool': f"PA_CARD.{cev.get('type') or 'emit'}",
                'status': 'completed',
                'arguments': '',
                'summary': str(cev.get('summary') or '')[:240],
                'at': str(cev.get('at') or ''),
            })

        traces.sort(key=lambda x: str(x.get('at') or ''), reverse=True)
        ongoing_tasks = [
            {
                'id': str(t['id']),
                'title': str(t['title']),
                'status': str(t['status']),
                'role': str(t.get('role') or 'implement'),
                'pipeline': bool(t.get('pipeline', False)),
                'updated_at': str(t.get('updated_at') or ''),
                'latest_event': latest_events.get(str(t['id']), ''),
                'event_count': event_counts.get(str(t['id']), 0),
                'pending_approvals_count': approvals_per_task.get(str(t['id']), 0),
            }
            for t in tasks
            if t.get('status') in ('running', 'queued', 'cancelling')
        ][:15]
        recent_tasks = [
            {
                'id': str(t['id']),
                'title': str(t['title']),
                'status': str(t['status']),
                'role': str(t.get('role') or 'implement'),
                'pipeline': bool(t.get('pipeline', False)),
                'updated_at': str(t.get('updated_at') or ''),
                'latest_event': latest_events.get(str(t['id']), ''),
                'event_count': event_counts.get(str(t['id']), 0),
            }
            for t in sorted(tasks, key=lambda x: str(x.get('updated_at') or ''), reverse=True)[:12]
        ]
        return {
            'ok': True,
            'ongoing_tasks': ongoing_tasks,
            'recent_tasks': recent_tasks,
            'pending_approvals': pending_approvals,
            'traces': traces[:lim],
            'policies': service.tool_policies(),
            'rag': request.app.state.rag.status(),
        }

    @app.get('/api/connectors')
    def connectors_get(request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端访问连接器配置与审计')
        return request.app.state.connectors.get_config()

    @app.get('/api/connectors/status')
    def connectors_status(request: Request):
        return request.app.state.connectors.status_summary()

    @app.post('/api/connectors/config')
    def connectors_set(body: ConnectorConfigUpdate, request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端修改连接器权限')
        try:
            return request.app.state.connectors.update_config(
                policies=body.policies,
                allowed_roots=body.allowed_roots,
            )
        except ValueError as exc:
            raise HTTPException(400, str(exc))

    @app.post('/api/connectors/invoke')
    async def connectors_invoke(body: ConnectorInvokeBody, request: Request):
        from starlette.concurrency import run_in_threadpool
        src = 'lan' if lan else (body.source or 'desktop')
        return await run_in_threadpool(
            request.app.state.connectors.invoke,
            body.action,
            body.args,
            source=src,
            non_blocking=body.non_blocking,
        )

    @app.post('/api/connectors/approvals/{token_id}')
    def connectors_approval_resolve(token_id: str, body: ApprovalDecision, request: Request):
        try:
            return request.app.state.connectors.resolve_approval(token_id, body.decision)
        except ValueError as exc:
            raise HTTPException(400, str(exc))
        except KeyError as exc:
            raise HTTPException(404, str(exc))

    @app.delete('/api/connectors/audit')
    def connectors_audit_clear(request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端清理审计日志')
        request.app.state.connectors.clear_audit()
        return {'ok': True}

    @app.post('/api/web/search')
    def web_search(body: WebSearchBody, request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端调用')
        try:
            return firecrawl_search(
                body.query,
                limit=body.limit,
                scrape_markdown=False,
                data_dir=svc(request).data,
            )
        except ValueError as exc:
            raise HTTPException(400, str(exc))
        except Exception as exc:
            raise HTTPException(502, str(exc)[:300] or 'Firecrawl 网页检索失败')

    @app.get('/api/chat')
    def chat(request: Request):
        service = svc(request)
        t = service.main_chat()
        return service.detail(t['id'])

    @app.post('/api/chat')
    def chat_send(body: ChatMessage, request: Request):
        if not body.message.strip():
            raise HTTPException(400, '请填写消息')
        return svc(request).send_chat(body.message.strip(), body.request_id or uuid.uuid4().hex)

    @app.post('/api/chat/cancel')
    def chat_cancel(request: Request):
        service = svc(request)
        return service.cancel(service.main_chat()['id'])

    @app.post('/api/chat/reconcile')
    def chat_reconcile(body: ReconcileTask, request: Request):
        service = svc(request)
        return service.reconcile(service.main_chat()['id'], body.confirmed_stopped)

    @app.get('/api/state')
    def state(request: Request):
        tasks = [t for t in svc(request).tasks() if t['kind'] != 'chat']
        return {'tasks': tasks, 'running': sum(t['status'] in ('running', 'cancelling') for t in tasks), 'max_parallel': MAX_PARALLEL, 'assistant': '个人助理'}

    @app.get('/api/tool-permissions')
    def tool_permissions_get(request: Request):
        service = svc(request)
        return {
            'policies': service.tool_policies(),
            'firecrawl': view_firecrawl_config(service.data),
        }

    @app.post('/api/tool-permissions')
    def tool_permissions_set(body: ToolPermissionsUpdate, request: Request):
        service = svc(request)
        policies = service.set_tool_policies(body.policies) if body.policies else service.tool_policies()
        if (
            body.firecrawl_base_url is not None
            or body.firecrawl_api_key is not None
            or body.clear_firecrawl_key
        ):
            try:
                fc = save_firecrawl_config(
                    service.data,
                    base_url=body.firecrawl_base_url,
                    api_key=body.firecrawl_api_key,
                    clear_key=body.clear_firecrawl_key,
                )
            except ValueError as exc:
                raise HTTPException(400, str(exc))
        else:
            fc = view_firecrawl_config(service.data)
        return {'policies': policies, 'firecrawl': fc}

    @app.post('/api/tasks')
    def create(body: NewTask, request: Request):
        if body.kind not in ('general', 'coding', 'research') or body.domain not in ('learning', 'life', 'projects'):
            raise HTTPException(400, '任务类型或领域无效')
        if not body.title.strip() or not body.prompt.strip():
            raise HTTPException(400, '请填写标题和需求')
        if body.role not in VALID_ROLES:
            raise HTTPException(400, '任务角色无效')
        return svc(request).create(
            body.title.strip(),
            body.prompt.strip(),
            body.kind,
            body.domain,
            body.request_id or uuid.uuid4().hex,
            role=body.role,
            scope_paths=body.scope_paths,
            pipeline=body.pipeline,
        )

    @app.get('/api/tasks/{task_id}')
    def detail(task_id: str, request: Request):
        return svc(request).detail(task_id)

    @app.post('/api/tasks/{task_id}/run')
    def run(task_id: str, body: RunTask, request: Request):
        return svc(request).queue(task_id, (body.message or '').strip(), body.request_id or uuid.uuid4().hex)

    @app.post('/api/tasks/{task_id}/steer')
    def steer(task_id: str, body: SteerTask, request: Request):
        return svc(request).steer(task_id, body.message, mode=body.mode)

    @app.get('/api/tasks/{task_id}/approvals')
    def approvals_list(task_id: str, request: Request):
        service = svc(request)
        service.get(task_id)
        return {'approvals': service.list_approvals(task_id)}

    @app.post('/api/tasks/{task_id}/approvals/{token_id}')
    def approvals_resolve(task_id: str, token_id: str, body: ApprovalDecision, request: Request):
        if task_id == '__connectors__':
            try:
                return request.app.state.connectors.resolve_approval(token_id, body.decision)
            except ValueError as exc:
                raise HTTPException(400, str(exc))
            except KeyError as exc:
                raise HTTPException(404, str(exc))
        return svc(request).resolve_approval(task_id, token_id, body.decision)

    @app.post('/api/tasks/{task_id}/cancel')
    def cancel(task_id: str, request: Request):
        return svc(request).cancel(task_id)

    @app.post('/api/tasks/{task_id}/reconcile')
    def reconcile(task_id: str, body: ReconcileTask, request: Request):
        return svc(request).reconcile(task_id, body.confirmed_stopped)

    @app.get('/api/tasks/{task_id}/file')
    def task_read(task_id: str, path: str, request: Request):
        return {'path': path, **text_snapshot(svc(request).file_path(task_id, path))}

    @app.post('/api/tasks/{task_id}/file')
    def task_save(task_id: str, body: SaveFile, request: Request):
        service = svc(request)
        if service.get(task_id)['status'] in ('running', 'cancelling', 'queued', 'needs_review'):
            raise HTTPException(409, '执行期间请通过补充要求修改，避免覆盖产物')
        return {'path': body.path, **service.save(service.file_path(task_id, body.path), body.content, body.revision)}

    @app.get('/api/library')
    def library(request: Request):
        return {'files': list_files(svc(request).library)}

    @app.get('/api/library/file')
    def library_read(path: str, request: Request):
        return {'path': path, **text_snapshot(safe_path(svc(request).library, path))}

    @app.post('/api/library/file')
    def library_save(body: SaveFile, request: Request):
        service = svc(request)
        return {'path': body.path, **service.save(service.library_path(body.path), body.content, body.revision)}

    @app.get('/api/phone-files')
    def phone_files_list(request: Request):
        from relay_worker import load_session
        sess = load_session(svc(request).data / 'account-session.json')
        if not sess:
            return {'connected': False, 'files': []}
        try:
            r = requests.get(
                sess['endpoint'].rstrip('/') + '/workbench/files',
                headers={'Authorization': f"Bearer {sess['token']}"},
                timeout=15,
            )
            data = r.json() if r.content else {}
            return {'connected': True, 'username': sess.get('username', ''), 'files': data.get('files', [])}
        except Exception as exc:
            return {'connected': True, 'username': sess.get('username', ''), 'files': [], 'error': str(exc)}

    @app.post('/api/phone-files/upload')
    async def phone_files_upload(request: Request, name: str = 'file.bin', mime: str = 'application/octet-stream', note: str = ''):
        raw = await request.body()
        return _upload_bytes_to_phone(svc(request), name, raw, mime, note)

    @app.post('/api/phone-files/send-task-file')
    async def phone_files_send_task_file(request: Request):
        import mimetypes
        body = await request.json()
        task_id = str((body or {}).get('task_id') or '').strip()
        rel_path = str((body or {}).get('path') or '').strip()
        if not task_id or not rel_path:
            raise HTTPException(400, '缺少任务编号或文件路径')
        service = svc(request)
        target = service.file_path(task_id, rel_path)
        if not target.is_file():
            raise HTTPException(404, '目标文件不存在')
        raw = target.read_bytes()
        mime = mimetypes.guess_type(target.name)[0] or 'application/octet-stream'
        return _upload_bytes_to_phone(service, target.name, raw, mime, note=f'来自电脑任务 {task_id}')

    @app.delete('/api/phone-files/{file_id}')
    def phone_files_delete(file_id: str, request: Request):
        from relay_worker import load_session
        sess = load_session(svc(request).data / 'account-session.json')
        if not sess:
            raise HTTPException(400, '尚未登录云账号')
        r = requests.delete(
            sess['endpoint'].rstrip('/') + f'/workbench/files/{file_id}',
            headers={'Authorization': f"Bearer {sess['token']}"},
            timeout=15,
        )
        if not r.ok:
            raise HTTPException(r.status_code, '删除云端传送记录失败')
        return {'ok': True, 'id': file_id}

    def _weixin_proxy(service: Workbench, method: str, subpath: str, payload: dict | None = None):
        from relay_worker import load_session
        sess = load_session(service.data / 'account-session.json')
        if not sess:
            if method == 'GET' and subpath == '/weixin/status':
                return {'cloud_connected': False, 'connected': False, 'online': False, 'recentMessages': []}
            raise HTTPException(400, '尚未登录云账号，无法绑定微信 ClawBot')
        url = sess['endpoint'].rstrip('/') + subpath
        headers = {'Authorization': f"Bearer {sess['token']}"}
        try:
            if method == 'GET':
                r = requests.get(url, headers=headers, timeout=15)
            else:
                r = requests.post(url, headers=headers, json=(payload or {}), timeout=20)
        except Exception as exc:
            raise HTTPException(502, f'云端微信网关连接失败：{exc}')
        data = r.json() if r.content else {}
        if not r.ok:
            raise HTTPException(r.status_code if r.status_code >= 400 else 502, data.get('message') or data.get('error') or '微信网关请求失败')
        if isinstance(data, dict):
            data.setdefault('cloud_connected', True)
        return data

    @app.get('/api/weixin/status')
    def weixin_status(request: Request):
        return _weixin_proxy(svc(request), 'GET', '/weixin/status')

    @app.post('/api/weixin/login/start')
    def weixin_login_start(request: Request):
        return _weixin_proxy(svc(request), 'POST', '/weixin/login/start', {})

    @app.post('/api/weixin/login/poll')
    async def weixin_login_poll(request: Request):
        body = await request.json()
        return _weixin_proxy(
            svc(request),
            'POST',
            '/weixin/login/poll',
            {
                'sessionId': str((body or {}).get('sessionId') or '').strip(),
                'verifyCode': str((body or {}).get('verifyCode') or '').strip(),
            },
        )

    @app.post('/api/weixin/disconnect')
    def weixin_disconnect(request: Request):
        return _weixin_proxy(svc(request), 'POST', '/weixin/disconnect', {})

    @app.post('/api/weixin/send-file')
    async def weixin_send_file(request: Request):
        import mimetypes
        body = await request.json()
        service = svc(request)
        file_id = str((body or {}).get('file_id') or '').strip()
        caption = str((body or {}).get('caption') or '').strip()
        if not file_id:
            task_id = str((body or {}).get('task_id') or '').strip()
            rel_path = str((body or {}).get('path') or '').strip()
            if not task_id or not rel_path:
                raise HTTPException(400, '缺少文件编号或任务文件路径')
            target = service.file_path(task_id, rel_path)
            if not target.is_file():
                raise HTTPException(404, '目标文件不存在')
            raw = target.read_bytes()
            mime = mimetypes.guess_type(target.name)[0] or 'application/octet-stream'
            uploaded = _upload_bytes_to_phone(service, target.name, raw, mime, note=f'发往微信（任务 {task_id}）')
            file_id = str((uploaded.get('file') or {}).get('id') or '')
            if not caption:
                caption = f'电脑任务产物：{target.name}'
        return _weixin_proxy(service, 'POST', '/weixin/send-file', {'fileId': file_id, 'caption': caption})

    @app.get('/api/cards')
    def cards_list(request: Request):
        cstore = request.app.state.cards
        return {
            'cards': cstore.list_cards(),
            'templates': cstore.templates(),
            'recent_events': cstore.recent_events(limit=30),
        }

    @app.post('/api/cards')
    def cards_upsert(body: CardUpsertBody, request: Request):
        cstore = request.app.state.cards
        try:
            if body.template_id:
                card = cstore.create_from_template(body.template_id)
            else:
                card = cstore.upsert_card(
                    card_id=body.id,
                    title=body.title,
                    kind=body.kind,
                    spec=body.spec,
                    html=body.html,
                    state=body.state,
                    source=('lan' if lan else body.source),
                    source_ref=body.source_ref,
                    pinned=body.pinned,
                )
        except ValueError as exc:
            raise HTTPException(400, str(exc))
        cloud_synced = False
        if body.sync_cloud and not lan:
            try:
                from relay_worker import load_session
                sess = load_session(svc(request).data / 'account-session.json')
                if sess:
                    r = requests.post(
                        sess['endpoint'].rstrip('/') + '/workbench/cards',
                        headers={'Authorization': f"Bearer {sess['token']}"},
                        json={
                            'id': card['id'],
                            'title': card['title'],
                            'kind': card['kind'],
                            'spec': card.get('spec') or {},
                            'html': card.get('html') or '',
                            'state': card.get('state') or {},
                            'source': card.get('source') or 'desktop',
                            'pinned': bool(card.get('pinned', True)),
                            'updatedAt': card.get('updated_at') or now(),
                        },
                        timeout=12,
                    )
                    cloud_synced = r.ok
            except Exception:
                pass
        return {'ok': True, 'card': card, 'cloud_synced': cloud_synced}

    @app.post('/api/cards/sync')
    def cards_sync(request: Request):
        if lan:
            raise HTTPException(403, '仅限本机桌面端主动触发云同步')
        from relay_worker import load_session
        sess = load_session(svc(request).data / 'account-session.json')
        if not sess:
            raise HTTPException(400, '尚未登录云账号，无法双向同步交互卡片')
        cstore = request.app.state.cards
        base = sess['endpoint'].rstrip('/')
        headers = {'Authorization': f"Bearer {sess['token']}"}
        try:
            r = requests.get(f'{base}/workbench/cards', headers=headers, timeout=15)
            data = r.json() if r.content else {}
            if not r.ok:
                raise HTTPException(r.status_code, data.get('message') or '拉取云端卡片失败')
        except HTTPException:
            raise
        except Exception as exc:
            raise HTTPException(502, f'云端卡片同步失败：{exc}')

        remote_cards = data.get('cards') or []
        local_by_id = {c['id']: c for c in cstore.list_cards()}
        pulled = 0
        pushed = 0
        for rc in remote_cards:
            if not isinstance(rc, dict) or not rc.get('id'):
                continue
            rid = str(rc['id'])
            loc = local_by_id.get(rid)
            r_ts = str(rc.get('updatedAt') or rc.get('updated_at') or '')
            l_ts = str((loc or {}).get('updated_at') or '')
            if loc is None or r_ts > l_ts:
                try:
                    cstore.upsert_card(
                        card_id=rid,
                        title=str(rc.get('title') or rid),
                        kind=str(rc.get('kind') or 'a2ui'),
                        spec=rc.get('spec') if isinstance(rc.get('spec'), dict) else {},
                        html=str(rc.get('html') or ''),
                        state=rc.get('state') if isinstance(rc.get('state'), dict) else {},
                        source=str(rc.get('source') or 'cloud'),
                        pinned=bool(rc.get('pinned', True)),
                        updated_at=r_ts or None,
                    )
                    pulled += 1
                except Exception:
                    pass
        remote_by_id = {str(rc.get('id') or ''): rc for rc in remote_cards if isinstance(rc, dict)}
        for lc in cstore.list_cards():
            if not lc.get('pinned', True):
                continue
            rc = remote_by_id.get(lc['id'])
            r_ts = str((rc or {}).get('updatedAt') or (rc or {}).get('updated_at') or '')
            l_ts = str(lc.get('updated_at') or '')
            if rc is None or l_ts > r_ts:
                try:
                    pr = requests.post(
                        f'{base}/workbench/cards',
                        headers=headers,
                        json={
                            'id': lc['id'],
                            'title': lc['title'],
                            'kind': lc['kind'],
                            'spec': lc.get('spec') or {},
                            'html': lc.get('html') or '',
                            'state': lc.get('state') or {},
                            'source': lc.get('source') or 'desktop',
                            'pinned': True,
                            'updatedAt': l_ts or now(),
                        },
                        timeout=10,
                    )
                    if pr.ok:
                        pushed += 1
                except Exception:
                    pass
        return {'ok': True, 'pulled': pulled, 'pushed': pushed, 'cards': cstore.list_cards()}

    @app.post('/api/cards/{card_id}/delete')
    def cards_delete(card_id: str, request: Request):
        cstore = request.app.state.cards
        deleted = cstore.delete_card(card_id)
        if not deleted:
            raise HTTPException(404, '未找到该交互卡片')
        return {'ok': True, 'id': card_id}

    @app.post('/api/cards/{card_id}/event')
    def cards_event(card_id: str, body: CardEventBody, request: Request):
        cstore = request.app.state.cards
        service = svc(request)
        etype = body.type.strip().lower()
        payload = dict(body.payload or {})
        receipt = ''
        created_task_id = ''
        target_task_id = str(body.task_id or payload.get('task_id') or '').strip()

        card = cstore.get_card(card_id)
        if not card:
            raise HTTPException(404, '卡片不存在或尚未保存到卡片库')

        if etype == 'save_state':
            receipt = '卡片状态已保存'
        elif etype == 'add_todo':
            todo_title = str(payload.get('todo_title') or payload.get('title') or '').strip()[:240]
            todo_due = str(payload.get('todo_due') or payload.get('due') or '').strip()[:100]
            if not todo_title:
                raise HTTPException(400, '缺少待办事项名称')
            todo_path = service.library / 'todo' / 'active' / 'card-todos.md'
            todo_path.parent.mkdir(parents=True, exist_ok=True)
            prev = todo_path.read_text(encoding='utf-8') if todo_path.is_file() else '# 卡片待办收集\n\n'
            line = f"- [ ] {todo_title}" + (f"（时间：{todo_due}）" if todo_due else '') + f" · 来自卡片「{card['title']}」\n"
            atomic_text(todo_path, prev + line)
            receipt = f'已记入待办列表：{todo_title}'
        elif etype == 'send_to_assistant':
            prompt = str(payload.get('prompt') or payload.get('message') or '').strip()[:6000]
            if not prompt:
                raise HTTPException(400, '缺少发送给助理的指令内容')
            card_ctx = json.dumps(card.get('state') or {}, ensure_ascii=False)[:1500]
            full_prompt = f"{prompt}\n\n[来自交互卡片「{card['title']}」当前状态]\n{card_ctx}"
            if target_task_id:
                try:
                    tmeta = service.get(target_task_id)
                    if tmeta.get('status') in ('running', 'queued'):
                        service.steer(target_task_id, full_prompt, mode='queue')
                        receipt = f'已将卡片指令排队注入任务「{tmeta.get("title")}」'
                    else:
                        service.queue(target_task_id, full_prompt, uuid.uuid4().hex)
                        created_task_id = target_task_id
                        receipt = f'已基于卡片反馈续跑任务「{tmeta.get("title")}」'
                except HTTPException:
                    target_task_id = ''
            if not target_task_id:
                created = service.create(
                    f"卡片回传：{card['title']}"[:120],
                    full_prompt,
                    'coding',
                    'projects',
                    uuid.uuid4().hex,
                )
                created_task_id = str(created['id'])
                if bool(payload.get('autorun', False)):
                    service.queue(created_task_id, '', uuid.uuid4().hex)
                receipt = f"已创建桌面任务「{created['title']}」"
        elif etype == 'copy_text':
            receipt = '已复制卡片内容'
        elif etype == 'toast':
            receipt = str(payload.get('message') or '')[:160]
        else:
            receipt = str(payload.get('event_name') or '已记录卡片交互事件')[:160]

        try:
            res = cstore.record_event(
                card_id,
                etype,
                payload,
                source=('lan' if lan else (body.source or 'desktop')),
                receipt=receipt,
            )
        except ValueError as exc:
            raise HTTPException(400, str(exc))
        except KeyError as exc:
            raise HTTPException(404, str(exc))
        return {
            'ok': True,
            'card': res['card'],
            'event': res['event'],
            'receipt': receipt,
            'created_task_id': created_task_id,
        }

    app.mount('/static', StaticFiles(directory=APP_ROOT / 'static', check_dir=False), name='static')
    return app


app = make_app()

if __name__ == '__main__':
    import sys
    import uvicorn

    if os.environ.get('COWORK_ALLOW_MULTI') != '1' and not _acquire_single_instance_lock(DATA):
        print('Personal Assistant 统一后端已在运行中，跳过重复启动。')
        sys.exit(0)
    os.environ.setdefault('COWORK_EMBEDDED_SERVICES', '1')
    uvicorn.run(make_app(enable_embedded_services=True), host='127.0.0.1', port=9900, log_level='info')
