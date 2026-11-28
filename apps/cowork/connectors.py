"""Controlled desktop personal connectors with explicit folder whitelists,
hard sensitive-file blocking, single-use approvals, and audit logging.
"""
from __future__ import annotations

import base64
import ctypes
import ctypes.wintypes as wt
import io
import json
import mimetypes
import os
import re
import shutil
import socket
import threading
import time
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable

DEFAULT_CONNECTOR_POLICIES: dict[str, str] = {
    'files': 'allow',
    'clipboard_read': 'approve',
    'clipboard_write': 'allow',
    'screen': 'approve',
    'system': 'allow',
}

VALID_CONNECTOR_MODES = frozenset({'off', 'approve', 'allow'})

ACTION_TO_GROUP: dict[str, str] = {
    'files.roots': 'files',
    'files.list': 'files',
    'files.find': 'files',
    'files.grep': 'files',
    'files.read': 'files',
    'files.send_to_phone': 'files',
    'clipboard.read': 'clipboard_read',
    'clipboard.write': 'clipboard_write',
    'screen.active_window': 'screen',
    'screen.apps': 'screen',
    'screen.capture': 'screen',
    'system.info': 'system',
    'rag.search': 'files',
    'rag.status': 'system',
    'cards.list': 'system',
    'cards.push': 'files',
}

ACTION_LABELS: dict[str, str] = {
    'files.roots': '读取已授权目录列表',
    'files.list': '浏览授权目录文件',
    'files.find': '按文件名检索电脑文件',
    'files.grep': '搜索电脑文件内容关键词',
    'files.read': '读取电脑文件内容',
    'files.send_to_phone': '将电脑文件发送到手机',
    'clipboard.read': '读取电脑剪贴板内容',
    'clipboard.write': '写入电脑剪贴板',
    'screen.active_window': '读取当前活动窗口',
    'screen.apps': '读取当前可见应用列表',
    'screen.capture': '截取电脑当前屏幕',
    'system.info': '读取电脑电量、内存与磁盘状态',
    'rag.search': '语义检索电脑本地知识库',
    'rag.status': '查看电脑知识库索引状态',
    'cards.list': '查看桌面端动态交互卡片列表',
    'cards.push': '推送交互卡片到桌面端卡片库',
}

BLOCKED_SEGMENTS = frozenset({
    '.ssh',
    '.gnupg',
    '.aws',
    '.kube',
    '.azure',
    '.git',
    '.docker',
    'login data',
    'cookies',
    'web data',
    'local state',
})

BLOCKED_EXACT_NAMES = frozenset({
    '.env',
    'keystore.properties',
    'account-session.json',
    'mobile-token.txt',
    'id_rsa',
    'id_ed25519',
    'id_dsa',
    'id_ecdsa',
    'credentials.json',
})

BLOCKED_SUFFIXES = frozenset({'.jks', '.keystore', '.pem', '.key', '.p12', '.pfx', '.kdbx'})
SKIP_WALK_DIRS = frozenset({'node_modules', '.git', '__pycache__', '.venv', 'venv', 'target', '$recycle.bin', 'system volume information'})
TEXT_MAX_READ_BYTES = 2 * 1024 * 1024
PHONE_UPLOAD_MAX_BYTES = 15 * 1024 * 1024
MAX_AUDIT_RECORDS = 200
MAX_CAPTURES_KEEP = 30


def _utc_iso(offset_seconds: float = 0.0) -> str:
    dt = datetime.now(timezone.utc) + timedelta(seconds=offset_seconds)
    return dt.isoformat(timespec='seconds').replace('+00:00', 'Z')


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


def _is_link_or_junction(p: Path) -> bool:
    try:
        if p.is_symlink():
            return True
        if hasattr(p, 'is_junction') and p.is_junction():
            return True
    except OSError:
        return True
    return False


def is_sensitive_path(path: Path) -> bool:
    parts = [part.lower() for part in path.parts]
    for part in parts:
        if part in BLOCKED_SEGMENTS:
            return True
    name = path.name.lower()
    if name in BLOCKED_EXACT_NAMES:
        return True
    if name.startswith('.env.'):
        return True
    if any(name.startswith(pfx) for pfx in ('id_rsa', 'id_ed25519', 'id_dsa', 'id_ecdsa')):
        return True
    if path.suffix.lower() in BLOCKED_SUFFIXES:
        return True
    return False


def _win32_read_clipboard() -> str:
    if os.name != 'nt':
        return ''
    user32 = ctypes.WinDLL('user32', use_last_error=True)
    kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)

    user32.OpenClipboard.argtypes = [wt.HWND]
    user32.OpenClipboard.restype = wt.BOOL
    user32.CloseClipboard.argtypes = []
    user32.CloseClipboard.restype = wt.BOOL
    user32.IsClipboardFormatAvailable.argtypes = [wt.UINT]
    user32.IsClipboardFormatAvailable.restype = wt.BOOL
    user32.GetClipboardData.argtypes = [wt.UINT]
    user32.GetClipboardData.restype = ctypes.c_void_p
    kernel32.GlobalLock.argtypes = [ctypes.c_void_p]
    kernel32.GlobalLock.restype = ctypes.c_void_p
    kernel32.GlobalUnlock.argtypes = [ctypes.c_void_p]
    kernel32.GlobalUnlock.restype = wt.BOOL

    cf_unicodetext = 13
    opened = False
    for _ in range(4):
        if user32.OpenClipboard(None):
            opened = True
            break
        time.sleep(0.05)
    if not opened:
        raise RuntimeError('系统剪贴板正被其他程序占用，请稍后重试')
    try:
        if not user32.IsClipboardFormatAvailable(cf_unicodetext):
            return ''
        handle = user32.GetClipboardData(cf_unicodetext)
        if not handle:
            return ''
        ptr = kernel32.GlobalLock(handle)
        if not ptr:
            return ''
        try:
            return ctypes.wstring_at(ptr) or ''
        finally:
            kernel32.GlobalUnlock(handle)
    finally:
        user32.CloseClipboard()


def _win32_write_clipboard(text: str) -> None:
    if os.name != 'nt':
        raise RuntimeError('当前系统不支持 Win32 剪贴板写入')
    user32 = ctypes.WinDLL('user32', use_last_error=True)
    kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)

    user32.OpenClipboard.argtypes = [wt.HWND]
    user32.OpenClipboard.restype = wt.BOOL
    user32.EmptyClipboard.argtypes = []
    user32.EmptyClipboard.restype = wt.BOOL
    user32.SetClipboardData.argtypes = [wt.UINT, ctypes.c_void_p]
    user32.SetClipboardData.restype = ctypes.c_void_p
    user32.CloseClipboard.argtypes = []
    user32.CloseClipboard.restype = wt.BOOL
    kernel32.GlobalAlloc.argtypes = [wt.UINT, ctypes.c_size_t]
    kernel32.GlobalAlloc.restype = ctypes.c_void_p
    kernel32.GlobalLock.argtypes = [ctypes.c_void_p]
    kernel32.GlobalLock.restype = ctypes.c_void_p
    kernel32.GlobalUnlock.argtypes = [ctypes.c_void_p]
    kernel32.GlobalUnlock.restype = wt.BOOL
    kernel32.GlobalFree.argtypes = [ctypes.c_void_p]
    kernel32.GlobalFree.restype = ctypes.c_void_p

    raw = (text + '\x00').encode('utf-16-le')
    gmem_moveable = 0x0002
    cf_unicodetext = 13

    opened = False
    for _ in range(4):
        if user32.OpenClipboard(None):
            opened = True
            break
        time.sleep(0.05)
    if not opened:
        raise RuntimeError('系统剪贴板正被其他程序占用，请稍后重试')
    hmem = kernel32.GlobalAlloc(gmem_moveable, len(raw))
    if not hmem:
        user32.CloseClipboard()
        raise RuntimeError('分配剪贴板内存失败')
    transferred = False
    try:
        ptr = kernel32.GlobalLock(hmem)
        if not ptr:
            raise RuntimeError('锁定剪贴板内存失败')
        try:
            ctypes.memmove(ptr, raw, len(raw))
        finally:
            kernel32.GlobalUnlock(hmem)
        user32.EmptyClipboard()
        if not user32.SetClipboardData(cf_unicodetext, hmem):
            raise RuntimeError('写入系统剪贴板失败')
        transferred = True
    finally:
        if not transferred:
            kernel32.GlobalFree(hmem)
        user32.CloseClipboard()


def _win32_process_name(pid: int) -> str:
    if os.name != 'nt' or pid <= 0:
        return ''
    kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel32.OpenProcess.argtypes = [wt.DWORD, wt.BOOL, wt.DWORD]
    kernel32.OpenProcess.restype = wt.HANDLE
    kernel32.CloseHandle.argtypes = [wt.HANDLE]
    kernel32.CloseHandle.restype = wt.BOOL
    kernel32.QueryFullProcessImageNameW.argtypes = [wt.HANDLE, wt.DWORD, wt.LPWSTR, ctypes.POINTER(wt.DWORD)]
    kernel32.QueryFullProcessImageNameW.restype = wt.BOOL

    process_query_limited = 0x1000
    hproc = kernel32.OpenProcess(process_query_limited, False, pid)
    if not hproc:
        return ''
    try:
        buf = ctypes.create_unicode_buffer(512)
        size = wt.DWORD(512)
        if kernel32.QueryFullProcessImageNameW(hproc, 0, buf, ctypes.byref(size)):
            return os.path.basename(buf.value)
        return ''
    finally:
        kernel32.CloseHandle(hproc)


def _win32_active_window() -> dict[str, Any]:
    if os.name != 'nt':
        return {'title': '', 'process': '', 'pid': 0}
    user32 = ctypes.WinDLL('user32', use_last_error=True)
    user32.GetForegroundWindow.argtypes = []
    user32.GetForegroundWindow.restype = wt.HWND
    user32.GetWindowTextW.argtypes = [wt.HWND, wt.LPWSTR, ctypes.c_int]
    user32.GetWindowTextW.restype = ctypes.c_int
    user32.GetWindowThreadProcessId.argtypes = [wt.HWND, ctypes.POINTER(wt.DWORD)]
    user32.GetWindowThreadProcessId.restype = wt.DWORD

    hwnd = user32.GetForegroundWindow()
    if not hwnd:
        return {'title': '', 'process': '', 'pid': 0}
    buf = ctypes.create_unicode_buffer(256)
    user32.GetWindowTextW(hwnd, buf, 256)
    pid = wt.DWORD(0)
    user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
    return {
        'title': buf.value.strip(),
        'process': _win32_process_name(int(pid.value)),
        'pid': int(pid.value),
    }


def _win32_visible_windows(limit: int = 25) -> list[dict[str, Any]]:
    if os.name != 'nt':
        return []
    user32 = ctypes.WinDLL('user32', use_last_error=True)
    user32.IsWindowVisible.argtypes = [wt.HWND]
    user32.IsWindowVisible.restype = wt.BOOL
    user32.GetWindowTextW.argtypes = [wt.HWND, wt.LPWSTR, ctypes.c_int]
    user32.GetWindowTextW.restype = ctypes.c_int
    user32.GetWindowThreadProcessId.argtypes = [wt.HWND, ctypes.POINTER(wt.DWORD)]
    user32.GetWindowThreadProcessId.restype = wt.DWORD

    items: list[dict[str, Any]] = []
    seen: set[tuple[str, str]] = set()
    wnd_enum_proc = ctypes.WINFUNCTYPE(wt.BOOL, wt.HWND, wt.LPARAM)

    def _cb(hwnd: int, _lp: int) -> bool:
        if not user32.IsWindowVisible(hwnd):
            return True
        buf = ctypes.create_unicode_buffer(256)
        length = user32.GetWindowTextW(hwnd, buf, 256)
        title = buf.value.strip() if length > 0 else ''
        if not title:
            return True
        pid = wt.DWORD(0)
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        proc = _win32_process_name(int(pid.value))
        key = (proc.lower(), title)
        if key in seen:
            return True
        seen.add(key)
        items.append({'title': title[:160], 'process': proc, 'pid': int(pid.value)})
        return len(items) < limit

    user32.EnumWindows(wnd_enum_proc(_cb), 0)
    return items


class _MEMORYSTATUSEX(ctypes.Structure):
    _fields_ = [
        ('dwLength', wt.DWORD),
        ('dwMemoryLoad', wt.DWORD),
        ('ullTotalPhys', ctypes.c_uint64),
        ('ullAvailPhys', ctypes.c_uint64),
        ('ullTotalPageFile', ctypes.c_uint64),
        ('ullAvailPageFile', ctypes.c_uint64),
        ('ullTotalVirtual', ctypes.c_uint64),
        ('ullAvailVirtual', ctypes.c_uint64),
        ('ullAvailExtendedVirtual', ctypes.c_uint64),
    ]


class _SYSTEM_POWER_STATUS(ctypes.Structure):
    _fields_ = [
        ('ACLineStatus', ctypes.c_byte),
        ('BatteryFlag', ctypes.c_byte),
        ('BatteryLifePercent', ctypes.c_byte),
        ('SystemStatusFlag', ctypes.c_byte),
        ('BatteryLifeTime', wt.DWORD),
        ('BatteryFullLifeTime', wt.DWORD),
    ]


def _read_system_info() -> dict[str, Any]:
    info: dict[str, Any] = {
        'host': socket.gethostname(),
        'platform': f'{os.name} ({sys_platform_label()})',
    }
    if os.name == 'nt':
        kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
        mem = _MEMORYSTATUSEX()
        mem.dwLength = ctypes.sizeof(_MEMORYSTATUSEX)
        if kernel32.GlobalMemoryStatusEx(ctypes.byref(mem)):
            total_gb = round(mem.ullTotalPhys / (1024 ** 3), 2)
            avail_gb = round(mem.ullAvailPhys / (1024 ** 3), 2)
            info['memory'] = {
                'used_percent': int(mem.dwMemoryLoad),
                'total_gb': total_gb,
                'avail_gb': avail_gb,
                'used_gb': round(max(0.0, total_gb - avail_gb), 2),
            }
        pwr = _SYSTEM_POWER_STATUS()
        if kernel32.GetSystemPowerStatus(ctypes.byref(pwr)):
            pct = int(pwr.BatteryLifePercent & 0xFF)
            ac = int(pwr.ACLineStatus & 0xFF)
            info['battery'] = {
                'percent': None if pct == 255 else min(100, max(0, pct)),
                'charging': ac == 1,
                'has_battery': (pwr.BatteryFlag & 128) == 0,
            }
        kernel32.GetTickCount64.restype = ctypes.c_uint64
        info['uptime_minutes'] = int(kernel32.GetTickCount64() // 60_000)

    disks = []
    if os.name == 'nt':
        for letter in ('C:', 'D:', 'E:', 'F:'):
            drive = f'{letter}\\'
            if os.path.exists(drive):
                try:
                    du = shutil.disk_usage(drive)
                    disks.append({
                        'mount': letter,
                        'total_gb': round(du.total / (1024 ** 3), 1),
                        'free_gb': round(du.free / (1024 ** 3), 1),
                    })
                except OSError:
                    pass
    else:
        try:
            du = shutil.disk_usage('/')
            disks.append({'mount': '/', 'total_gb': round(du.total / (1024 ** 3), 1), 'free_gb': round(du.free / (1024 ** 3), 1)})
        except OSError:
            pass
    info['disks'] = disks
    return info


def sys_platform_label() -> str:
    import platform
    return f'{platform.system()} {platform.release()}'.strip()


def _read_text_best_effort(target: Path, max_chars: int) -> tuple[str, bool]:
    ext = target.suffix.lower()
    if ext == '.docx':
        try:
            import docx  # type: ignore
        except ImportError as exc:
            raise RuntimeError('本机未安装 python-docx，无法解析 Word 文档') from exc
        doc = docx.Document(str(target))
        lines = [p.text for p in doc.paragraphs if p.text.strip()]
        for tbl in doc.tables:
            for row in tbl.rows:
                cells = [c.text.strip() for c in row.cells if c.text.strip()]
                if cells:
                    lines.append(' | '.join(cells))
        joined = '\n'.join(lines)
        return joined[:max_chars], len(joined) > max_chars

    if ext in ('.xlsx', '.xlsm'):
        try:
            import openpyxl  # type: ignore
        except ImportError as exc:
            raise RuntimeError('本机未安装 openpyxl，无法解析 Excel 表格') from exc
        wb = openpyxl.load_workbook(str(target), read_only=True, data_only=True)
        try:
            parts: list[str] = []
            for sheet_name in wb.sheetnames[:6]:
                ws = wb[sheet_name]
                parts.append(f'## {sheet_name}')
                row_count = 0
                for row in ws.iter_rows(values_only=True):
                    vals = [str(v).strip() for v in row if v is not None and str(v).strip()]
                    if vals:
                        parts.append(' | '.join(vals[:20]))
                        row_count += 1
                    if row_count >= 120:
                        break
            joined = '\n'.join(parts)
            return joined[:max_chars], len(joined) > max_chars
        finally:
            wb.close()

    if ext == '.pdf':
        try:
            import fitz  # type: ignore
            doc = fitz.open(str(target))
            try:
                pages = []
                max_pages = min(40, int(doc.page_count))
                for idx in range(max_pages):
                    txt = (doc.load_page(idx).get_text('text') or '').strip()
                    if txt:
                        pages.append(f'--- Page {idx + 1} ---\n{txt}')
                joined = '\n\n'.join(pages)
                return joined[:max_chars], len(joined) > max_chars or int(doc.page_count) > 40
            finally:
                doc.close()
        except ImportError:
            pass
        for mod_name in ('pypdf', 'PyPDF2'):
            try:
                mod = __import__(mod_name)
                reader = mod.PdfReader(str(target))
                pages = []
                for idx, page in enumerate(reader.pages[:25]):
                    txt = (page.extract_text() or '').strip()
                    if txt:
                        pages.append(f'--- Page {idx + 1} ---\n{txt}')
                joined = '\n\n'.join(pages)
                return joined[:max_chars], len(joined) > max_chars
            except ImportError:
                continue
        raise RuntimeError('当前 Python 环境未安装 PyMuPDF/pypdf，可用 files.send_to_phone 发给手机端自动解析查看')

    size = target.stat().st_size
    if size > TEXT_MAX_READ_BYTES:
        raw = target.read_bytes()[:TEXT_MAX_READ_BYTES]
    else:
        raw = target.read_bytes()
    if b'\x00' in raw[:8192]:
        raise ValueError('该文件为二进制格式，暂不支持纯文本读取；可用 files.send_to_phone 发送到手机端查看')
    try:
        text = raw.decode('utf-8-sig')
    except UnicodeDecodeError:
        text = raw.decode('gbk', errors='replace')
    truncated = (size > TEXT_MAX_READ_BYTES) or (len(text) > max_chars)
    return text[:max_chars], truncated


class DesktopConnectorManager:
    """Manages opt-in PC personal connectors, whitelist roots, approvals & audit logs."""

    def __init__(
        self,
        data_dir: Path,
        workspace: Path | None = None,
        upload_callback: Callable[[str, bytes, str, str], dict] | None = None,
        rag_index: Any = None,
        card_store: Any = None,
    ) -> None:
        self.data_dir = Path(data_dir)
        self.workspace = Path(workspace).resolve() if workspace else self.data_dir.parent.resolve()
        self.config_path = self.data_dir / 'desktop-connectors.json'
        self.audit_path = self.data_dir / 'connector-audit.jsonl'
        self.captures_dir = self.data_dir / 'connector-captures'
        self.upload_callback = upload_callback
        self.rag_index = rag_index
        self.card_store = card_store

        self._lock = threading.Lock()
        self._stopping = threading.Event()
        self._pending_approvals: dict[str, dict[str, Any]] = {}
        self._ensure_loaded()

    def set_upload_callback(self, cb: Callable[[str, bytes, str, str], dict] | None) -> None:
        with self._lock:
            self.upload_callback = cb

    def set_rag_index(self, rag: Any) -> None:
        with self._lock:
            self.rag_index = rag

    def set_card_store(self, card_store: Any) -> None:
        with self._lock:
            self.card_store = card_store

    def stop(self) -> None:
        self._stopping.set()
        with self._lock:
            for item in self._pending_approvals.values():
                if item.get('status') == 'pending':
                    item['status'] = 'cancelled'
                ev = item.get('event')
                if isinstance(ev, threading.Event):
                    ev.set()

    def _preset_roots(self) -> list[dict[str, Any]]:
        home = Path.home()
        candidates = [
            ('desktop', '桌面', home / 'Desktop'),
            ('documents', '文档', home / 'Documents'),
            ('downloads', '下载', home / 'Downloads'),
            ('workspace', '当前工作区', self.workspace),
        ]
        out = []
        for pid, label, p in candidates:
            try:
                resolved = str(p.resolve())
            except OSError:
                resolved = str(p)
            out.append({
                'id': pid,
                'label': label,
                'path': resolved,
                'exists': p.is_dir(),
            })
        return out

    def _read_raw_config(self) -> dict[str, Any]:
        if not self.config_path.is_file():
            return {'policies': dict(DEFAULT_CONNECTOR_POLICIES), 'allowed_roots': []}
        try:
            data = json.loads(self.config_path.read_text(encoding='utf-8'))
            if not isinstance(data, dict):
                return {'policies': dict(DEFAULT_CONNECTOR_POLICIES), 'allowed_roots': []}
            raw_pol = data.get('policies') or {}
            policies = dict(DEFAULT_CONNECTOR_POLICIES)
            for k in DEFAULT_CONNECTOR_POLICIES:
                v = str(raw_pol.get(k) or policies[k]).strip().lower()
                if v in VALID_CONNECTOR_MODES:
                    policies[k] = v
            raw_roots = data.get('allowed_roots') or []
            roots: list[str] = []
            seen: set[str] = set()
            if isinstance(raw_roots, list):
                for r in raw_roots:
                    s = str(r or '').strip()
                    if not s:
                        continue
                    try:
                        rp = Path(s).resolve()
                    except OSError:
                        continue
                    if is_sensitive_path(rp):
                        continue
                    key = str(rp).lower()
                    if key not in seen:
                        seen.add(key)
                        roots.append(str(rp))
            return {'policies': policies, 'allowed_roots': roots}
        except Exception:
            return {'policies': dict(DEFAULT_CONNECTOR_POLICIES), 'allowed_roots': []}

    def _ensure_loaded(self) -> None:
        if not self.config_path.is_file():
            cfg = {'policies': dict(DEFAULT_CONNECTOR_POLICIES), 'allowed_roots': []}
            _atomic_write_text(self.config_path, json.dumps(cfg, ensure_ascii=False, indent=2))

    def get_config(self) -> dict[str, Any]:
        with self._lock:
            cfg = self._read_raw_config()
            presets = self._preset_roots()
            enabled_lower = {r.lower() for r in cfg['allowed_roots']}
            for p in presets:
                p['enabled'] = p['path'].lower() in enabled_lower
            return {
                'policies': cfg['policies'],
                'allowed_roots': cfg['allowed_roots'],
                'presets': presets,
                'pending_approvals': self._pending_list_locked(),
                'audit': self._read_audit_locked(limit=50),
            }

    def update_config(
        self,
        policies: dict[str, str] | None = None,
        allowed_roots: list[str] | None = None,
    ) -> dict[str, Any]:
        with self._lock:
            cfg = self._read_raw_config()
            if policies is not None:
                for k, v in policies.items():
                    if k not in DEFAULT_CONNECTOR_POLICIES:
                        raise ValueError(f'不支持的连接器开关：{k}')
                    mode = str(v or '').strip().lower()
                    if mode not in VALID_CONNECTOR_MODES:
                        raise ValueError(f'策略必须为 off / approve / allow：{v}')
                    cfg['policies'][k] = mode
            if allowed_roots is not None:
                cleaned: list[str] = []
                seen: set[str] = set()
                for item in allowed_roots:
                    raw = str(item or '').strip()
                    if not raw:
                        continue
                    p = Path(raw)
                    if not p.exists() or not p.is_dir():
                        raise ValueError(f'授权目录不存在或不是文件夹：{raw}')
                    if _is_link_or_junction(p):
                        raise ValueError(f'拒绝添加符号链接/联接目录：{raw}')
                    resolved = p.resolve()
                    if is_sensitive_path(resolved) or len(resolved.parts) <= 1:
                        raise ValueError(f'出于安全限制，禁止将系统根目录或敏感目录设为白名单：{raw}')
                    key = str(resolved).lower()
                    if key not in seen:
                        seen.add(key)
                        cleaned.append(str(resolved))
                cfg['allowed_roots'] = cleaned
            _atomic_write_text(self.config_path, json.dumps(cfg, ensure_ascii=False, indent=2))
        return self.get_config()

    def status_summary(self) -> dict[str, Any]:
        with self._lock:
            cfg = self._read_raw_config()
            pol = cfg['policies']
            enabled_count = sum(1 for v in pol.values() if v != 'off')
            summary: dict[str, Any] = {
                'policies': pol,
                'allowed_roots': cfg['allowed_roots'],
                'allowed_root_names': [Path(r).name or r for r in cfg['allowed_roots']],
                'enabled_count': enabled_count,
                'pending_count': sum(1 for v in self._pending_approvals.values() if v.get('status') == 'pending'),
            }
            rag = self.rag_index
        if rag is not None:
            try:
                st = rag.status()
                summary['rag'] = {
                    'doc_count': st.get('doc_count', 0),
                    'chunk_count': st.get('chunk_count', 0),
                    'indexing': bool(st.get('indexing', False)),
                    'embed_mode': st.get('embed_mode', 'local-hybrid'),
                    'last_indexed_at': st.get('last_indexed_at', ''),
                }
            except Exception:
                pass
        return summary

    def _pending_list_locked(self) -> list[dict[str, Any]]:
        now_t = time.monotonic()
        out = []
        for item in self._pending_approvals.values():
            if item.get('status') == 'pending' and item.get('deadline', 0) > now_t:
                out.append({
                    'task_id': '__connectors__',
                    'task_title': '桌面个人连接器',
                    'token_id': item['token_id'],
                    'tool': item['tool'],
                    'args_summary': item['args_summary'],
                    'reason': item['reason'],
                    'status': item['status'],
                    'expires_at': item['expires_at'],
                })
        return out

    def pending_approvals(self) -> list[dict[str, Any]]:
        with self._lock:
            return self._pending_list_locked()

    def resolve_approval(self, token_id: str, decision: str) -> dict[str, Any]:
        dec = (decision or '').strip().lower()
        if dec not in ('approve', 'deny'):
            raise ValueError('审批决策必须为 approve 或 deny')
        with self._lock:
            item = self._pending_approvals.get(token_id)
            if not item:
                raise KeyError('审批令牌不存在或已过期')
            if item.get('status') != 'pending':
                return {'ok': True, 'token_id': token_id, 'status': item.get('status')}
            if time.monotonic() > item.get('deadline', 0):
                item['status'] = 'timed_out'
                ev = item.get('event')
                if isinstance(ev, threading.Event):
                    ev.set()
                raise KeyError('审批令牌已过期')
            item['status'] = 'approved' if dec == 'approve' else 'denied'
            ev = item.get('event')
            if isinstance(ev, threading.Event):
                ev.set()
            return {'ok': True, 'token_id': token_id, 'status': item['status']}

    def _append_audit_locked(self, entry: dict[str, Any]) -> None:
        self.audit_path.parent.mkdir(parents=True, exist_ok=True)
        entries = self._read_audit_locked(limit=MAX_AUDIT_RECORDS - 1)
        entries.insert(0, entry)
        text = ''.join(json.dumps(e, ensure_ascii=False) + '\n' for e in entries)
        _atomic_write_text(self.audit_path, text)

    def _read_audit_locked(self, limit: int = 50) -> list[dict[str, Any]]:
        if not self.audit_path.is_file():
            return []
        out: list[dict[str, Any]] = []
        try:
            for line in self.audit_path.read_text(encoding='utf-8').splitlines():
                line = line.strip()
                if not line:
                    continue
                try:
                    obj = json.loads(line)
                    if isinstance(obj, dict):
                        out.append(obj)
                except Exception:
                    continue
                if len(out) >= limit:
                    break
        except Exception:
            return []
        return out

    def clear_audit(self) -> None:
        with self._lock:
            _atomic_write_text(self.audit_path, '')

    def _allowed_roots_resolved(self) -> list[Path]:
        cfg = self._read_raw_config()
        out: list[Path] = []
        for raw in cfg['allowed_roots']:
            p = Path(raw)
            if p.is_dir() and not _is_link_or_junction(p):
                rp = p.resolve()
                if not is_sensitive_path(rp):
                    out.append(rp)
        return out

    def _validate_whitelisted_path(self, raw_path: str, *, must_exist: bool = True) -> Path:
        raw = str(raw_path or '').strip()
        if not raw:
            raise ValueError('缺少文件路径')
        roots = self._allowed_roots_resolved()
        if not roots:
            raise PermissionError('尚未在桌面端「🔌 个人连接器」授权任何白名单目录')
        cand = Path(raw)
        if not cand.is_absolute():
            # Allow matching relative to first root containing it, or first root
            matched_rel = None
            for root in roots:
                probe = root / cand
                if probe.exists():
                    matched_rel = probe
                    break
            cand = matched_rel or (roots[0] / cand)
        # Check intermediate segments for symlink/junction before resolve()
        try:
            resolved = cand.resolve()
        except OSError as exc:
            raise ValueError(f'无法解析路径：{exc}') from exc
        if _is_link_or_junction(cand):
            raise PermissionError('拒绝访问符号链接或联接路径')
        matched_root = next((r for r in roots if resolved == r or resolved.is_relative_to(r)), None)
        if matched_root is None:
            raise PermissionError(f'路径不在桌面端已授权目录内：{raw}')
        cur = cand
        while cur != matched_root and cur != cur.parent:
            if _is_link_or_junction(cur):
                raise PermissionError('拒绝通过符号链接访问目录')
            cur = cur.parent
        if is_sensitive_path(resolved):
            raise PermissionError('该文件命中系统敏感文件保护规则，已被硬拦截')
        if must_exist and not resolved.exists():
            raise FileNotFoundError(f'目标不存在：{resolved}')
        return resolved

    def _prevalidate_action(self, action: str, args: dict[str, Any]) -> None:
        if action in ('files.list', 'files.find', 'files.grep'):
            root_arg = str(args.get('root') or args.get('path') or '').strip()
            roots = self._allowed_roots_resolved()
            if not roots:
                raise PermissionError('尚未在桌面端「🔌 个人连接器」勾选或添加授权目录')
            if root_arg:
                self._validate_whitelisted_path(root_arg, must_exist=True)
            if action in ('files.find', 'files.grep') and not str(args.get('query') or '').strip():
                raise ValueError('请提供检索关键词 query')
        elif action in ('files.read', 'files.send_to_phone'):
            target = self._validate_whitelisted_path(str(args.get('path') or ''), must_exist=True)
            if not target.is_file():
                raise ValueError('目标路径不是普通文件')
        elif action == 'clipboard.write':
            if 'text' not in args:
                raise ValueError('缺少要写入剪贴板的 text 参数')
        elif action == 'rag.search':
            if not str(args.get('query') or '').strip():
                raise ValueError('请提供知识库检索问题或关键词 query')
        elif action == 'cards.push':
            if not str(args.get('title') or '').strip():
                raise ValueError('推送交互卡片缺少标题 title')

    def _execute_action(self, action: str, args: dict[str, Any]) -> tuple[str, dict[str, Any]]:
        if action == 'files.roots':
            roots = self._allowed_roots_resolved()
            presets = self._preset_roots()
            data = {
                'allowed_roots': [str(r) for r in roots],
                'presets': presets,
            }
            summary = f'已授权 {len(roots)} 个本地目录' if roots else '尚未授权任何本地目录'
            return summary, data

        if action == 'files.list':
            roots = self._allowed_roots_resolved()
            target_raw = str(args.get('path') or '').strip()
            target = self._validate_whitelisted_path(target_raw, must_exist=True) if target_raw else roots[0]
            if not target.is_dir():
                raise ValueError('目标不是文件夹')
            limit = max(1, min(100, int(args.get('limit') or 40)))
            entries = []
            for entry in sorted(target.iterdir(), key=lambda p: (not p.is_dir(), p.name.lower())):
                if _is_link_or_junction(entry) or is_sensitive_path(entry):
                    continue
                if entry.name.startswith('.') and entry.name in SKIP_WALK_DIRS:
                    continue
                try:
                    st = entry.stat()
                    entries.append({
                        'name': entry.name,
                        'path': str(entry.resolve()),
                        'is_dir': entry.is_dir(),
                        'size': 0 if entry.is_dir() else int(st.st_size),
                        'modified_at': datetime.fromtimestamp(st.st_mtime, timezone.utc).strftime('%Y-%m-%d %H:%M'),
                    })
                except OSError:
                    continue
                if len(entries) >= limit:
                    break
            return f'目录 {target.name} 共返回 {len(entries)} 项', {'directory': str(target), 'items': entries}

        if action == 'files.find':
            query = str(args.get('query') or '').strip().lower()
            root_arg = str(args.get('root') or '').strip()
            roots = [self._validate_whitelisted_path(root_arg, must_exist=True)] if root_arg else self._allowed_roots_resolved()
            limit = max(1, min(50, int(args.get('limit') or 25)))
            matches: list[dict[str, Any]] = []
            deadline = time.monotonic() + 5.0
            for root in roots:
                for base, dirs, files in os.walk(root, followlinks=False):
                    if time.monotonic() > deadline or len(matches) >= limit:
                        break
                    base_path = Path(base)
                    if is_sensitive_path(base_path):
                        dirs[:] = []
                        continue
                    rel_depth = len(base_path.relative_to(root).parts)
                    if rel_depth >= 6:
                        dirs[:] = []
                    else:
                        dirs[:] = [
                            d for d in dirs
                            if d.lower() not in SKIP_WALK_DIRS
                            and not d.startswith('.')
                            and not _is_link_or_junction(base_path / d)
                            and not is_sensitive_path(base_path / d)
                        ]
                    for fname in sorted(files):
                        if time.monotonic() > deadline or len(matches) >= limit:
                            break
                        fpath = base_path / fname
                        if _is_link_or_junction(fpath) or is_sensitive_path(fpath):
                            continue
                        if query in fname.lower():
                            try:
                                st = fpath.stat()
                                matches.append({
                                    'name': fname,
                                    'path': str(fpath.resolve()),
                                    'size': int(st.st_size),
                                    'modified_at': datetime.fromtimestamp(st.st_mtime, timezone.utc).strftime('%Y-%m-%d %H:%M'),
                                })
                            except OSError:
                                continue
                if len(matches) >= limit:
                    break
            return f'在授权目录找到 {len(matches)} 个匹配文件', {'query': query, 'items': matches}

        if action == 'files.grep':
            query = str(args.get('query') or '').strip()
            q_low = query.lower()
            root_arg = str(args.get('root') or '').strip()
            roots = [self._validate_whitelisted_path(root_arg, must_exist=True)] if root_arg else self._allowed_roots_resolved()
            limit = max(1, min(40, int(args.get('limit') or 20)))
            hits: list[dict[str, Any]] = []
            deadline = time.monotonic() + 6.0
            text_exts = {'.txt', '.md', '.py', '.ts', '.tsx', '.js', '.jsx', '.kt', '.java', '.rs', '.json', '.yaml', '.yml', '.toml', '.csv', '.log', '.html', '.css', '.sql', '.ini', '.conf'}
            for root in roots:
                for base, dirs, files in os.walk(root, followlinks=False):
                    if time.monotonic() > deadline or len(hits) >= limit:
                        break
                    base_path = Path(base)
                    rel_depth = len(base_path.relative_to(root).parts)
                    if rel_depth >= 5:
                        dirs[:] = []
                    else:
                        dirs[:] = [
                            d for d in dirs
                            if d.lower() not in SKIP_WALK_DIRS
                            and not d.startswith('.')
                            and not _is_link_or_junction(base_path / d)
                            and not is_sensitive_path(base_path / d)
                        ]
                    for fname in sorted(files):
                        if time.monotonic() > deadline or len(hits) >= limit:
                            break
                        fpath = base_path / fname
                        if fpath.suffix.lower() not in text_exts:
                            continue
                        if _is_link_or_junction(fpath) or is_sensitive_path(fpath):
                            continue
                        try:
                            if fpath.stat().st_size > 1024 * 1024:
                                continue
                            raw = fpath.read_bytes()
                            if b'\x00' in raw[:4096]:
                                continue
                            text = raw.decode('utf-8-sig', errors='replace')
                        except OSError:
                            continue
                        for line_no, line in enumerate(text.splitlines(), 1):
                            if q_low in line.lower():
                                hits.append({
                                    'path': str(fpath.resolve()),
                                    'name': fname,
                                    'line': line_no,
                                    'snippet': line.strip()[:180],
                                })
                                break
                        if len(hits) >= limit:
                            break
            return f'关键词「{query}」命中 {len(hits)} 个文本文件', {'query': query, 'items': hits}

        if action == 'files.read':
            target = self._validate_whitelisted_path(str(args.get('path') or ''), must_exist=True)
            max_chars = max(500, min(20000, int(args.get('max_chars') or 8000)))
            content, truncated = _read_text_best_effort(target, max_chars)
            return f'已读取文件 {target.name}（{len(content)} 字符）', {
                'path': str(target),
                'name': target.name,
                'size': int(target.stat().st_size),
                'truncated': truncated,
                'content': content,
            }

        if action == 'files.send_to_phone':
            target = self._validate_whitelisted_path(str(args.get('path') or ''), must_exist=True)
            size = int(target.stat().st_size)
            if size <= 0:
                raise ValueError('文件内容为空')
            if size > PHONE_UPLOAD_MAX_BYTES:
                raise ValueError('单个文件超过 15 MB 上限')
            with self._lock:
                cb = self.upload_callback
            if cb is None:
                raise RuntimeError('尚未登录 5G 云账号或上传通道未就绪')
            raw = target.read_bytes()
            mime = mimetypes.guess_type(target.name)[0] or 'application/octet-stream'
            note = str(args.get('note') or f'来自电脑目录：{target.parent.name}')[:120]
            res = cb(target.name, raw, mime, note)
            fobj = res.get('file') if isinstance(res, dict) else {}
            relay_id = str((fobj or {}).get('id') or '')
            return f'已将「{target.name}」发送到手机助理文件夹', {
                'path': str(target),
                'name': target.name,
                'size': size,
                'mime': mime,
                'relay_file_id': relay_id,
            }

        if action == 'clipboard.read':
            text = _win32_read_clipboard()
            clipped = text[:16000]
            return f'已读取剪贴板（{len(clipped)} 字符）' if clipped else '当前电脑剪贴板为空（无纯文本内容）', {
                'text': clipped,
                'truncated': len(text) > 16000,
                'length': len(text),
            }

        if action == 'clipboard.write':
            text = str(args.get('text') or '')[:32000]
            _win32_write_clipboard(text)
            return f'已写入电脑剪贴板（{len(text)} 字符）', {'length': len(text)}

        if action == 'screen.active_window':
            win = _win32_active_window()
            desc = f"{win.get('process') or '未知进程'} - {win.get('title') or '无标题窗口'}"
            return f'当前活动窗口：{desc}', win

        if action == 'screen.apps':
            limit = max(1, min(50, int(args.get('limit') or 25)))
            wins = _win32_visible_windows(limit=limit)
            return f'当前共有 {len(wins)} 个可见桌面窗口', {'windows': wins}

        if action == 'screen.capture':
            try:
                from PIL import Image, ImageGrab  # type: ignore
            except ImportError as exc:
                raise RuntimeError('本机未安装 Pillow，无法截屏') from exc
            img = ImageGrab.grab()
            w, h = img.size
            if w > 1280:
                nh = max(1, round(h * 1280 / w))
                img = img.resize((1280, nh), Image.Resampling.LANCZOS)
                w, h = img.size
            if img.mode != 'RGB':
                img = img.convert('RGB')
            buf = io.BytesIO()
            img.save(buf, format='JPEG', quality=80, optimize=True)
            jpeg_bytes = buf.getvalue()
            self.captures_dir.mkdir(parents=True, exist_ok=True)
            ts = datetime.now().strftime('%Y%m%d-%H%M%S')
            cap_name = f'pc-screen-{ts}.jpg'
            cap_path = self.captures_dir / cap_name
            cap_path.write_bytes(jpeg_bytes)
            # Prune old captures
            try:
                old_caps = sorted(self.captures_dir.glob('pc-screen-*.jpg'), key=lambda p: p.stat().st_mtime, reverse=True)
                for p in old_caps[MAX_CAPTURES_KEEP:]:
                    p.unlink(missing_ok=True)
            except OSError:
                pass
            relay_id = ''
            upload_error = ''
            want_upload = bool(args.get('send_to_phone', True))
            with self._lock:
                cb = self.upload_callback
            if want_upload and cb is not None:
                try:
                    up = cb(cap_name, jpeg_bytes, 'image/jpeg', '电脑实时截屏')
                    fobj = up.get('file') if isinstance(up, dict) else {}
                    relay_id = str((fobj or {}).get('id') or '')
                except Exception as exc:
                    upload_error = str(exc)[:160]
            data: dict[str, Any] = {
                'path': str(cap_path),
                'name': cap_name,
                'width': w,
                'height': h,
                'size': len(jpeg_bytes),
                'relay_file_id': relay_id,
            }
            if upload_error:
                data['upload_error'] = upload_error
            if args.get('include_b64') and len(jpeg_bytes) <= 450_000:
                data['image_b64'] = base64.b64encode(jpeg_bytes).decode('ascii')
            msg = f'已截取电脑屏幕（{w}x{h}）' + ('并上传到手机' if relay_id else '')
            return msg, data

        if action == 'system.info':
            info = _read_system_info()
            mem = info.get('memory') or {}
            bat = info.get('battery') or {}
            parts = [f"主机 {info.get('host', '')}"]
            if mem:
                parts.append(f"内存占用 {mem.get('used_percent')}%（可用 {mem.get('avail_gb')} GB）")
            if bat and bat.get('percent') is not None:
                charge = '充电中' if bat.get('charging') else '未插电'
                parts.append(f"电量 {bat.get('percent')}%（{charge}）")
            return '；'.join(parts), info

        if action == 'rag.status':
            with self._lock:
                rag = self.rag_index
            if rag is None:
                raise RuntimeError('本地知识库模块未初始化')
            st = rag.status()
            return (
                f"电脑知识库已索引 {st.get('doc_count', 0)} 篇文档 / {st.get('chunk_count', 0)} 个切片（{st.get('embed_mode', 'local-hybrid')}）",
                st,
            )

        if action == 'rag.search':
            with self._lock:
                rag = self.rag_index
            if rag is None:
                raise RuntimeError('本地知识库模块未初始化')
            query = str(args.get('query') or '').strip()
            top_k = min(15, max(1, int(args.get('top_k') or 6)))
            source_type = str(args.get('source_type') or '').strip()
            res = rag.search(query=query, top_k=top_k, source_type=source_type, source='connector')
            hits = res.get('hits') or []
            msg = f"在电脑知识库命中 {len(hits)} 条相关片段" if hits else '电脑知识库中暂无与该问题高度匹配的内容'
            return msg, res

        if action == 'cards.list':
            with self._lock:
                cs = self.card_store
            if cs is None:
                raise RuntimeError('交互卡片模块未初始化')
            cards = cs.list_cards()
            return f'桌面卡片库当前共有 {len(cards)} 张交互卡片', {'cards': cards[:25]}

        if action == 'cards.push':
            with self._lock:
                cs = self.card_store
            if cs is None:
                raise RuntimeError('交互卡片模块未初始化')
            saved = cs.upsert_card(
                card_id=args.get('id'),
                title=str(args.get('title') or ''),
                kind=str(args.get('kind') or 'a2ui'),
                spec=args.get('spec') if isinstance(args.get('spec'), dict) else {},
                html=str(args.get('html') or ''),
                state=args.get('state') if isinstance(args.get('state'), dict) else {},
                source=str(args.get('source') or 'connector'),
                source_ref=str(args.get('source_ref') or ''),
                pinned=True,
            )
            return f"已保存交互卡片「{saved['title']}」", {'card': saved}

        raise ValueError(f'未知连接器动作：{action}')

    def invoke(
        self,
        action: str,
        args: dict[str, Any] | None = None,
        *,
        source: str = 'unknown',
        non_blocking: bool = False,
        approval_hook: Callable[[dict[str, Any]], None] | None = None,
        approval_timeout_s: float = 90.0,
    ) -> dict[str, Any]:
        clean_action = str(action or '').strip()
        call_args = dict(args or {})
        group = ACTION_TO_GROUP.get(clean_action)
        if not group:
            return {'ok': False, 'status': 'invalid', 'action': clean_action, 'error': f'不支持的连接器动作：{clean_action}'}

        # Step 1: validate arguments & security boundaries BEFORE policy / approval prompts.
        try:
            self._prevalidate_action(clean_action, call_args)
        except PermissionError as exc:
            err = str(exc)
            with self._lock:
                self._append_audit_locked({
                    'id': uuid.uuid4().hex[:12],
                    'at': _utc_iso(),
                    'source': source,
                    'action': clean_action,
                    'status': 'blocked',
                    'summary': err[:240],
                })
            return {'ok': False, 'status': 'blocked', 'action': clean_action, 'error': err}
        except Exception as exc:
            err = str(exc)
            return {'ok': False, 'status': 'invalid', 'action': clean_action, 'error': err}

        # Step 2: check policy
        with self._lock:
            policy = self._read_raw_config()['policies'].get(group, 'off')
        if policy == 'off':
            err = f'电脑端「{ACTION_LABELS.get(clean_action, clean_action)}」已关闭（请在桌面端「🔌 个人连接器」开启）'
            with self._lock:
                self._append_audit_locked({
                    'id': uuid.uuid4().hex[:12],
                    'at': _utc_iso(),
                    'source': source,
                    'action': clean_action,
                    'status': 'disabled',
                    'summary': err[:240],
                })
            return {'ok': False, 'status': 'disabled', 'action': clean_action, 'error': err}

        # Step 3: single-use approval if policy == 'approve' (bypass only for local desktop self-test)
        if policy == 'approve' and source != 'desktop_self_test':
            token_id = 'cap_' + uuid.uuid4().hex[:12]
            ev = threading.Event()
            ttl = max(5.0, float(approval_timeout_s))
            deadline = time.monotonic() + ttl
            reason = f"{'手机 5G/局域网' if source.startswith(('relay', 'lan', 'mobile')) else '本机'}请求{ACTION_LABELS.get(clean_action, clean_action)}"
            args_summary = json.dumps(call_args, ensure_ascii=False)[:220]
            record = {
                'token_id': token_id,
                'task_id': '__connectors__',
                'task_title': '桌面个人连接器',
                'tool': f'connector:{clean_action}',
                'args_summary': args_summary,
                'reason': reason,
                'status': 'pending',
                'expires_at': _utc_iso(ttl),
                'deadline': deadline,
                'event': ev,
            }
            with self._lock:
                self._pending_approvals[token_id] = record
            if non_blocking:
                return {
                    'ok': False,
                    'status': 'waiting_approval',
                    'action': clean_action,
                    'token_id': token_id,
                    'tool': record['tool'],
                    'reason': reason,
                    'args_summary': args_summary,
                    'expires_at': record['expires_at'],
                    'error': f'等待确认：{reason}',
                }
            if approval_hook is not None:
                try:
                    approval_hook(record)
                except Exception:
                    pass
            while not ev.is_set():
                if self._stopping.is_set() or time.monotonic() >= deadline:
                    break
                ev.wait(0.25)
            with self._lock:
                st = record.get('status')
                self._pending_approvals.pop(token_id, None)
                if st != 'approved':
                    final_st = 'denied' if st == 'denied' else 'timeout'
                    msg = '用户已拒绝本次连接器调用' if final_st == 'denied' else '审批超时，已自动拒绝'
                    self._append_audit_locked({
                        'id': uuid.uuid4().hex[:12],
                        'at': _utc_iso(),
                        'source': source,
                        'action': clean_action,
                        'status': final_st,
                        'summary': msg,
                    })
                    return {'ok': False, 'status': final_st, 'action': clean_action, 'token_id': token_id, 'error': msg}

        # Step 4: execute action
        try:
            summary, data = self._execute_action(clean_action, call_args)
            with self._lock:
                self._append_audit_locked({
                    'id': uuid.uuid4().hex[:12],
                    'at': _utc_iso(),
                    'source': source,
                    'action': clean_action,
                    'status': 'completed',
                    'summary': summary[:240],
                })
            return {
                'ok': True,
                'status': 'completed',
                'action': clean_action,
                'summary': summary,
                'data': data,
            }
        except PermissionError as exc:
            err = str(exc)
            with self._lock:
                self._append_audit_locked({
                    'id': uuid.uuid4().hex[:12],
                    'at': _utc_iso(),
                    'source': source,
                    'action': clean_action,
                    'status': 'blocked',
                    'summary': err[:240],
                })
            return {'ok': False, 'status': 'blocked', 'action': clean_action, 'error': err}
        except Exception as exc:
            err = str(exc)[:300] or '连接器执行失败'
            with self._lock:
                self._append_audit_locked({
                    'id': uuid.uuid4().hex[:12],
                    'at': _utc_iso(),
                    'source': source,
                    'action': clean_action,
                    'status': 'failed',
                    'summary': err[:240],
                })
            return {'ok': False, 'status': 'failed', 'action': clean_action, 'error': err}
