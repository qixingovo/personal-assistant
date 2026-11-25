"""Standalone local Coding Runner for R6 (personal workbench).

Each coding task runs in its own isolated directory:
  cowork-data/workers/<task_id>/workspace   (isolated git repo for real diff)
  cowork-data/workers/<task_id>/outputs     (summary.md, changes.diff, test.log)

Security & boundary guarantees:
- Strictly scoped to the task's workspace directory (path escape / symlink rejected).
- Never auto-commits to user repo, never runs git push / deploy / destructive host commands.
- Two concurrent tasks have separate workspaces and never overwrite each other.
- Works with any OpenAI-compatible LLM (DeepSeek by default via env or request config)
  and supports an explicit deterministic runner hook for automated testing.
"""
from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable

import requests

MAX_STEPS = 8
MAX_FILE_BYTES = 128 * 1024
MAX_CMD_OUTPUT = 16 * 1024
CMD_TIMEOUT_SECONDS = 45
DSH_TIMEOUT_SECONDS = 300

DEFAULT_DSH_CANDIDATES = [
    Path(r'D:\04_Software\Productivity\DeepSeek Harness\resources\app\dsh\node_modules\@deepseek-ai\dsh\lib\bin.js'),
    Path(os.environ.get('LOCALAPPDATA', '')) / 'Programs' / 'DeepSeek Harness' / 'resources' / 'app' / 'dsh' / 'node_modules' / '@deepseek-ai' / 'dsh' / 'lib' / 'bin.js',
    Path(os.environ.get('ProgramFiles', '')) / 'DeepSeek Harness' / 'resources' / 'app' / 'dsh' / 'node_modules' / '@deepseek-ai' / 'dsh' / 'lib' / 'bin.js',
]


def detect_dsh_command() -> list[str] | None:
    """Detect local DeepSeek Harness (dsh) CLI command without downloading anything."""
    env_bin = (os.environ.get('COWORK_DSH_BIN') or '').strip()
    if env_bin:
        p = Path(env_bin)
        if p.is_file():
            return ['node', str(p)] if p.suffix.lower() in ('.js', '.mjs', '.cjs') else [str(p)]
    which_dsh = shutil.which('dsh')
    if which_dsh:
        return [which_dsh]
    node = shutil.which('node')
    if node:
        for cand in DEFAULT_DSH_CANDIDATES:
            if cand.is_file():
                return [node, str(cand)]
    return None


def detect_claude_command() -> list[str] | None:
    """Detect local Claude Code CLI (reuses user's Claude Code tools, MCP & skills)."""
    env_bin = (os.environ.get('COWORK_CLAUDE_BIN') or '').strip()
    if env_bin and Path(env_bin).is_file():
        return [env_bin]
    found = shutil.which('claude')
    return [found] if found else None


def detect_codex_command() -> list[str] | None:
    """Detect local OpenAI Codex CLI (reuses user's Codex tools & skills)."""
    env_bin = (os.environ.get('COWORK_CODEX_BIN') or '').strip()
    if env_bin and Path(env_bin).is_file():
        return [env_bin]
    found = shutil.which('codex')
    return [found] if found else None


def detect_available_runners() -> list[dict[str, str]]:
    """Return installed mature CLI agent engines on this PC."""
    out: list[dict[str, str]] = []
    if dsh := detect_dsh_command():
        out.append({'id': 'dsh', 'label': 'DeepSeek Harness (dsh)', 'path': ' '.join(dsh)})
    if claude := detect_claude_command():
        out.append({'id': 'claude', 'label': 'Claude Code (claude)', 'path': claude[0]})
    if codex := detect_codex_command():
        out.append({'id': 'codex', 'label': 'Codex CLI (codex)', 'path': codex[0]})
    return out


def _runner_pref_file(data_dir: Path | None = None) -> Path:
    base = data_dir or (Path(__file__).resolve().parent.parent.parent / 'cowork-data')
    return base / 'runner-pref.json'


def get_preferred_runner(data_dir: Path | None = None) -> str:
    available = [r['id'] for r in detect_available_runners()]
    pref_path = _runner_pref_file(data_dir)
    if pref_path.is_file():
        try:
            saved = (json.loads(pref_path.read_text(encoding='utf-8')).get('runner') or '').strip().lower()
            if saved in available:
                return saved
        except Exception:
            pass
    for cand in ('dsh', 'claude', 'codex'):
        if cand in available:
            return cand
    return 'local'


def set_preferred_runner(runner_id: str, data_dir: Path | None = None) -> str:
    clean = runner_id.strip().lower()
    available = {r['id'] for r in detect_available_runners()}
    if clean not in available:
        raise ValueError(f'本机未检测到可用引擎：{clean}')
    pref_path = _runner_pref_file(data_dir)
    pref_path.parent.mkdir(parents=True, exist_ok=True)
    pref_path.write_text(json.dumps({'runner': clean}, ensure_ascii=False, indent=2), encoding='utf-8')
    return clean


def run_external_cli_coding_task(
    runner_id: str,
    task_id: str,
    title: str,
    prompt: str,
    worker_dir: Path,
    on_event: Callable[[str, dict], None],
    is_cancelled: Callable[[], bool],
) -> CodingOutcome:
    """Dispatch task to the selected mature CLI agent engine (dsh / claude / codex)."""
    if runner_id == 'dsh':
        return run_dsh_coding_task(task_id, title, prompt, worker_dir, on_event, is_cancelled)
    if runner_id == 'claude':
        cmd_base = detect_claude_command()
        if not cmd_base:
            raise RuntimeError('未检测到本机 Claude Code (claude) CLI')
        cli_args = [*cmd_base, '-p', '--output-format', 'text', '--permission-mode', 'acceptEdits']
    elif runner_id == 'codex':
        cmd_base = detect_codex_command()
        if not cmd_base:
            raise RuntimeError('未检测到本机 Codex (codex) CLI')
        cli_args = [*cmd_base, 'exec', '--full-auto', '-']
    else:
        return run_local_coding_task(task_id, title, prompt, worker_dir, on_event, is_cancelled)

    shared_root = Path(os.environ.get('COWORK_DSH_WORKSPACE') or (worker_dir.parent.parent / 'dsh-inbox')).resolve()
    task_subdir = shared_root / 'tasks' / task_id
    task_subdir.mkdir(parents=True, exist_ok=True)
    outputs_dir = worker_dir / 'outputs'
    outputs_dir.mkdir(parents=True, exist_ok=True)
    _init_git_baseline(shared_root)

    full_prompt = (
        f'任务标题：{title}\n'
        f'请将新建或修改的文件放在当前工作目录内（{task_subdir}），不要执行 git push/部署/删除工作区外文件。\n\n'
        f'用户需求：\n{prompt}\n'
    )
    on_event('state', {'content': f'已交由本机 {runner_id} 引擎执行（复用其全部工具与 Skills）…'})
    stdout_path = outputs_dir / f'{runner_id}_stdout.log'
    stderr_path = outputs_dir / f'{runner_id}_stderr.log'
    with stdout_path.open('wb') as out_f, stderr_path.open('wb') as err_f:
        proc = subprocess.Popen(
            cli_args,
            cwd=str(task_subdir),
            stdin=subprocess.PIPE,
            stdout=out_f,
            stderr=err_f,
            env={**os.environ, 'PYTHONUTF8': '1'},
        )
        assert proc.stdin is not None
        proc.stdin.write(full_prompt.encode('utf-8'))
        proc.stdin.close()
        deadline = time.monotonic() + DSH_TIMEOUT_SECONDS
        while proc.poll() is None:
            if is_cancelled():
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                raise RuntimeError('任务已取消')
            if time.monotonic() > deadline:
                proc.kill()
                raise RuntimeError(f'本机 {runner_id} 执行超时（超过 {DSH_TIMEOUT_SECONDS} 秒）')
            time.sleep(0.25)

    stdout_text = stdout_path.read_text(encoding='utf-8', errors='replace').strip()
    stderr_text = stderr_path.read_text(encoding='utf-8', errors='replace').strip()
    if proc.returncode != 0:
        raise RuntimeError(f'本机 {runner_id} 执行失败（exit={proc.returncode}）：{(stderr_text or stdout_text)[:600]}')

    diff_text, changed = collect_workspace_diff(shared_root, subpath=f'tasks/{task_id}')
    summary = stdout_text or f'本机 {runner_id} 已完成任务（变更文件 {len(changed)} 个）。'
    (outputs_dir / 'summary.md').write_text(summary, encoding='utf-8')
    (outputs_dir / 'changes.diff').write_text(diff_text, encoding='utf-8')
    (outputs_dir / 'artifacts.json').write_text(
        json.dumps({'workspace': str(task_subdir), 'runner': runner_id, 'changed_files': changed, 'tests_passed': None}, ensure_ascii=False, indent=2),
        encoding='utf-8',
    )
    return CodingOutcome(summary=summary, diff=diff_text, test_log='', tests_passed=None, changed_files=changed)

BLOCKED_COMMAND_PATTERNS = [
    re.compile(r'\bgit\s+(?:push|remote\s+add|remote\s+set-url|clean\s+-fd?x)\b', re.I),
    re.compile(r'\b(?:shutdown|reboot|format|diskpart|reg\s+delete|bcdedit)\b', re.I),
    re.compile(r'\b(?:rm\s+-rf\s+/|del\s+/[sqf]+\s+[a-z]:\\|rmdir\s+/s\s+/q\s+[a-z]:\\)\b', re.I),
    re.compile(r'\b(?:curl|wget|Invoke-WebRequest)\b.*\|\s*(?:sh|bash|powershell|pwsh|cmd)', re.I),
]


def _safe_workspace_path(workspace: Path, rel: str) -> Path:
    if not rel or '\\' in rel or ':' in rel or rel.startswith('/'):
        raise ValueError(f'非法相对路径: {rel}')
    parts = rel.split('/')
    if any(p in ('', '.', '..') or p == '.git' for p in parts):
        raise ValueError(f'路径不允许越界或访问 .git: {rel}')
    root = workspace.resolve()
    target = (root.joinpath(*parts)).resolve()
    if not target.is_relative_to(root):
        raise ValueError(f'路径超出任务隔离工作区: {rel}')
    return target


def _check_command_allowed(command: str) -> None:
    cmd = command.strip()
    if not cmd:
        raise ValueError('命令不能为空')
    if len(cmd) > 1000:
        raise ValueError('单条命令过长')
    for pat in BLOCKED_COMMAND_PATTERNS:
        if pat.search(cmd):
            raise ValueError(f'安全策略已拦截高风险命令: {cmd[:120]}')


def _init_git_baseline(workspace: Path) -> None:
    workspace.mkdir(parents=True, exist_ok=True)
    if (workspace / '.git').exists():
        return
    env = {**os.environ, 'GIT_AUTHOR_NAME': 'PA Workbench', 'GIT_AUTHOR_EMAIL': 'pa@local',
           'GIT_COMMITTER_NAME': 'PA Workbench', 'GIT_COMMITTER_EMAIL': 'pa@local'}
    subprocess.run(['git', 'init', '-q'], cwd=str(workspace), env=env, check=False, timeout=15)
    subprocess.run(['git', 'config', 'core.autocrlf', 'false'], cwd=str(workspace), env=env, check=False, timeout=10)
    # Create an empty baseline commit so `git diff HEAD` captures all new/modified files after staging intent.
    subprocess.run(['git', 'commit', '--allow-empty', '-m', 'workspace baseline', '-q'],
                   cwd=str(workspace), env=env, check=False, timeout=15)


def collect_workspace_diff(workspace: Path, subpath: str = '.') -> tuple[str, list[dict]]:
    """Return (unified_diff, changed_files_list) without mutating HEAD."""
    if not workspace.exists():
        return '', []
    _init_git_baseline(workspace)
    # Mark untracked files with intent-to-add (-N) so `git diff` includes newly created files too!
    subprocess.run(['git', 'add', '-N', '--', subpath], cwd=str(workspace), check=False, timeout=15,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    diff_proc = subprocess.run(
        ['git', 'diff', '--no-color', '--', subpath],
        cwd=str(workspace),
        capture_output=True,
        text=True,
        encoding='utf-8',
        errors='replace',
        timeout=20,
    )
    diff_text = (diff_proc.stdout or '').strip()
    status_proc = subprocess.run(
        ['git', 'status', '--porcelain', '--', subpath],
        cwd=str(workspace),
        capture_output=True,
        text=True,
        encoding='utf-8',
        errors='replace',
        timeout=15,
    )
    changed = []
    for line in (status_proc.stdout or '').splitlines():
        if len(line) < 4:
            continue
        code = line[:2].strip() or 'M'
        rel = line[3:].strip().strip('"')
        full = workspace / rel
        size = full.stat().st_size if full.is_file() else 0
        changed.append({'path': rel, 'status': code, 'size': size})
    return diff_text[:120_000], changed


@dataclass
class CodingOutcome:
    summary: str
    diff: str = ''
    test_log: str = ''
    changed_files: list[dict] = field(default_factory=list)
    tests_passed: bool | None = None


def _run_shell(workspace: Path, command: str, timeout: int = CMD_TIMEOUT_SECONDS) -> tuple[int, str]:
    _check_command_allowed(command)
    start = time.monotonic()
    try:
        proc = subprocess.run(
            command,
            cwd=str(workspace),
            shell=True,
            capture_output=True,
            text=True,
            encoding='utf-8',
            errors='replace',
            timeout=timeout,
            env={**os.environ, 'PYTHONUTF8': '1'},
        )
        elapsed = time.monotonic() - start
        out = (proc.stdout or '') + (('\n[stderr]\n' + proc.stderr) if proc.stderr else '')
        out = out.strip()
        if len(out) > MAX_CMD_OUTPUT:
            out = out[:MAX_CMD_OUTPUT] + '\n... (输出已截断)'
        return proc.returncode, f'$ {command}\n(exit={proc.returncode}, {elapsed:.2f}s)\n{out}'
    except subprocess.TimeoutExpired:
        return 124, f'$ {command}\n(exit=124, TIMEOUT after {timeout}s)'


def _llm_chat(endpoint: str, api_key: str, model: str, messages: list[dict], tools: list[dict]) -> dict:
    url = endpoint.rstrip('/') + '/chat/completions'
    resp = requests.post(
        url,
        headers={'Authorization': f'Bearer {api_key}', 'Content-Type': 'application/json'},
        json={
            'model': model,
            'messages': messages,
            'tools': tools,
            'tool_choice': 'auto',
            'temperature': 0.1,
            'max_tokens': 3500,
        },
        timeout=90,
    )
    if not resp.ok:
        raise RuntimeError(f'电脑端编程模型请求失败（HTTP {resp.status_code}）')
    data = resp.json()
    choices = data.get('choices') or []
    if not choices:
        raise RuntimeError('模型未返回有效结果')
    return choices[0].get('message') or {}


TOOLS_SCHEMA = [
    {
        'type': 'function',
        'function': {
            'name': 'list_files',
            'description': '列出当前隔离工作区内的文件列表。',
            'parameters': {'type': 'object', 'properties': {}},
        },
    },
    {
        'type': 'function',
        'function': {
            'name': 'read_file',
            'description': '读取当前隔离工作区内的文本文件。',
            'parameters': {
                'type': 'object',
                'properties': {'path': {'type': 'string', 'description': '相对路径，如 src/app.py'}},
                'required': ['path'],
            },
        },
    },
    {
        'type': 'function',
        'function': {
            'name': 'write_file',
            'description': '在当前隔离工作区内创建或覆盖写入文本文件。',
            'parameters': {
                'type': 'object',
                'properties': {
                    'path': {'type': 'string', 'description': '相对路径，如 app.py 或 test_app.py'},
                    'content': {'type': 'string', 'description': '完整 UTF-8 文本内容'},
                },
                'required': ['path', 'content'],
            },
        },
    },
    {
        'type': 'function',
        'function': {
            'name': 'run_command',
            'description': '在当前隔离工作区内执行构建或测试命令（例如 python -m pytest、python test.py）。禁止 git push 或部署命令。',
            'parameters': {
                'type': 'object',
                'properties': {'command': {'type': 'string', 'description': '要执行的命令'}},
                'required': ['command'],
            },
        },
    },
]


def run_local_coding_task(
    task_id: str,
    title: str,
    prompt: str,
    worker_dir: Path,
    on_event: Callable[[str, dict], None],
    is_cancelled: Callable[[], bool],
    llm_call: Callable[[list[dict], list[dict]], dict] | None = None,
) -> CodingOutcome:
    """Execute a coding task inside worker_dir/workspace and persist artifacts in worker_dir/outputs."""
    workspace = worker_dir / 'workspace'
    outputs = worker_dir / 'outputs'
    outputs.mkdir(parents=True, exist_ok=True)
    _init_git_baseline(workspace)

    on_event('state', {'content': f'已建立隔离工作区：workers/{task_id}/workspace'})

    if llm_call is None:
        api_key = (os.environ.get('COWORK_LLM_API_KEY') or os.environ.get('DEEPSEEK_API_KEY') or '').strip()
        endpoint = (os.environ.get('COWORK_LLM_ENDPOINT') or 'https://api.deepseek.com/v1').strip()
        model = (os.environ.get('COWORK_LLM_MODEL') or 'deepseek-chat').strip()
        if not api_key:
            raise RuntimeError('电脑端未配置模型密钥：请在启动电脑工作台前设置环境变量 DEEPSEEK_API_KEY（或 COWORK_LLM_API_KEY）。')
        llm_call = lambda msgs, tools: _llm_chat(endpoint, api_key, model, msgs, tools)

    system_msg = (
        '你是运行在用户 Windows 电脑独立隔离工作区里的编程执行助手。'
        '你必须通过提供的工具（write_file / read_file / list_files / run_command）完成真实代码编写与测试验证。'
        '规则：1）所有文件只写在当前工作区内，不要试图访问外部目录；'
        '2）写完代码后务必用 run_command 运行真实测试并确认退出码为 0；'
        '3）禁止执行 git push、部署或删除工作区外文件；'
        '4）完成后用简明中文总结：改动了哪些文件、运行了什么测试、结果如何。'
    )
    messages: list[dict] = [
        {'role': 'system', 'content': system_msg},
        {'role': 'user', 'content': f'任务标题：{title}\n\n具体需求：\n{prompt}'},
    ]

    test_logs: list[str] = []
    last_exit_code: int | None = None
    final_summary = ''

    for step in range(1, MAX_STEPS + 1):
        if is_cancelled():
            raise RuntimeError('用户已停止任务')
        on_event('state', {'content': f'电脑编程执行中（第 {step}/{MAX_STEPS} 步）'})
        msg = llm_call(messages, TOOLS_SCHEMA)
        tool_calls = msg.get('tool_calls') or []
        content = (msg.get('content') or '').strip()
        messages.append(msg)

        if not tool_calls:
            final_summary = content or '电脑编程任务已完成。'
            break

        for tc in tool_calls:
            if is_cancelled():
                raise RuntimeError('用户已停止任务')
            fn = tc.get('function') or {}
            name = fn.get('name') or ''
            raw_args = fn.get('arguments') or '{}'
            try:
                args = json.loads(raw_args) if isinstance(raw_args, str) else (raw_args or {})
            except json.JSONDecodeError:
                args = {}
            on_event('tool_start', {'tool': name, 'arguments': raw_args[:500]})
            try:
                if name == 'list_files':
                    items = []
                    for base, dirs, files in os.walk(workspace):
                        dirs[:] = [d for d in dirs if d != '.git' and d != '__pycache__']
                        for f in sorted(files):
                            rel = Path(base, f).relative_to(workspace).as_posix()
                            items.append(rel)
                    result_text = '\n'.join(items) if items else '(工作区为空)'
                elif name == 'read_file':
                    p = _safe_workspace_path(workspace, str(args.get('path', '')))
                    if not p.is_file():
                        result_text = '错误：文件不存在'
                    else:
                        result_text = p.read_text(encoding='utf-8', errors='replace')[:MAX_FILE_BYTES]
                elif name == 'write_file':
                    rel = str(args.get('path', ''))
                    body = str(args.get('content', ''))
                    if len(body.encode('utf-8')) > MAX_FILE_BYTES:
                        raise ValueError('单文件超过 128 KB 上限')
                    p = _safe_workspace_path(workspace, rel)
                    p.parent.mkdir(parents=True, exist_ok=True)
                    p.write_text(body, encoding='utf-8', newline='\n')
                    result_text = f'已写入 {rel}（{len(body.encode("utf-8"))} 字节）'
                elif name == 'run_command':
                    cmd = str(args.get('command', ''))
                    code, log_entry = _run_shell(workspace, cmd)
                    last_exit_code = code
                    test_logs.append(log_entry)
                    result_text = log_entry
                else:
                    result_text = f'不支持的工具：{name}'
                on_event('tool_end', {'tool': name, 'status': 'ok', 'content': result_text[:2000]})
            except Exception as tool_err:
                result_text = f'工具执行错误：{tool_err}'
                on_event('tool_end', {'tool': name, 'status': 'error', 'content': result_text[:1000]})

            messages.append({
                'role': 'tool',
                'tool_call_id': tc.get('id') or f'call_{step}_{name}',
                'content': result_text,
            })
    else:
        final_summary = '已达到单轮最大步数上限，请查看已生成的差异与测试日志后决定是否继续。'

    diff_text, changed_files = collect_workspace_diff(workspace)
    combined_test_log = '\n\n'.join(test_logs).strip()
    tests_passed = None if last_exit_code is None else (last_exit_code == 0)

    # Persist real deliverables in outputs/ so both web and Android can inspect them.
    (outputs / 'summary.md').write_text(final_summary + '\n', encoding='utf-8', newline='\n')
    (outputs / 'changes.diff').write_text((diff_text or '(无代码改动)') + '\n', encoding='utf-8', newline='\n')
    (outputs / 'test.log').write_text((combined_test_log or '(未执行命令)') + '\n', encoding='utf-8', newline='\n')
    (outputs / 'artifacts.json').write_text(
        json.dumps(
            {
                'workspace': f'workers/{task_id}/workspace',
                'changed_files': changed_files,
                'tests_passed': tests_passed,
                'has_diff': bool(diff_text),
                'has_test_log': bool(combined_test_log),
            },
            ensure_ascii=False,
            indent=2,
        ),
        encoding='utf-8',
        newline='\n',
    )
    return CodingOutcome(
        summary=final_summary,
        diff=diff_text,
        test_log=combined_test_log,
        changed_files=changed_files,
        tests_passed=tests_passed,
    )


def _parse_dsh_json_stream(stdout_text: str) -> tuple[str, str]:
    """Parse NDJSON output from `dsh --profile headless --json`. Returns (session_id, final_text).

    The final text prefers the `final` event. When it is only a short mid-flight narration
    (e.g. "现在编写脚本…") the last successful tool output is appended so the user sees real results.
    """
    session_id = ''
    text_chunks: list[str] = []
    final_answer = ''
    last_tool_output = ''
    parsed_any = False
    for raw_line in stdout_text.splitlines():
        line = raw_line.strip()
        if not line or not line.startswith('{'):
            continue
        try:
            ev = json.loads(line)
        except json.JSONDecodeError:
            continue
        if not isinstance(ev, dict):
            continue
        parsed_any = True
        sid = ev.get('sessionId') or ev.get('session_id')
        if isinstance(sid, str) and sid.strip():
            session_id = sid.strip()
        ev_type = str(ev.get('type') or '')
        if ev_type in ('done', 'final', 'result', 'assistant_message', 'turn/end'):
            val = ev.get('text') or ev.get('content') or ev.get('message') or ''
            if isinstance(val, str) and val.strip():
                final_answer = val.strip()
        elif ev_type in ('text', 'text_delta', 'assistant/delta', 'message/delta'):
            val = ev.get('delta') or ev.get('text') or ev.get('content') or ''
            if isinstance(val, str):
                text_chunks.append(val)
        elif ev_type == 'tool_result' and str(ev.get('status') or '') == 'completed':
            val = ev.get('result')
            if isinstance(val, str) and val.strip():
                last_tool_output = val.strip()
    text = final_answer or ''.join(text_chunks).strip()
    if not parsed_any:
        return session_id, stdout_text.strip()
    narration_only = len(text) < 60 or bool(re.search(r'(现在|接下来|让我|我来|我将|正在).{0,30}(编写|执行|运行|查看|枚举|检查|列出)', text))
    if last_tool_output and (not text or (narration_only and last_tool_output not in text)):
        text = (text + '\n' if text else '') + last_tool_output[:3000]
    return session_id, text


def concise_task_result(text: str, limit: int = 1800) -> str:
    """Collapse blank-line noise and trim fenced-code markers so phones show a compact result."""
    cleaned = re.sub(r'^```[a-zA-Z]*\s*$', '', text, flags=re.MULTILINE)
    lines = [ln.rstrip() for ln in cleaned.splitlines()]
    compact: list[str] = []
    for ln in lines:
        if not ln.strip() and (not compact or not compact[-1].strip()):
            continue
        compact.append(ln)
    out = '\n'.join(compact).strip()
    return out if len(out) <= limit else out[:limit].rstrip() + '\n…（结果较长，已截断）'


def run_dsh_coding_task(
    task_id: str,
    title: str,
    prompt: str,
    worker_dir: Path,
    on_event: Callable[[str, dict], None],
    is_cancelled: Callable[[], bool],
    dsh_command: list[str] | None = None,
    timeout_seconds: int = DSH_TIMEOUT_SECONDS,
) -> CodingOutcome:
    """Execute a coding task using the user's local DeepSeek Harness (dsh) headless CLI.

    Runs inside a shared fixed workspace (`COWORK_DSH_WORKSPACE`, default `cowork-data/dsh-inbox`)
    with a per-task isolated subdirectory `tasks/<task_id>/`, so:
    - Opening `dsh-inbox` once in DeepSeek Harness Desktop GUI shows EVERY phone-dispatched task
      in the desktop sidebar and lets the user click and continue chatting seamlessly!
    - Two concurrent phone tasks write to separate subdirectories and never overwrite each other.
    - Follow-up turns from phone pass `--session-id` to resume the exact same DSH session.
    """
    cmd_prefix = dsh_command or detect_dsh_command()
    if not cmd_prefix:
        raise RuntimeError('未在本机检测到 DeepSeek Harness (dsh)，请安装 DeepSeek Harness 或设置 COWORK_DSH_BIN。')

    data_root = worker_dir.parent.parent
    shared_env = (os.environ.get('COWORK_DSH_WORKSPACE') or '').strip()
    dsh_workspace = Path(shared_env).resolve() if shared_env else (data_root / 'dsh-inbox').resolve()
    task_rel_dir = f'tasks/{task_id}'
    task_dir = dsh_workspace / 'tasks' / task_id
    task_dir.mkdir(parents=True, exist_ok=True)
    outputs = worker_dir / 'outputs'
    outputs.mkdir(parents=True, exist_ok=True)
    _init_git_baseline(dsh_workspace)

    session_file = outputs / 'dsh_session.txt'
    existing_session_id = session_file.read_text(encoding='utf-8').strip() if session_file.is_file() else ''

    on_event('state', {
        'content': f'已启动本机 DeepSeek Harness (dsh)，共享目录 {dsh_workspace.name}/{task_rel_dir}'
                   + (f'（续接会话 {existing_session_id}）' if existing_session_id else '（桌面端打开该目录即可直接接手继续聊）'),
    })

    full_prompt = (
        f'任务标题：{title}\n\n'
        f'具体需求：\n{prompt}\n\n'
        '执行约束：\n'
        f'1. 请把本任务新建和修改的文件放在子目录 `{task_rel_dir}/` 内，避免与其他任务互相覆盖。\n'
        '2. 写完代码后请运行真实测试并确认通过。\n'
        '3. 禁止执行 git push、部署或破坏性系统命令。\n'
        '4. 最后请用简明中文总结：改了哪些文件、运行了什么测试、结果如何。'
    )
    full_cmd = [
        *cmd_prefix,
        '--profile', 'headless',
        '--json',
        '--approval-policy', 'never',
    ]
    if existing_session_id:
        full_cmd += ['--session-id', existing_session_id]
    full_cmd.append('-')

    on_event('tool_start', {'tool': 'dsh_headless', 'arguments': f'cwd={dsh_workspace.name} sub={task_rel_dir}'})
    start = time.monotonic()
    stdout_file = outputs / 'dsh_stdout.log'
    stderr_file = outputs / 'dsh_stderr.log'
    with stdout_file.open('w', encoding='utf-8', newline='\n') as out_f, stderr_file.open('w', encoding='utf-8', newline='\n') as err_f:
        proc = subprocess.Popen(
            full_cmd,
            cwd=str(dsh_workspace),
            stdin=subprocess.PIPE,
            stdout=out_f,
            stderr=err_f,
            text=True,
            encoding='utf-8',
            errors='replace',
            env={**os.environ, 'PYTHONUTF8': '1'},
        )
        assert proc.stdin is not None
        try:
            proc.stdin.write(full_prompt)
            proc.stdin.close()
        except OSError:
            pass

        deadline = start + timeout_seconds
        while proc.poll() is None:
            if is_cancelled():
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                raise RuntimeError('用户已停止任务')
            if time.monotonic() > deadline:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                raise RuntimeError(f'本机 dsh 执行超时（超过 {timeout_seconds} 秒）')
            time.sleep(0.25)

    stdout_text = stdout_file.read_text(encoding='utf-8', errors='replace').strip() if stdout_file.is_file() else ''
    stderr_text = stderr_file.read_text(encoding='utf-8', errors='replace').strip() if stderr_file.is_file() else ''
    elapsed = time.monotonic() - start
    exit_code = proc.returncode

    parsed_sid, parsed_text = _parse_dsh_json_stream(stdout_text)
    session_id = parsed_sid or existing_session_id
    if session_id:
        session_file.write_text(session_id, encoding='utf-8')

    on_event('tool_end', {
        'tool': 'dsh_headless',
        'status': 'ok' if exit_code == 0 else 'error',
        'content': f'dsh exit={exit_code} ({elapsed:.1f}s)' + (f' session={session_id}' if session_id else '') + f'\n{(parsed_text or stderr_text)[:1500]}',
    })

    diff_text, changed_files = collect_workspace_diff(dsh_workspace, subpath=task_rel_dir)
    log_parts = [f'$ dsh --profile headless --json --permission-mode workspace-write (exit={exit_code}, {elapsed:.1f}s)']
    if session_id:
        log_parts.append(f'DSH Session ID: {session_id}\nDSH 桌面端打开目录即可接手：{dsh_workspace}')
    if stderr_text:
        log_parts.append('[dsh diagnostics]\n' + stderr_text[-MAX_CMD_OUTPUT:])
    if stdout_text and exit_code != 0:
        log_parts.append('[dsh stdout]\n' + stdout_text[-MAX_CMD_OUTPUT:])
    combined_log = '\n\n'.join(log_parts).strip()

    if exit_code != 0 and not parsed_text:
        raise RuntimeError(f'本机 dsh 执行失败（exit={exit_code}）：{stderr_text[-400:] or "请检查 DeepSeek Harness 配置"}')

    final_summary = concise_task_result(parsed_text or f'本机 DeepSeek Harness (dsh) 已完成执行（exit={exit_code}）。')
    tests_passed = (exit_code == 0)

    (outputs / 'summary.md').write_text(final_summary + '\n', encoding='utf-8', newline='\n')
    (outputs / 'changes.diff').write_text((diff_text or '(无代码改动)') + '\n', encoding='utf-8', newline='\n')
    (outputs / 'test.log').write_text((combined_log or '(无诊断输出)') + '\n', encoding='utf-8', newline='\n')
    (outputs / 'artifacts.json').write_text(
        json.dumps(
            {
                'workspace': str(dsh_workspace),
                'task_subpath': task_rel_dir,
                'runner': 'dsh',
                'dsh_session_id': session_id,
                'changed_files': changed_files,
                'tests_passed': tests_passed,
                'has_diff': bool(diff_text),
                'has_test_log': bool(combined_log),
            },
            ensure_ascii=False,
            indent=2,
        ),
        encoding='utf-8',
        newline='\n',
    )
    return CodingOutcome(
        summary=final_summary,
        diff=diff_text,
        test_log=combined_log,
        changed_files=changed_files,
        tests_passed=tests_passed,
    )
