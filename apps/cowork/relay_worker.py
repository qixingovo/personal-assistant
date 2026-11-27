"""Same-account HTTPS cloud relay worker for Personal Assistant (R6).

Lets the user sign in ONCE on Windows with the exact same Personal Assistant account
used on their Android phone (https://photo.qixingovo.cn/pa-backup/v1).
- Never stores plaintext password (derives split-key PBKDF2 authVerifier identical to Android).
- Sends periodic heartbeats so the phone sees "电脑已在线（本机 DSH）" over Wi-Fi OR 5G.
- Claims queued coding tasks for this account, runs local DeepSeek Harness (`dsh`) in
  `cowork-data/dsh-inbox` (visible directly in DeepSeek Harness Desktop GUI!),
  and uploads summary + real git diff + test log + changed_files back to the relay.
"""
from __future__ import annotations

import argparse
import base64
import getpass
import hashlib
import json
import os
import socket
import sys
import threading
import time
from pathlib import Path

import requests

APP_ROOT = Path(__file__).resolve().parent
WORKSPACE = APP_ROOT.parent.parent
DATA = WORKSPACE / 'cowork-data'
SESSION_FILE = DATA / 'account-session.json'
DEFAULT_ENDPOINT = 'https://photo.qixingovo.cn/pa-backup/v1'
PBKDF2_ITERATIONS = 120_000


def derive_auth_verifier(username: str, password: str) -> tuple[str, str]:
    """Byte-for-byte identical to Android CloudBackupCrypto.deriveAccountSecrets()."""
    clean_user = username.strip().lower()
    clean_pass = password.strip()
    if len(clean_user) < 3 or len(clean_pass) < 6:
        raise ValueError('用户名至少 3 位、密码至少 6 位')
    salt = f'pa-auth-v1:{clean_user}'.encode('utf-8')
    raw = hashlib.pbkdf2_hmac('sha256', clean_pass.encode('utf-8'), salt, PBKDF2_ITERATIONS, dklen=32)
    verifier = base64.urlsafe_b64encode(raw).decode('ascii').rstrip('=')
    return clean_user, verifier


def save_session(endpoint: str, username: str, token: str, path: Path = SESSION_FILE) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    payload = {
        'endpoint': endpoint.rstrip('/'),
        'username': username,
        'token': token,
        'host': socket.gethostname(),
        'saved_at': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
    }
    tmp = path.with_suffix('.tmp')
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding='utf-8')
    os.replace(tmp, path)


def load_session(path: Path = SESSION_FILE) -> dict | None:
    if not path.is_file():
        return None
    try:
        data = json.loads(path.read_text(encoding='utf-8'))
        if data.get('endpoint') and data.get('token') and data.get('username'):
            return data
    except Exception:
        return None
    return None


def clear_session(path: Path = SESSION_FILE) -> None:
    try:
        if path.is_file():
            path.unlink()
    except OSError:
        pass


def _read_connectivity_config(path: Path) -> dict:
    if not path.is_file():
        return {}
    try:
        data = json.loads(path.read_text(encoding='utf-8'))
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _write_connectivity_flag(path: Path, key: str, value: bool) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    cur = _read_connectivity_config(path)
    cur[key] = bool(value)
    tmp = path.with_suffix('.tmp')
    tmp.write_text(json.dumps(cur, ensure_ascii=False, indent=2), encoding='utf-8')
    os.replace(tmp, path)


def login_account(endpoint: str, username: str, password: str, session_path: Path = SESSION_FILE) -> dict:
    clean_user, verifier = derive_auth_verifier(username, password)
    url = endpoint.rstrip('/') + '/auth/login'
    resp = requests.post(
        url,
        json={
            'username': clean_user,
            'authVerifier': verifier,
            'deviceLabel': f'Windows-{socket.gethostname()}'[:64],
        },
        timeout=20,
    )
    data = resp.json() if resp.content else {}
    if not resp.ok or not data.get('token'):
        raise RuntimeError(data.get('message') or f'登录失败（HTTP {resp.status_code}）')
    save_session(endpoint, data['user']['username'], data['token'], session_path)
    return load_session(session_path)  # type: ignore[return-value]


class RelayManager:
    """In-process 5G cloud relay lifecycle manager sharing Workbench with server.py."""

    def __init__(
        self,
        workbench,
        session_path: Path | None = None,
        poll_seconds: float = 2.0,
        config_path: Path | None = None,
        connectors=None,
    ) -> None:
        self.wb = workbench
        self.connectors = connectors or getattr(workbench, 'connectors', None)
        self.data_dir = Path(getattr(workbench, 'data', DATA))
        self.session_path = session_path or (self.data_dir / 'account-session.json')
        self.config_path = config_path or (self.data_dir / 'connectivity-config.json')
        self.poll_seconds = max(1.0, float(poll_seconds))
        self.host = socket.gethostname()
        self.dsh_workspace = Path(os.environ.get('COWORK_DSH_WORKSPACE') or (self.data_dir / 'dsh-inbox')).resolve()
        self.dsh_workspace.mkdir(parents=True, exist_ok=True)

        self._lock = threading.Lock()
        self._stop_event = threading.Event()
        self._wake_event = threading.Event()
        self._thread: threading.Thread | None = None
        self._active_cancel: dict[str, threading.Event] = {}

        cfg = _read_connectivity_config(self.config_path)
        self._enabled = bool(cfg.get('relay_enabled', True))
        sess = load_session(self.session_path)
        self._username = str(sess.get('username') or '') if sess else ''
        self._endpoint = str(sess.get('endpoint') or DEFAULT_ENDPOINT) if sess else DEFAULT_ENDPOINT
        self._last_heartbeat_at = ''
        self._last_error = ''
        self._status = self._derive_idle_status(sess)

    def _derive_idle_status(self, sess: dict | None) -> str:
        if not self._enabled:
            return 'paused'
        if not sess:
            return 'unauthenticated'
        return 'connecting'

    def start(self) -> None:
        with self._lock:
            if self._thread and self._thread.is_alive():
                return
            self._stop_event.clear()
            self._wake_event.clear()
            sess = load_session(self.session_path)
            self._username = str(sess.get('username') or '') if sess else ''
            self._endpoint = str(sess.get('endpoint') or DEFAULT_ENDPOINT) if sess else DEFAULT_ENDPOINT
            self._status = self._derive_idle_status(sess)
            self._thread = threading.Thread(target=self._loop, name='pa-relay-manager', daemon=True)
            self._thread.start()

    def stop(self) -> None:
        self._stop_event.set()
        self._wake_event.set()
        with self._lock:
            for ev in self._active_cancel.values():
                ev.set()
            th = self._thread
        if th and th.is_alive():
            th.join(timeout=3.0)
        with self._lock:
            if self._enabled:
                self._status = 'stopped'

    def status_view(self) -> dict:
        sess = load_session(self.session_path)
        with self._lock:
            username = str((sess or {}).get('username') or self._username or '')
            endpoint = str((sess or {}).get('endpoint') or self._endpoint or DEFAULT_ENDPOINT)
            return {
                'enabled': self._enabled,
                'status': self._status,
                'logged_in': bool(sess),
                'username': username,
                'endpoint': endpoint,
                'host': self.host,
                'last_heartbeat_at': self._last_heartbeat_at,
                'last_error': self._last_error,
                'active_tasks': len(self._active_cancel),
            }

    def set_enabled(self, enabled: bool) -> dict:
        _write_connectivity_flag(self.config_path, 'relay_enabled', enabled)
        sess = load_session(self.session_path)
        with self._lock:
            self._enabled = bool(enabled)
            self._last_error = ''
            self._status = self._derive_idle_status(sess)
        self._wake_event.set()
        return self.status_view()

    def login(self, username: str, password: str, endpoint: str = DEFAULT_ENDPOINT) -> dict:
        clean_ep = (endpoint or DEFAULT_ENDPOINT).strip().rstrip('/') or DEFAULT_ENDPOINT
        sess = login_account(clean_ep, username, password, self.session_path)
        _write_connectivity_flag(self.config_path, 'relay_enabled', True)
        with self._lock:
            self._enabled = True
            self._username = str(sess.get('username') or '')
            self._endpoint = str(sess.get('endpoint') or clean_ep)
            self._last_error = ''
            self._status = 'connecting'
        self._send_heartbeat_once(sess)
        self._wake_event.set()
        return self.status_view()

    def logout(self) -> dict:
        clear_session(self.session_path)
        with self._lock:
            self._username = ''
            self._last_error = ''
            self._last_heartbeat_at = ''
            self._status = 'paused' if not self._enabled else 'unauthenticated'
        self._wake_event.set()
        return self.status_view()

    def _runner_label(self) -> str:
        try:
            return str(self.wb.coding_runner_mode())
        except Exception:
            try:
                from coding_runner import detect_dsh_command
            except ImportError:
                from apps.cowork.coding_runner import detect_dsh_command
            return 'dsh' if detect_dsh_command() else 'local'

    def _build_heartbeat_telemetry(self) -> tuple[list[dict], list[dict]]:
        ongoing: list[dict] = []
        traces: list[dict] = []
        try:
            tasks = [t for t in self.wb.tasks() if t.get('kind') != 'chat']
            by_id = {str(t.get('id') or ''): t for t in tasks}
            with self.wb.lock:
                approvals_map = dict(self.wb.pending_approvals)
            for t in tasks:
                if t.get('status') in ('running', 'queued', 'cancelling'):
                    tid = str(t['id'])
                    pcnt = sum(1 for a in approvals_map.get(tid, {}).values() if a.get('status') == 'pending')
                    ongoing.append({
                        'id': tid,
                        'title': str(t.get('title') or tid)[:80],
                        'status': str(t.get('status') or ''),
                        'role': str(t.get('role') or 'implement'),
                        'pipeline': bool(t.get('pipeline', False)),
                        'updated_at': str(t.get('updated_at') or ''),
                        'pending_approvals_count': pcnt,
                    })
                    if len(ongoing) >= 10:
                        break
            with self.wb.db() as db:
                rows = db.execute(
                    'SELECT id, task_id, type, payload, created_at FROM events ORDER BY id DESC LIMIT 20'
                ).fetchall()
            for r in rows:
                tid = str(r['task_id'] or '')
                if tid == '__main_chat__':
                    continue
                try:
                    p = json.loads(r['payload'] or '{}')
                except Exception:
                    p = {}
                traces.append({
                    'id': f"ev_{r['id']}",
                    'category': 'agent_tool',
                    'source': 'workbench',
                    'task_id': tid,
                    'task_title': str((by_id.get(tid) or {}).get('title') or tid)[:60],
                    'type': str(r['type'] or 'state'),
                    'tool': str(p.get('tool') or ''),
                    'status': str(p.get('status') or ''),
                    'summary': str(p.get('content') or p.get('arguments') or '')[:220],
                    'at': str(r['created_at'] or ''),
                })
        except Exception:
            pass
        conn = self.connectors or getattr(self.wb, 'connectors', None)
        if conn is not None:
            try:
                for au in conn.get_config().get('audit', [])[:10]:
                    traces.append({
                        'id': f"aud_{au.get('id') or ''}",
                        'category': 'connector',
                        'source': str(au.get('source') or 'desktop'),
                        'task_id': '__connectors__',
                        'task_title': '桌面个人连接器',
                        'type': 'connector',
                        'tool': str(au.get('action') or ''),
                        'status': str(au.get('status') or ''),
                        'summary': str(au.get('summary') or '')[:220],
                        'at': str(au.get('at') or ''),
                    })
            except Exception:
                pass
        rag = getattr(conn, 'rag_index', None) if conn is not None else None
        if rag is not None:
            try:
                for rq in rag.recent_queries(limit=8):
                    traces.append({
                        'id': str(rq.get('id') or ''),
                        'category': 'rag',
                        'source': str(rq.get('source') or 'desktop'),
                        'task_id': '__rag__',
                        'task_title': '本地知识库检索',
                        'type': 'rag_search',
                        'tool': f"rag.search ({rq.get('mode') or 'local'})",
                        'status': 'completed',
                        'summary': f"「{rq.get('query') or ''}」命中 {rq.get('hit_count', 0)} 条 · {rq.get('duration_ms', 0)}ms",
                        'at': str(rq.get('at') or ''),
                    })
            except Exception:
                pass
        traces.sort(key=lambda x: str(x.get('at') or ''), reverse=True)
        return ongoing, traces[:25]

    def _send_heartbeat_once(self, sess: dict) -> bool:
        base = sess['endpoint'].rstrip('/')
        headers = {'Authorization': f"Bearer {sess['token']}"}
        conn = self.connectors or getattr(self.wb, 'connectors', None)
        ongoing_tasks, recent_traces = self._build_heartbeat_telemetry()
        payload = {
            'host': self.host,
            'coding_runner': self._runner_label(),
            'workspace': str(self.dsh_workspace),
            'ongoing_tasks': ongoing_tasks,
            'recent_traces': recent_traces,
        }
        if conn is not None:
            try:
                payload['connectors'] = conn.status_summary()
            except Exception:
                pass
        try:
            resp = requests.post(
                f'{base}/workbench/heartbeat',
                headers=headers,
                json=payload,
                timeout=12,
            )
            if resp.status_code == 401:
                with self._lock:
                    self._status = 'unauthenticated'
                    self._last_error = '云账号登录已过期，请重新登录'
                return False
            if resp.ok:
                with self._lock:
                    self._status = 'online'
                    self._last_heartbeat_at = time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())
                    self._last_error = ''
                    self._username = str(sess.get('username') or self._username)
                    self._endpoint = base
                return True
            with self._lock:
                self._status = 'error'
                self._last_error = f'心跳返回 HTTP {resp.status_code}'
            return False
        except Exception as exc:
            with self._lock:
                self._status = 'error'
                self._last_error = f'网络连接异常：{str(exc)[:120]}'
            return False

    def _execute_task(self, sess: dict, task: dict) -> None:
        try:
            from agent_guards import TaskPacket
            from coding_runner import (
                get_preferred_runner,
                run_external_cli_coding_task,
                run_local_coding_task,
                run_verified_coding_pipeline,
            )
        except ImportError:
            from apps.cowork.agent_guards import TaskPacket
            from apps.cowork.coding_runner import (
                get_preferred_runner,
                run_external_cli_coding_task,
                run_local_coding_task,
                run_verified_coding_pipeline,
            )

        tid = task['id']
        cancel_ev = threading.Event()
        with self._lock:
            self._active_cancel[tid] = cancel_ev
        worker_dir = self.data_dir / 'workers' / tid
        headers = {'Authorization': f"Bearer {sess['token']}"}
        base = sess['endpoint'].rstrip('/')
        task_role = str(task.get('role') or 'implement')
        task_pipeline = bool(task.get('pipeline', False))
        raw_scopes = task.get('scopePaths') or task.get('scope_paths') or []
        task_scopes = [str(s).strip() for s in raw_scopes if str(s).strip()] if isinstance(raw_scopes, list) else []

        self.wb.upsert_relay_task(
            tid,
            title=task.get('title', '编程任务'),
            prompt=task.get('prompt', ''),
            status='running',
            event_type='tool_start',
            event_content=f'收到手机端任务（角色：{task_role}），正在本机执行…',
        )

        def push_remote_event(kind: str, payload: dict) -> None:
            self.wb.event(tid, kind, **payload)
            try:
                requests.post(
                    f'{base}/workbench/tasks/{tid}/events',
                    headers=headers,
                    json={
                        'type': kind,
                        'tool': payload.get('tool', ''),
                        'status': payload.get('status', ''),
                        'arguments': str(payload.get('arguments') or '')[:600],
                        'content': str(payload.get('content') or '')[:3500],
                    },
                    timeout=5,
                )
            except Exception:
                pass

        def publish_approval(rec: dict) -> None:
            try:
                requests.post(
                    f'{base}/workbench/tasks/{tid}/approvals',
                    headers=headers,
                    json={
                        'tokenId': rec['token_id'],
                        'tool': rec['tool'],
                        'argsSummary': rec['args_summary'],
                        'reason': rec['reason'],
                        'expiresAt': rec['expires_at'],
                    },
                    timeout=8,
                )
            except Exception:
                pass

        approval_cb = lambda tname, targs, reason: self.wb._request_approval(
            tid, tname, targs, reason, remote_hook=publish_approval
        )

        try:
            active_runner = get_preferred_runner(self.data_dir) if os.environ.get('COWORK_CODING_RUNNER', 'auto').lower() != 'local' else 'local'
            policies = self.wb.tool_policies()
            if active_runner == 'local':
                if task_pipeline:
                    outcome = run_verified_coding_pipeline(
                        task_id=tid,
                        title=task.get('title', '编程任务'),
                        prompt=task.get('prompt', ''),
                        worker_dir=worker_dir,
                        on_event=push_remote_event,
                        is_cancelled=cancel_ev.is_set,
                        scope_paths=task_scopes,
                        steer_queue=lambda: self.wb._pop_steers(tid),
                        tool_policies=policies,
                        approval_handler=approval_cb,
                    )
                else:
                    pkt = TaskPacket(task_id=tid, role=task_role, goal=task.get('prompt', ''), scope_paths=task_scopes)
                    outcome = run_local_coding_task(
                        task_id=tid,
                        title=task.get('title', '编程任务'),
                        prompt=task.get('prompt', ''),
                        worker_dir=worker_dir,
                        on_event=push_remote_event,
                        is_cancelled=cancel_ev.is_set,
                        role=task_role,
                        task_packet=pkt,
                        steer_queue=lambda: self.wb._pop_steers(tid),
                        tool_policies=policies,
                        approval_handler=approval_cb,
                    )
            else:
                active_prompt = task.get('prompt', '')
                outcome = None
                cli_abort_cb = lambda: cancel_ev.is_set() or self.wb.is_interrupted(tid)
                for _cli_pass in range(4):
                    interrupted_only = False
                    try:
                        outcome = run_external_cli_coding_task(
                            runner_id=active_runner,
                            task_id=tid,
                            title=task.get('title', '编程任务'),
                            prompt=active_prompt,
                            worker_dir=worker_dir,
                            on_event=push_remote_event,
                            is_cancelled=cli_abort_cb,
                        )
                    except RuntimeError:
                        if self.wb.is_interrupted(tid) and not cancel_ev.is_set():
                            interrupted_only = True
                        else:
                            raise
                    if cancel_ev.is_set():
                        break
                    pending_steers = self.wb._pop_steers(tid)
                    if not pending_steers:
                        break
                    steer_text = '\n'.join(f'- {s}' for s in pending_steers)
                    msg_note = '收到手机打断纠偏，正在带新指令续接会话…' if interrupted_only else '收到手机排队纠偏，自动续接执行…'
                    push_remote_event('state', {'content': msg_note})
                    active_prompt = f'用户实时纠偏补充：\n{steer_text}\n\n请基于当前工作区现状继续调整。'
                if outcome is None:
                    raise RuntimeError('任务已取消')
            dsh_sid_file = worker_dir / 'outputs' / 'dsh_session.txt'
            dsh_sid = dsh_sid_file.read_text(encoding='utf-8').strip() if dsh_sid_file.is_file() else ''
            final_status = 'cancelled' if cancel_ev.is_set() else 'completed'
            self.wb.upsert_relay_task(
                tid,
                title=task.get('title', '编程任务'),
                prompt=task.get('prompt', ''),
                status=final_status,
                final=outcome.summary,
                error='',
                event_type='tool_end',
                event_content=outcome.summary[:4000],
            )
            requests.post(
                f'{base}/workbench/tasks/{tid}/complete',
                headers=headers,
                json={
                    'status': final_status,
                    'final': outcome.summary,
                    'error': '',
                    'artifacts': {
                        'workspace': str(self.dsh_workspace),
                        'runner': active_runner,
                        'role': task_role,
                        'dsh_session_id': dsh_sid,
                        'changed_files': outcome.changed_files,
                        'tests_passed': outcome.tests_passed,
                        'diff': outcome.diff[:80_000],
                        'test_log': outcome.test_log[:40_000],
                    },
                },
                timeout=30,
            )
        except Exception as exc:
            status = 'cancelled' if cancel_ev.is_set() else 'failed'
            self.wb.upsert_relay_task(
                tid,
                title=task.get('title', '编程任务'),
                prompt=task.get('prompt', ''),
                status=status,
                error=str(exc)[:1000],
                event_type='error',
                event_content=str(exc)[:1000],
            )
            try:
                requests.post(
                    f'{base}/workbench/tasks/{tid}/complete',
                    headers=headers,
                    json={
                        'status': status,
                        'final': '',
                        'error': str(exc)[:1000],
                        'artifacts': None,
                    },
                    timeout=20,
                )
            except Exception:
                pass
        finally:
            with self._lock:
                self._active_cancel.pop(tid, None)

    def _execute_connector_call(self, sess: dict, call: dict) -> None:
        conn = self.connectors or getattr(self.wb, 'connectors', None)
        call_id = str(call.get('id') or '').strip()
        if not call_id:
            return
        base = sess['endpoint'].rstrip('/')
        headers = {'Authorization': f"Bearer {sess['token']}"}
        if conn is None:
            try:
                requests.post(
                    f'{base}/workbench/connectors/calls/{call_id}/complete',
                    headers=headers,
                    json={'status': 'failed', 'ok': False, 'error': '桌面端连接器模块未加载'},
                    timeout=10,
                )
            except Exception:
                pass
            return

        def publish_approval(rec: dict) -> None:
            try:
                requests.post(
                    f'{base}/workbench/connectors/calls/{call_id}/complete',
                    headers=headers,
                    json={
                        'status': 'waiting_approval',
                        'ok': False,
                        'approval': {
                            'tokenId': rec['token_id'],
                            'tool': rec['tool'],
                            'argsSummary': rec['args_summary'],
                            'reason': rec['reason'],
                            'expiresAt': rec['expires_at'],
                        },
                        'error': rec['reason'],
                    },
                    timeout=8,
                )
            except Exception:
                pass

        try:
            res = conn.invoke(
                str(call.get('action') or ''),
                call.get('args') if isinstance(call.get('args'), dict) else {},
                source='relay_5g',
                approval_hook=publish_approval,
            )
        except Exception as exc:
            res = {'ok': False, 'status': 'failed', 'error': str(exc)[:240]}
        try:
            requests.post(
                f'{base}/workbench/connectors/calls/{call_id}/complete',
                headers=headers,
                json={
                    'status': res.get('status') or ('completed' if res.get('ok') else 'failed'),
                    'ok': bool(res.get('ok')),
                    'summary': str(res.get('summary') or '')[:1000],
                    'data': res.get('data'),
                    'error': str(res.get('error') or '')[:500],
                },
                timeout=20,
            )
        except Exception:
            pass

    def _loop(self) -> None:
        last_hb = 0.0
        while not self._stop_event.is_set():
            with self._lock:
                enabled = self._enabled
            if not enabled:
                with self._lock:
                    self._status = 'paused'
                self._wake_event.wait(min(self.poll_seconds, 4.0))
                self._wake_event.clear()
                continue

            sess = load_session(self.session_path)
            if not sess:
                with self._lock:
                    self._status = 'unauthenticated'
                self._wake_event.wait(min(self.poll_seconds, 4.0))
                self._wake_event.clear()
                continue

            base = sess['endpoint'].rstrip('/')
            headers = {'Authorization': f"Bearer {sess['token']}"}
            try:
                now_t = time.monotonic()
                if now_t - last_hb >= 15.0:
                    if self._send_heartbeat_once(sess):
                        last_hb = now_t
                    else:
                        with self._lock:
                            if self._status == 'unauthenticated':
                                self._wake_event.wait(self.poll_seconds)
                                self._wake_event.clear()
                                continue

                with self._lock:
                    busy = len(self._active_cancel) >= 2
                if not busy:
                    r = requests.post(f'{base}/workbench/claim', headers=headers, json={}, timeout=12)
                    if r.status_code == 401:
                        with self._lock:
                            self._status = 'unauthenticated'
                            self._last_error = '云账号登录已过期，请重新登录'
                    elif r.ok:
                        data = r.json()
                        for cid in data.get('cancelling_ids') or []:
                            with self._lock:
                                ev = self._active_cancel.get(cid)
                                if ev:
                                    ev.set()
                        for ctrl in data.get('active_controls') or []:
                            ctid = str(ctrl.get('task_id') or '')
                            if not ctid:
                                continue
                            for st in ctrl.get('steers') or []:
                                try:
                                    self.wb.steer(ctid, str(st.get('message') or ''), mode=str(st.get('mode') or 'queue'))
                                except Exception:
                                    pass
                            for ap in ctrl.get('approvals') or []:
                                dec = 'approve' if ap.get('status') == 'approved' else 'deny'
                                try:
                                    self.wb.resolve_approval(ctid, str(ap.get('token_id') or ''), dec)
                                except Exception:
                                    pass
                        conn = self.connectors or getattr(self.wb, 'connectors', None)
                        for cap in data.get('connector_approvals') or []:
                            if conn is not None:
                                dec = 'approve' if cap.get('status') == 'approved' else 'deny'
                                try:
                                    conn.resolve_approval(str(cap.get('token_id') or ''), dec)
                                except Exception:
                                    pass
                        for rpc in data.get('connector_calls') or []:
                            if isinstance(rpc, dict) and rpc.get('id'):
                                threading.Thread(target=self._execute_connector_call, args=(sess, rpc), daemon=True).start()
                        task = data.get('task')
                        if task and task.get('id'):
                            threading.Thread(target=self._execute_task, args=(sess, task), daemon=True).start()
            except Exception as exc:
                with self._lock:
                    self._status = 'error'
                    self._last_error = f'中继轮询异常：{str(exc)[:120]}'
            self._wake_event.wait(self.poll_seconds)
            self._wake_event.clear()


def run_relay_loop(session_path: Path = SESSION_FILE, poll_seconds: float = 4.0) -> None:
    sys.path.insert(0, str(APP_ROOT))
    import uvicorn
    from server import Workbench, make_app

    wb = Workbench()
    wb.import_existing_dsh_inbox_tasks()
    desktop_port = int(os.environ.get('PA_WORKBENCH_PORT', '8765'))

    def _serve_desktop() -> None:
        try:
            config = uvicorn.Config(make_app(service=wb), host='127.0.0.1', port=desktop_port, log_level='warning', access_log=False)
            uvicorn.Server(config).run()
        except Exception:
            pass

    threading.Thread(target=_serve_desktop, name='pa-desktop-workbench', daemon=True).start()
    mgr = RelayManager(wb, session_path=session_path, poll_seconds=poll_seconds)
    mgr.start()
    try:
        while True:
            time.sleep(60.0)
    except KeyboardInterrupt:
        mgr.stop()


def main() -> None:
    parser = argparse.ArgumentParser(description='Personal Assistant PC same-account relay worker')
    sub = parser.add_subparsers(dest='cmd')
    p_login = sub.add_parser('login', help='Sign in with the same Personal Assistant account as your phone')
    p_login.add_argument('--endpoint', default=DEFAULT_ENDPOINT)
    p_login.add_argument('--username', default='')
    sub.add_parser('daemon', help='Run background relay heartbeat and task worker')
    args = parser.parse_args()

    if args.cmd == 'login':
        username = args.username.strip() or input('请输入与手机端相同的账号用户名: ').strip()
        password = getpass.getpass('请输入账号密码（不会明文保存）: ')
        sess = login_account(args.endpoint, username, password)
        print(f'登录成功！账号：{sess["username"]}，电脑：{sess["host"]}')
        print('电脑后台已自动绑定该账号，手机端无需填 IP 或配对码即可直接连接！')
        # Send one immediate heartbeat so phone sees PC online right away.
        sys.path.insert(0, str(APP_ROOT))
        from coding_runner import detect_dsh_command
        dsh_ws = Path(os.environ.get('COWORK_DSH_WORKSPACE') or (DATA / 'dsh-inbox')).resolve()
        dsh_ws.mkdir(parents=True, exist_ok=True)
        requests.post(
            sess['endpoint'].rstrip('/') + '/workbench/heartbeat',
            headers={'Authorization': f"Bearer {sess['token']}"},
            json={'host': socket.gethostname(), 'coding_runner': 'dsh' if detect_dsh_command() else 'local', 'workspace': str(dsh_ws)},
            timeout=15,
        )
    else:
        run_relay_loop()


if __name__ == '__main__':
    main()
