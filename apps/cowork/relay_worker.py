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


def run_relay_loop(session_path: Path = SESSION_FILE, poll_seconds: float = 4.0) -> None:
    sys.path.insert(0, str(APP_ROOT))
    import uvicorn
    from agent_guards import TaskPacket
    from coding_runner import (
        detect_dsh_command,
        get_preferred_runner,
        run_external_cli_coding_task,
        run_local_coding_task,
        run_verified_coding_pipeline,
    )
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

    host = socket.gethostname()
    dsh_workspace = Path(os.environ.get('COWORK_DSH_WORKSPACE') or (DATA / 'dsh-inbox')).resolve()
    dsh_workspace.mkdir(parents=True, exist_ok=True)
    active_cancel: dict[str, threading.Event] = {}
    lock = threading.Lock()

    def execute_task(sess: dict, task: dict) -> None:
        tid = task['id']
        cancel_ev = threading.Event()
        with lock:
            active_cancel[tid] = cancel_ev
        worker_dir = DATA / 'workers' / tid
        headers = {'Authorization': f"Bearer {sess['token']}"}
        base = sess['endpoint'].rstrip('/')
        task_role = str(task.get('role') or 'implement')
        task_pipeline = bool(task.get('pipeline', False))
        raw_scopes = task.get('scopePaths') or task.get('scope_paths') or []
        task_scopes = [str(s).strip() for s in raw_scopes if str(s).strip()] if isinstance(raw_scopes, list) else []

        wb.upsert_relay_task(
            tid,
            title=task.get('title', '编程任务'),
            prompt=task.get('prompt', ''),
            status='running',
            event_type='tool_start',
            event_content=f'收到手机端任务（角色：{task_role}），正在本机执行…',
        )

        def push_remote_event(kind: str, payload: dict) -> None:
            wb.event(tid, kind, **payload)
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

        approval_cb = lambda tname, targs, reason: wb._request_approval(
            tid, tname, targs, reason, remote_hook=publish_approval
        )

        try:
            active_runner = get_preferred_runner(DATA) if os.environ.get('COWORK_CODING_RUNNER', 'auto').lower() != 'local' else 'local'
            policies = wb.tool_policies()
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
                        steer_queue=lambda: wb._pop_steers(tid),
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
                        steer_queue=lambda: wb._pop_steers(tid),
                        tool_policies=policies,
                        approval_handler=approval_cb,
                    )
            else:
                active_prompt = task.get('prompt', '')
                outcome = None
                cli_abort_cb = lambda: cancel_ev.is_set() or wb.is_interrupted(tid)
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
                        if wb.is_interrupted(tid) and not cancel_ev.is_set():
                            interrupted_only = True
                        else:
                            raise
                    if cancel_ev.is_set():
                        break
                    pending_steers = wb._pop_steers(tid)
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
            wb.upsert_relay_task(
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
                        'workspace': str(dsh_workspace),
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
            wb.upsert_relay_task(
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
            with lock:
                active_cancel.pop(tid, None)

    last_hb = 0.0
    while True:
        sess = load_session(session_path)
        if not sess:
            time.sleep(10.0)
            continue
        base = sess['endpoint'].rstrip('/')
        headers = {'Authorization': f"Bearer {sess['token']}"}
        runner = 'dsh' if detect_dsh_command() else 'local'
        try:
            now_t = time.monotonic()
            if now_t - last_hb >= 15.0:
                requests.post(
                    f'{base}/workbench/heartbeat',
                    headers=headers,
                    json={'host': host, 'coding_runner': runner, 'workspace': str(dsh_workspace)},
                    timeout=12,
                )
                last_hb = now_t

            with lock:
                busy = len(active_cancel) >= 2
            if not busy:
                r = requests.post(f'{base}/workbench/claim', headers=headers, json={}, timeout=12)
                if r.ok:
                    data = r.json()
                    for cid in data.get('cancelling_ids') or []:
                        with lock:
                            ev = active_cancel.get(cid)
                            if ev:
                                ev.set()
                    for ctrl in data.get('active_controls') or []:
                        ctid = str(ctrl.get('task_id') or '')
                        if not ctid:
                            continue
                        for st in ctrl.get('steers') or []:
                            try:
                                wb.steer(ctid, str(st.get('message') or ''), mode=str(st.get('mode') or 'queue'))
                            except Exception:
                                pass
                        for ap in ctrl.get('approvals') or []:
                            dec = 'approve' if ap.get('status') == 'approved' else 'deny'
                            try:
                                wb.resolve_approval(ctid, str(ap.get('token_id') or ''), dec)
                            except Exception:
                                pass
                    task = data.get('task')
                    if task and task.get('id'):
                        threading.Thread(target=execute_task, args=(sess, task), daemon=True).start()
        except Exception:
            pass
        time.sleep(poll_seconds)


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
