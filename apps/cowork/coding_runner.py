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


def collect_workspace_diff(workspace: Path) -> tuple[str, list[dict]]:
    """Return (unified_diff, changed_files_list) without mutating HEAD."""
    if not workspace.exists():
        return '', []
    _init_git_baseline(workspace)
    # Mark untracked files with intent-to-add (-N) so `git diff` includes newly created files too!
    subprocess.run(['git', 'add', '-N', '.'], cwd=str(workspace), check=False, timeout=15,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    diff_proc = subprocess.run(
        ['git', 'diff', '--no-color', '--', '.'],
        cwd=str(workspace),
        capture_output=True,
        text=True,
        encoding='utf-8',
        errors='replace',
        timeout=20,
    )
    diff_text = (diff_proc.stdout or '').strip()
    status_proc = subprocess.run(
        ['git', 'status', '--porcelain'],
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
