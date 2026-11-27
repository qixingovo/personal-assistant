"""
PC Workbench Agent 安全护栏、任务包契约、并行锁与 Trident 上下文压缩（Phase 1）。
借鉴 claw-code 的分层防线：
  1. 词法命令意图分类与权限拦截（validate_shell_command）
  2. Role 权限与 TaskPacket 作用域约束（TaskPacket / validate_task_packet）
  3. 同一工作区/分支互斥锁（BranchLockManager）
  4. 一次性审批令牌注册表（ApprovalTokenRegistry）
  5. 结构化故障分级与限次恢复账本（RecoveryLedger / classify_worker_failure）
  6. Trident 三级确定性上下文压缩（trident_compact_messages）
"""

from __future__ import annotations

from dataclasses import dataclass, field
import hashlib
import json
from pathlib import Path
import re
import threading
import time
from typing import Any


VALID_ROLES = ('explore', 'plan', 'verification', 'implement')
READ_ONLY_ROLES = frozenset({'explore', 'plan', 'verification'})

PERMISSION_RANKS = {
    'read-only': 0,
    'prompt': 1,
    'workspace-write': 2,
    'danger-full-access': 3,
    'allow': 3,
}


def privilege_rank(mode: str) -> int:
    return PERMISSION_RANKS.get(mode, 0)


@dataclass
class CommandValidation:
    allowed: bool
    action: str  # 'allow' | 'prompt' | 'block'
    intent: str  # 'read_only' | 'workspace_write' | 'network_external' | 'destructive' | 'privilege_escalation'
    reason: str = ''
    matched_rule: str = ''
    segments: list[str] = field(default_factory=list)


_INTENT_SEVERITY = {
    'read_only': 0,
    'workspace_write': 1,
    'network_external': 2,
    'destructive': 3,
    'privilege_escalation': 4,
}

_PRIVILEGE_ESCALATION_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ('sudo_su_elevation', re.compile(r'(?:^|\s)(?:sudo|su|doas|pkexec|runas)(?:\s|$)', re.I)),
    ('setuid_chmod', re.compile(r'\bchmod\s+[u+]*s\b', re.I)),
]

_BLOCKED_DESTRUCTIVE_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ('rm_root_wildcard', re.compile(r'\brm\s+(?:-[a-zA-Z]*[rf][a-zA-Z]*\s+)+(?:\/\*?|~\/?\*?|\$HOME\/?\*?|\.\s*$|\.\.\s*$)', re.I)),
    ('rm_rf_abs', re.compile(r'\brm\s+-[a-zA-Z]*r[a-zA-Z]*f[a-zA-Z]*\s+\/[^\s]*', re.I)),
    ('rm_fr_abs', re.compile(r'\brm\s+-[a-zA-Z]*f[a-zA-Z]*r[a-zA-Z]*\s+\/[^\s]*', re.I)),
    ('disk_format', re.compile(r'\b(?:mkfs(?:\.[a-z0-9]+)?|fdisk|parted|format\s+[a-z]:)\b', re.I)),
    ('dd_device_write', re.compile(r'\bdd\b[^|;\n]*\bof=/dev/', re.I)),
    ('system_shutdown', re.compile(r'\b(?:shutdown|reboot|halt|poweroff|init\s+[06])\b', re.I)),
    ('fork_bomb', re.compile(r':\(\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:')),
    ('pipe_to_shell', re.compile(r'\b(?:curl|wget|iwr|irm)\b[^|\n]*\|\s*(?:sh|bash|zsh|pwsh|powershell|iex)\b', re.I)),
    ('windows_drive_wipe', re.compile(r'\b(?:del\s+/[sqf]+|rd\s+/[sq]+|rmdir\s+/[sq]+|Remove-Item\b[^\n]*-Recurse)\s+[a-z]:\\', re.I)),
    ('chmod_root_777', re.compile(r'\bchmod\s+-R\s+777\s+/(?:\s|$)', re.I)),
]

_PROMPT_DESTRUCTIVE_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ('git_force_push', re.compile(r'\bgit\s+push\b[^\n]*(?:--force|-f\b|--force-with-lease)', re.I)),
    ('git_reset_hard', re.compile(r'\bgit\s+reset\s+--hard\b', re.I)),
    ('git_clean_force', re.compile(r'\bgit\s+clean\s+-[a-zA-Z]*f', re.I)),
]

_NETWORK_EXTERNAL_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ('network_cli', re.compile(r'\b(?:curl|wget|nc|ncat|netcat|ssh|scp|sftp|rsync|ftp|telnet|Invoke-WebRequest|Invoke-RestMethod|iwr|irm)\b', re.I)),
]

_READ_ONLY_HEADS = frozenset({
    'ls', 'dir', 'cat', 'head', 'tail', 'less', 'more', 'pwd', 'echo', 'printf',
    'grep', 'egrep', 'fgrep', 'rg', 'ag', 'find', 'fd', 'which', 'where', 'type',
    'stat', 'wc', 'sort', 'uniq', 'cut', 'diff', 'env', 'printenv', 'whoami',
    'id', 'uname', 'date', 'true', 'false', 'test', 'get-childitem', 'get-content',
    'get-location', 'select-string',
})

_READ_ONLY_GIT_SUBS = frozenset({
    'status', 'diff', 'log', 'show', 'rev-parse', 'describe', 'ls-files', 'blame', 'grep', 'reflog',
})

_ENV_PREFIX_RE = re.compile(r'^(?:[A-Za-z_][A-Za-z0-9_]*=(?:"[^"]*"|\'[^\']*\'|[^\s]*)\s+)+')
_REDIRECTION_RE = re.compile(r'(?:^|[^>])>{1,2}\s*[^\s&]')
_SUBSHELL_RE = re.compile(r'\$\(([^()]+)\)|`([^`]+)`')


def split_shell_segments(command: str) -> list[str]:
    """在尊重引号与转义的前提下拆解组合命令，并抽取 $() / 反引号子命令。"""
    segments: list[str] = []
    buf: list[str] = []
    quote: str | None = None
    escaped = False
    n = len(command)
    i = 0

    def flush() -> None:
        s = ''.join(buf).strip()
        if s:
            segments.append(s)
        buf.clear()

    while i < n:
        ch = command[i]
        nxt = command[i + 1] if i + 1 < n else ''
        if escaped:
            buf.append(ch)
            escaped = False
            i += 1
            continue
        if ch == '\\' and quote != "'":
            buf.append(ch)
            escaped = True
            i += 1
            continue
        if quote is not None:
            if ch == quote:
                quote = None
            buf.append(ch)
            i += 1
            continue
        if ch in ('"', "'"):
            quote = ch
            buf.append(ch)
            i += 1
            continue
        if (ch == '&' and nxt == '&') or (ch == '|' and nxt == '|'):
            flush()
            i += 2
            continue
        if ch in (';', '|', '\n', '\r'):
            flush()
            i += 1
            continue
        buf.append(ch)
        i += 1
    flush()

    nested: list[str] = []
    for seg in segments:
        for m in _SUBSHELL_RE.finditer(seg):
            inner = (m.group(1) or m.group(2) or '').strip()
            if inner and inner != seg:
                nested.append(inner)
    return segments + nested


def _classify_single_segment(segment: str) -> tuple[str, str]:
    for rule, pat in _PRIVILEGE_ESCALATION_PATTERNS:
        if pat.search(segment):
            return 'privilege_escalation', rule
    for rule, pat in _BLOCKED_DESTRUCTIVE_PATTERNS:
        if pat.search(segment):
            return 'destructive', rule
    for rule, pat in _PROMPT_DESTRUCTIVE_PATTERNS:
        if pat.search(segment):
            return 'destructive', rule
    for rule, pat in _NETWORK_EXTERNAL_PATTERNS:
        if pat.search(segment):
            return 'network_external', rule
    if _REDIRECTION_RE.search(segment):
        return 'workspace_write', 'shell_redirection'

    stripped = _ENV_PREFIX_RE.sub('', segment.strip()).strip()
    tokens = [t for t in stripped.split() if t]
    head = tokens[0].lower() if tokens else ''

    if head == 'git':
        sub = tokens[1].lower() if len(tokens) > 1 else ''
        if sub in _READ_ONLY_GIT_SUBS:
            return 'read_only', ''
        if sub == 'branch' and not any(re.match(r'^-(?:d|D|-delete|-move|-m|-M)', t) for t in tokens[2:]):
            return 'read_only', ''
        return 'workspace_write', f'git_{sub or "mutating"}'

    if head in ('node', 'python', 'python3') and len(tokens) == 2 and tokens[1] in ('--version', '-v', '-V'):
        return 'read_only', ''

    if head in _READ_ONLY_HEADS:
        return 'read_only', ''

    return 'workspace_write', ''


def classify_shell_command(command: str) -> tuple[str, str, list[str]]:
    segments = split_shell_segments(command)
    worst_intent = 'read_only'
    worst_rule = ''

    for rule, pat in _BLOCKED_DESTRUCTIVE_PATTERNS:
        if rule in ('pipe_to_shell', 'fork_bomb') and pat.search(command):
            worst_intent = 'destructive'
            worst_rule = rule
            break

    for seg in segments:
        intent, rule = _classify_single_segment(seg)
        if _INTENT_SEVERITY[intent] > _INTENT_SEVERITY[worst_intent]:
            worst_intent = intent
            worst_rule = rule
        elif not worst_rule and rule:
            worst_rule = rule
    return worst_intent, worst_rule, segments


def validate_shell_command(command: str, permission_mode: str = 'workspace-write') -> CommandValidation:
    cmd = (command or '').strip()
    if not cmd:
        return CommandValidation(False, 'block', 'destructive', '命令不能为空', 'empty_command', [])
    if len(cmd) > 1000:
        return CommandValidation(False, 'block', 'destructive', '单条命令过长', 'command_too_long', [])

    intent, rule, segments = classify_shell_command(cmd)
    if intent == 'privilege_escalation':
        return CommandValidation(
            False,
            'block',
            intent,
            f'安全策略已拦截提权命令 ({rule or "privilege_escalation"})',
            rule,
            segments,
        )

    if intent == 'destructive':
        hard_blocked = any(r == rule for r, _ in _BLOCKED_DESTRUCTIVE_PATTERNS)
        if hard_blocked:
            return CommandValidation(
                False,
                'block',
                intent,
                f'安全策略已拦截高风险命令: {cmd[:120]}',
                rule,
                segments,
            )
        if permission_mode in ('allow', 'danger-full-access'):
            return CommandValidation(True, 'allow', intent, '', rule, segments)
        return CommandValidation(
            False,
            'prompt',
            intent,
            f'高风险变更命令需要确认 ({rule}): {cmd[:120]}',
            rule,
            segments,
        )

    if intent == 'network_external':
        if permission_mode in ('allow', 'danger-full-access'):
            return CommandValidation(True, 'allow', intent, '', rule, segments)
        action = 'block' if permission_mode == 'read-only' else 'prompt'
        return CommandValidation(
            False,
            action,
            intent,
            f'外部网络访问命令未放行 ({rule})',
            rule,
            segments,
        )

    if intent == 'workspace_write':
        if permission_mode == 'read-only':
            return CommandValidation(
                False,
                'block',
                intent,
                '只读角色/模式下禁止执行写入或修改类命令',
                rule,
                segments,
            )
        if permission_mode == 'prompt':
            return CommandValidation(
                False,
                'prompt',
                intent,
                '当前处于确认模式，写入命令需要审批',
                rule,
                segments,
            )
        return CommandValidation(True, 'allow', intent, '', rule, segments)

    return CommandValidation(True, 'allow', intent, '', rule, segments)


def is_within_workspace_lexical(candidate_path: str, workspace_root: Path) -> bool:
    if not candidate_path or '\x00' in candidate_path:
        return False
    norm_text = candidate_path.strip().replace('\\', '/')
    if re.match(r'^[a-zA-Z]:', norm_text) or norm_text.startswith('/'):
        return False
    root = workspace_root.resolve()
    target = (root / norm_text).resolve()
    return target == root or root in target.parents


@dataclass
class TaskPacket:
    task_id: str
    role: str = 'implement'
    goal: str = ''
    scope_paths: list[str] = field(default_factory=list)
    forbidden_actions: list[str] = field(default_factory=list)
    verification_commands: list[str] = field(default_factory=list)
    max_steps: int = 12
    context: str = ''


def normalize_scope_path(raw: str) -> str:
    cleaned = raw.strip().replace('\\', '/').strip('/')
    if not cleaned or cleaned == '.':
        return ''
    if '\x00' in cleaned or '..' in cleaned.split('/'):
        raise ValueError(f'非法作用域路径: {raw}')
    if re.match(r'^[a-zA-Z]:', cleaned) or raw.strip().startswith('/'):
        raise ValueError(f'作用域路径必须为相对路径: {raw}')
    return cleaned


def validate_task_packet(packet: TaskPacket) -> None:
    if packet.role not in VALID_ROLES:
        raise ValueError(f'不支持的任务角色: {packet.role}')
    if not packet.goal.strip():
        raise ValueError('TaskPacket.goal 不能为空')
    if not (1 <= packet.max_steps <= 50):
        raise ValueError(f'TaskPacket.max_steps 超出允许范围 [1, 50]: {packet.max_steps}')
    packet.scope_paths = [normalize_scope_path(p) for p in packet.scope_paths if p.strip()]


def path_in_scope(rel_path: str, scope_paths: list[str]) -> bool:
    if not scope_paths:
        return True
    cleaned = rel_path.strip().replace('\\', '/').lstrip('./').rstrip('/')
    if not cleaned or '..' in cleaned.split('/'):
        return False
    for scope in scope_paths:
        if not scope:
            return True
        if cleaned == scope or cleaned.startswith(scope + '/'):
            return True
    return False


class BranchLockCollision(RuntimeError):
    """并行执行任务在同一工作区/作用域上存在写冲突。"""


class BranchLockManager:
    """工作区 / 作用域细粒度并行互斥锁，避免多任务并发写同一代码分支相互踩踏。"""

    def __init__(self) -> None:
        self._lock = threading.RLock()
        self._locks: dict[str, dict[str, dict[str, Any]]] = {}

    @staticmethod
    def _scopes_overlap(a: list[str], b: list[str]) -> bool:
        sa = a or ['*']
        sb = b or ['*']
        if '*' in sa or '*' in sb:
            return True
        for x in sa:
            for y in sb:
                if x == y or x.startswith(y + '/') or y.startswith(x + '/'):
                    return True
        return False

    def acquire(
        self,
        task_id: str,
        workspace_key: str,
        role: str = 'implement',
        scope_paths: list[str] | None = None,
    ) -> None:
        norm_scopes = sorted({normalize_scope_path(p) for p in (scope_paths or []) if normalize_scope_path(p)})
        is_writer = role not in READ_ONLY_ROLES
        with self._lock:
            ws_locks = self._locks.setdefault(workspace_key, {})
            for holder_id, meta in ws_locks.items():
                if holder_id == task_id:
                    continue
                holder_writer = bool(meta['is_writer'])
                if (is_writer or holder_writer) and self._scopes_overlap(norm_scopes, meta['scopes']):
                    raise BranchLockCollision(
                        f'工作区 {workspace_key} 作用域存在并行写冲突（已被任务 {holder_id} 占用）'
                    )
            ws_locks[task_id] = {
                'task_id': task_id,
                'role': role,
                'is_writer': is_writer,
                'scopes': norm_scopes,
                'acquired_at': time.time(),
            }

    def release(self, task_id: str) -> None:
        with self._lock:
            empty_keys: list[str] = []
            for key, holders in self._locks.items():
                holders.pop(task_id, None)
                if not holders:
                    empty_keys.append(key)
            for key in empty_keys:
                self._locks.pop(key, None)

    def active_locks(self) -> dict[str, list[dict[str, Any]]]:
        with self._lock:
            return {k: list(v.values()) for k, v in self._locks.items()}


def _canonical_args_hash(capability: str, args: dict[str, Any] | None) -> str:
    payload = f'{capability}:{json.dumps(args or {}, ensure_ascii=False, sort_keys=True, separators=(",", ":"))}'
    return hashlib.sha256(payload.encode('utf-8')).hexdigest()


class ApprovalTokenRegistry:
    """作用域绑定的一次性审批令牌注册表，防重放与参数篡改。"""

    def __init__(self, clock: Any = None, default_ttl_seconds: float = 300.0) -> None:
        self._lock = threading.RLock()
        self._clock = clock or time.time
        self._default_ttl = default_ttl_seconds
        self._seq = 0
        self._records: dict[str, dict[str, Any]] = {}

    def issue(self, capability: str, args: dict[str, Any] | None = None, ttl_seconds: float | None = None) -> dict[str, Any]:
        with self._lock:
            self._seq += 1
            now = float(self._clock())
            token_id = f'apr_{int(now * 1000)}_{self._seq}'
            rec = {
                'token_id': token_id,
                'capability': capability,
                'args_hash': _canonical_args_hash(capability, args),
                'status': 'pending',
                'created_at': now,
                'expires_at': now + (ttl_seconds if ttl_seconds is not None else self._default_ttl),
            }
            self._records[token_id] = rec
            return dict(rec)

    def grant(self, token_id: str) -> dict[str, Any] | None:
        with self._lock:
            rec = self._records.get(token_id)
            if not rec or rec['status'] != 'pending':
                return None
            if float(self._clock()) > rec['expires_at']:
                return None
            rec['status'] = 'granted'
            rec['granted_at'] = float(self._clock())
            return dict(rec)

    def revoke(self, token_id: str) -> dict[str, Any] | None:
        with self._lock:
            rec = self._records.get(token_id)
            if not rec or rec['status'] == 'consumed':
                return None
            rec['status'] = 'revoked'
            return dict(rec)

    def consume(self, token_id: str, capability: str, args: dict[str, Any] | None = None) -> tuple[bool, str]:
        with self._lock:
            rec = self._records.get(token_id)
            if not rec:
                return False, '审批令牌不存在'
            if rec['status'] == 'consumed':
                return False, '审批令牌已被消费，禁止重放'
            if rec['status'] == 'revoked':
                return False, '审批令牌已被撤销'
            if rec['status'] != 'granted':
                return False, '审批令牌尚未批准'
            now = float(self._clock())
            if now > rec['expires_at']:
                return False, '审批令牌已过期'
            if rec['capability'] != capability:
                return False, '审批令牌与能力不匹配'
            if rec['args_hash'] != _canonical_args_hash(capability, args):
                return False, '审批令牌与参数不匹配'
            rec['status'] = 'consumed'
            rec['consumed_at'] = now
            return True, ''


def classify_worker_failure(exit_code: int | None, error_text: str) -> tuple[str, bool, str]:
    """将执行器失败分为结构化故障类别，并判定是否值得自动重试 1 次。"""
    text = (error_text or '').lower()
    if any(k in text for k in ('已停止', 'cancelled', 'aborted', 'sigint', 'sigterm')):
        return 'cancelled', False, '任务由用户取消'
    if any(k in text for k in ('安全策略', 'permission denied', 'unauthorized', 'forbidden')):
        return 'security_blocked', False, '安全或权限策略拦截，需调整权限后人工重试'
    if any(k in text for k in ('timeout', 'timed out', '超时')):
        return 'timeout', False, '执行超时，请缩小任务范围或调大超时上限'
    if any(k in text for k in (
        'connection reset', 'connection aborted', 'econnreset', 'ehostunreach',
        'rate limit', '429', '502', '503', '504', 'temporarily unavailable', 'network',
    )):
        return 'transient_network', True, '上游出现瞬时网络或限流波动，可重试一次'
    if exit_code is not None and exit_code != 0:
        return 'runtime_error', False, f'进程返回非零退出码 ({exit_code})'
    return 'unknown_error', False, '未知执行异常'


class RecoveryLedger:
    """任务级故障恢复账本：记录重试历史并严格限制最大重试次数，防止雪崩。"""

    def __init__(self, max_retries: int = 1) -> None:
        self._max_retries = max(0, max_retries)
        self._lock = threading.RLock()
        self._entries: dict[str, list[dict[str, Any]]] = {}

    def record_failure(self, task_id: str, exit_code: int | None, error_text: str) -> dict[str, Any]:
        category, retryable, hint = classify_worker_failure(exit_code, error_text)
        with self._lock:
            history = self._entries.setdefault(task_id, [])
            attempt = len(history) + 1
            allow_retry = retryable and attempt <= self._max_retries
            entry = {
                'attempt': attempt,
                'category': category,
                'retryable': allow_retry,
                'hint': hint,
                'error': (error_text or '')[:300],
                'at': time.time(),
            }
            history.append(entry)
            return entry

    def history(self, task_id: str) -> list[dict[str, Any]]:
        with self._lock:
            return list(self._entries.get(task_id, []))


def _estimate_openai_msg_tokens(msg: dict[str, Any]) -> int:
    chars = 16 + len(str(msg.get('content') or ''))
    if msg.get('tool_calls'):
        chars += len(json.dumps(msg['tool_calls'], ensure_ascii=False))
    return max(1, (chars + 3) // 4)


def trident_compact_messages(
    messages: list[dict[str, Any]],
    *,
    token_budget: int = 24000,
    keep_recent: int = 6,
    max_tool_chars: int = 1200,
) -> tuple[list[dict[str, Any]], dict[str, int]]:
    """
    Trident 三级确定性压缩 OpenAI 风格消息序列：
    - 保留所有 system 消息；
    - Stage 1 (Supersede): 同名同参旧 tool 结果折叠；
    - Stage 2 (Collapse): 超长历史 tool 输出保留首尾摘要；
    - Stage 3 (Budget + Pair Safe Boundary): 不破坏 assistant(tool_calls) <-> tool 配对。
    """
    if not messages:
        return [], {'original_count': 0, 'compacted_count': 0, 'tokens_before': 0, 'tokens_after': 0}

    tokens_before = sum(_estimate_openai_msg_tokens(m) for m in messages)
    system_msgs = [dict(m) for m in messages if m.get('role') == 'system']
    body = [dict(m) for m in messages if m.get('role') != 'system']

    if not body:
        return list(messages), {
            'original_count': len(messages),
            'compacted_count': len(messages),
            'tokens_before': tokens_before,
            'tokens_after': tokens_before,
        }

    tail_start = max(0, len(body) - max(1, keep_recent))
    while 0 < tail_start < len(body) and body[tail_start].get('role') == 'tool':
        tail_start -= 1

    # 建立 tool_call_id -> (sig, tool_name) 与最新 call_id 索引
    sig_by_call_id: dict[str, tuple[str, str]] = {}
    latest_by_sig: dict[str, str] = {}
    for msg in body:
        if msg.get('role') == 'assistant' and msg.get('tool_calls'):
            for tc in msg['tool_calls']:
                cid = str(tc.get('id') or '')
                fn = tc.get('function') or {}
                name = str(fn.get('name') or '')
                args_str = str(fn.get('arguments') or '')
                sig = f'{name}:{args_str}'
                if cid:
                    sig_by_call_id[cid] = (sig, name)
                    latest_by_sig[sig] = cid

    superseded = 0
    collapsed = 0
    for idx in range(tail_start):
        msg = body[idx]
        if msg.get('role') != 'tool':
            continue
        content = str(msg.get('content') or '')
        cid = str(msg.get('tool_call_id') or '')
        meta = sig_by_call_id.get(cid)
        if meta and latest_by_sig.get(meta[0]) != cid and len(content) > 80:
            msg['content'] = f'[已由后续相同调用 ({meta[1]}) 覆盖]'
            superseded += 1
            continue
        if len(content) > max_tool_chars:
            head = max(80, int(max_tool_chars * 0.6))
            tail = max(40, int(max_tool_chars * 0.25))
            omitted = len(content) - head - tail
            if omitted > 0:
                msg['content'] = f'{content[:head]}\n... [已折叠 {omitted} 字符] ...\n{content[-tail:]}'
                collapsed += 1

    def total_tokens(seq: list[dict[str, Any]]) -> int:
        return sum(_estimate_openai_msg_tokens(m) for m in system_msgs) + sum(_estimate_openai_msg_tokens(m) for m in seq)

    dropped = 0
    if total_tokens(body) > token_budget and len(body) > 1:
        cut = max(0, len(body) - max(1, keep_recent))
        while 0 < cut < len(body) and body[cut].get('role') == 'tool':
            cut -= 1
        while cut < len(body) - 1 and total_tokens(body[cut:]) > token_budget:
            nxt = cut + 1
            while nxt < len(body) and body[nxt].get('role') == 'tool':
                nxt += 1
            if nxt >= len(body):
                break
            cut = nxt
        if cut > 0:
            dropped = cut
            summary_msg = {
                'role': 'user',
                'content': f'[历史上下文压缩摘要] 已归档更早的 {dropped} 条对话/工具记录，仅保留最近关键回合。',
            }
            body = [summary_msg] + body[cut:]

    # 确保不存在失去前置 assistant(tool_calls) 的孤立 tool 消息
    valid_call_ids: set[str] = set()
    cleaned_body: list[dict[str, Any]] = []
    for msg in body:
        if msg.get('role') == 'assistant' and msg.get('tool_calls'):
            for tc in msg['tool_calls']:
                if tc.get('id'):
                    valid_call_ids.add(str(tc['id']))
            cleaned_body.append(msg)
        elif msg.get('role') == 'tool':
            cid = str(msg.get('tool_call_id') or '')
            if cid and cid in valid_call_ids:
                cleaned_body.append(msg)
        else:
            cleaned_body.append(msg)

    final_msgs = system_msgs + cleaned_body
    tokens_after = sum(_estimate_openai_msg_tokens(m) for m in final_msgs)
    return final_msgs, {
        'original_count': len(messages),
        'compacted_count': len(final_msgs),
        'dropped_count': dropped,
        'superseded_count': superseded,
        'collapsed_count': collapsed,
        'tokens_before': tokens_before,
        'tokens_after': tokens_after,
    }
