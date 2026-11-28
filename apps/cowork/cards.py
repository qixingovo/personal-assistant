"""Unified Interactive Card Store & A2UI / HTML Bridge persistence (PA Card Bridge v1)."""
from __future__ import annotations

import json
import os
import re
import threading
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

MAX_CARDS = 60
MAX_EVENTS = 200
MAX_PAYLOAD_BYTES = 16 * 1024
MAX_HTML_BYTES = 128 * 1024
CARD_ID_RE = re.compile(r'^[a-zA-Z0-9_-]{3,80}$')
ALLOWED_EVENT_TYPES = frozenset({'save_state', 'emit', 'add_todo', 'send_to_assistant', 'copy_text', 'toast'})

STARTER_TEMPLATES: list[dict[str, Any]] = [
    {
        'id': 'tpl_habit_board',
        'template_id': 'habit_board',
        'title': '每日习惯打卡板',
        'kind': 'a2ui',
        'spec': {
            'type': 'checklist',
            'title': '每日习惯打卡板',
            'subtitle': '点击完成今日打卡，支持一键汇报给个人助理',
            'items': [
                {'id': 'water', 'label': '早起喝温水 300ml', 'hint': '唤醒代谢'},
                {'id': 'reading', 'label': '深度阅读 / 论文精读 30 分钟', 'hint': '输出 3 条笔记'},
                {'id': 'exercise', 'label': '运动拉伸 / 跑步 25 分钟', 'hint': '保持体能'},
                {'id': 'review', 'label': '睡前复盘今日待办与明日计划', 'hint': '清空收件箱'},
            ],
            'actions': [
                {'id': 'report', 'label': '向助理汇报今日打卡进度', 'style': 'primary', 'intent': 'send_to_assistant', 'prompt': '请结合我今天的习惯打卡状态，帮我简短总结并给明天建议。'},
                {'id': 'todo_missing', 'label': '把未完成项加待办', 'style': 'ghost', 'intent': 'add_todo', 'todo_title': '睡前完成今日剩余习惯打卡', 'todo_due': '今晚 21:30'},
            ],
        },
        'state': {'checked': {}, 'streak': 3},
    },
    {
        'id': 'tpl_weekly_chart',
        'template_id': 'weekly_chart',
        'title': '本周专注时间分布',
        'kind': 'a2ui',
        'spec': {
            'type': 'chart',
            'title': '本周专注时间分布（小时）',
            'subtitle': '支持就地微调各模块投入并回传助理分析',
            'unit': 'h',
            'series': [
                {'id': 'coding', 'label': '工程开发', 'value': 14, 'max': 25, 'color': '#2b5d88'},
                {'id': 'research', 'label': '阅读检索', 'value': 8, 'max': 25, 'color': '#4caf6a'},
                {'id': 'writing', 'label': '文档总结', 'value': 5, 'max': 25, 'color': '#e08b28'},
                {'id': 'fitness', 'label': '运动健康', 'value': 4, 'max': 25, 'color': '#6d62b5'},
            ],
            'actions': [
                {'id': 'analyze', 'label': '请助理分析本周时间配比', 'style': 'primary', 'intent': 'send_to_assistant', 'prompt': '请根据我当前交互图表中的本周时间分布数据，指出过载项并给出下周优化建议。'},
            ],
        },
        'state': {'series_values': {'coding': 14, 'research': 8, 'writing': 5, 'fitness': 4}},
    },
    {
        'id': 'tpl_project_kanban',
        'template_id': 'project_kanban',
        'title': '项目推进看板',
        'kind': 'a2ui',
        'spec': {
            'type': 'board',
            'title': '项目推进看板',
            'subtitle': '点击卡片可切换「待做 → 进行中 → 已完成」',
            'columns': [
                {'id': 'todo', 'label': '待做'},
                {'id': 'doing', 'label': '进行中'},
                {'id': 'done', 'label': '已完成'},
            ],
            'cards': [
                {'id': 'c1', 'title': '受控个人连接器上线', 'tag': '0.16', 'default_col': 'done'},
                {'id': 'c2', 'title': '混合语义 RAG 知识库', 'tag': '0.17', 'default_col': 'done'},
                {'id': 'c3', 'title': '交互卡片双端沙盒联调', 'tag': 'A2UI', 'default_col': 'doing'},
                {'id': 'c4', 'title': '整理本周复盘报告', 'tag': '文档', 'default_col': 'todo'},
            ],
            'actions': [
                {'id': 'sync_board', 'label': '同步看板状态给助理', 'style': 'primary', 'intent': 'send_to_assistant', 'prompt': '这是我更新后的项目看板状态，请帮我识别下一步最关键的阻塞项。'},
            ],
        },
        'state': {'card_columns': {'c1': 'done', 'c2': 'done', 'c3': 'doing', 'c4': 'todo'}},
    },
]

_A2UI_FENCE_RE = re.compile(r'```(?:a2ui|pa-card)[ \t]*\r?\n([\s\S]*?)\r?\n```', re.IGNORECASE)
_HTML_FENCE_RE = re.compile(r'```html[ \t]*\r?\n([\s\S]*?)\r?\n```', re.IGNORECASE)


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


def extract_cards_from_markdown(text: str, *, source: str = 'assistant', source_ref: str = '') -> list[dict[str, Any]]:
    src = (text or '').strip()
    if not src:
        return []
    out: list[dict[str, Any]] = []
    for idx, m in enumerate(_A2UI_FENCE_RE.finditer(src)):
        raw_json = m.group(1).strip()
        if not raw_json or len(raw_json.encode('utf-8')) > 64 * 1024:
            continue
        try:
            spec = json.loads(raw_json)
        except Exception:
            continue
        if not isinstance(spec, dict):
            continue
        title = str(spec.get('title') or spec.get('type') or f'交互卡片 {idx + 1}').strip()[:120]
        raw_state = spec.get('state') if isinstance(spec.get('state'), dict) else {}
        out.append({
            'id': str(spec.get('id') or f'card_{uuid.uuid4().hex[:10]}'),
            'title': title,
            'kind': 'a2ui',
            'spec': spec,
            'html': '',
            'state': raw_state,
            'source': source,
            'source_ref': source_ref,
        })
    for idx, m in enumerate(_HTML_FENCE_RE.finditer(src)):
        html = m.group(1).strip()
        if len(html) < 24 or len(html.encode('utf-8')) > MAX_HTML_BYTES:
            continue
        title_m = re.search(r'<title>([^<]{1,80})</title>', html, re.IGNORECASE)
        title = title_m.group(1).strip() if title_m else f'交互页面 {idx + 1}'
        out.append({
            'id': f'html_{uuid.uuid4().hex[:10]}',
            'title': title[:120],
            'kind': 'html',
            'spec': {},
            'html': html,
            'state': {},
            'source': source,
            'source_ref': source_ref,
        })
    return out


class InteractiveCardStore:
    """Thread-safe local storage for unified A2UI / HTML sandbox cards & bridge events."""

    def __init__(self, data_dir: Path) -> None:
        self.data_dir = Path(data_dir)
        self.cards_path = self.data_dir / 'interactive-cards.json'
        self.events_path = self.data_dir / 'card-events.jsonl'
        self._lock = threading.Lock()
        self.data_dir.mkdir(parents=True, exist_ok=True)

    def _read_cards_locked(self) -> list[dict[str, Any]]:
        if not self.cards_path.is_file():
            return []
        try:
            raw = json.loads(self.cards_path.read_text(encoding='utf-8'))
            return [c for c in raw if isinstance(c, dict) and c.get('id')] if isinstance(raw, list) else []
        except Exception:
            return []

    def _write_cards_locked(self, cards: list[dict[str, Any]]) -> None:
        trimmed = sorted(cards, key=lambda c: str(c.get('updated_at') or ''), reverse=True)[:MAX_CARDS]
        _atomic_write_text(self.cards_path, json.dumps(trimmed, ensure_ascii=False, indent=2))

    def templates(self) -> list[dict[str, Any]]:
        return [
            {
                'template_id': t['template_id'],
                'title': t['title'],
                'kind': t['kind'],
                'type': t['spec'].get('type', 'checklist'),
            }
            for t in STARTER_TEMPLATES
        ]

    def list_cards(self) -> list[dict[str, Any]]:
        with self._lock:
            return self._read_cards_locked()

    def get_card(self, card_id: str) -> dict[str, Any] | None:
        clean = (card_id or '').strip()
        with self._lock:
            for c in self._read_cards_locked():
                if str(c.get('id')) == clean:
                    return c
        return None

    def create_from_template(self, template_id: str) -> dict[str, Any]:
        clean = (template_id or '').strip()
        tpl = next((t for t in STARTER_TEMPLATES if t['template_id'] == clean), None)
        if not tpl:
            raise ValueError(f'未知卡片模板：{clean}')
        return self.upsert_card(
            card_id=f'card_{uuid.uuid4().hex[:10]}',
            title=tpl['title'],
            kind=tpl['kind'],
            spec=dict(tpl['spec']),
            html='',
            state=dict(tpl['state']),
            source='template',
            source_ref=clean,
            pinned=True,
        )

    def upsert_card(
        self,
        *,
        card_id: str | None = None,
        title: str,
        kind: str = 'a2ui',
        spec: dict[str, Any] | None = None,
        html: str = '',
        state: dict[str, Any] | None = None,
        source: str = 'desktop',
        source_ref: str = '',
        pinned: bool = True,
        updated_at: str | None = None,
    ) -> dict[str, Any]:
        clean_title = str(title or '').strip()[:120]
        if not clean_title:
            raise ValueError('卡片标题不能为空')
        clean_kind = str(kind or 'a2ui').strip().lower()
        if clean_kind not in ('a2ui', 'html'):
            raise ValueError('卡片类型必须为 a2ui 或 html')
        clean_html = str(html or '')
        if len(clean_html.encode('utf-8')) > MAX_HTML_BYTES:
            raise ValueError('卡片 HTML 内容超过 128 KB 上限')
        clean_spec = dict(spec or {}) if isinstance(spec, dict) else {}
        if len(json.dumps(clean_spec, ensure_ascii=False).encode('utf-8')) > 64 * 1024:
            raise ValueError('卡片规范 JSON 超过 64 KB 上限')
        clean_state = dict(state or {}) if isinstance(state, dict) else {}
        if len(json.dumps(clean_state, ensure_ascii=False).encode('utf-8')) > MAX_PAYLOAD_BYTES:
            raise ValueError('卡片状态数据超过 16 KB 上限')

        cid = str(card_id or '').strip() or f'card_{uuid.uuid4().hex[:10]}'
        if not CARD_ID_RE.match(cid):
            cid = f'card_{uuid.uuid4().hex[:10]}'
        now_iso = updated_at or _utc_iso()

        with self._lock:
            cards = self._read_cards_locked()
            existing = next((c for c in cards if str(c.get('id')) == cid), None)
            record = {
                'id': cid,
                'title': clean_title,
                'kind': clean_kind,
                'spec': clean_spec,
                'html': clean_html,
                'state': clean_state if state is not None else (existing.get('state', {}) if existing else {}),
                'source': str(source or 'desktop')[:32],
                'source_ref': str(source_ref or '')[:160],
                'pinned': bool(pinned),
                'created_at': str(existing.get('created_at')) if existing else now_iso,
                'updated_at': now_iso,
                'last_event': existing.get('last_event') if existing else None,
            }
            cards = [c for c in cards if str(c.get('id')) != cid]
            cards.insert(0, record)
            self._write_cards_locked(cards)
            return record

    def delete_card(self, card_id: str) -> bool:
        clean = (card_id or '').strip()
        with self._lock:
            cards = self._read_cards_locked()
            next_cards = [c for c in cards if str(c.get('id')) != clean]
            if len(next_cards) == len(cards):
                return False
            self._write_cards_locked(next_cards)
            return True

    def _read_events_locked(self, limit: int = 50) -> list[dict[str, Any]]:
        if not self.events_path.is_file():
            return []
        out: list[dict[str, Any]] = []
        try:
            for line in self.events_path.read_text(encoding='utf-8').splitlines():
                s = line.strip()
                if not s:
                    continue
                try:
                    obj = json.loads(s)
                    if isinstance(obj, dict):
                        out.append(obj)
                except Exception:
                    continue
                if len(out) >= limit:
                    break
        except Exception:
            return []
        return out

    def recent_events(self, limit: int = 30) -> list[dict[str, Any]]:
        with self._lock:
            return self._read_events_locked(limit=max(1, min(100, int(limit))))

    def record_event(
        self,
        card_id: str,
        event_type: str,
        payload: dict[str, Any] | None = None,
        *,
        source: str = 'desktop',
        receipt: str = '',
    ) -> dict[str, Any]:
        etype = str(event_type or '').strip().lower()
        if etype not in ALLOWED_EVENT_TYPES:
            raise ValueError(f'不支持的卡片事件类型：{etype}')
        body = dict(payload or {}) if isinstance(payload, dict) else {}
        encoded = json.dumps(body, ensure_ascii=False)
        if len(encoded.encode('utf-8')) > MAX_PAYLOAD_BYTES:
            raise ValueError('卡片事件载荷超过 16 KB 上限')

        now_iso = _utc_iso()
        with self._lock:
            cards = self._read_cards_locked()
            card = next((c for c in cards if str(c.get('id')) == card_id), None)
            if card is None:
                raise KeyError(f'卡片不存在：{card_id}')
            if etype == 'save_state':
                patch = body.get('state') if isinstance(body.get('state'), dict) else body
                cur_state = dict(card.get('state') or {})
                cur_state.update(patch)
                if len(json.dumps(cur_state, ensure_ascii=False).encode('utf-8')) > MAX_PAYLOAD_BYTES:
                    raise ValueError('合并后的卡片状态超过 16 KB 上限')
                card['state'] = cur_state
            ev_rec = {
                'id': f'cev_{uuid.uuid4().hex[:10]}',
                'card_id': card_id,
                'card_title': str(card.get('title') or card_id),
                'type': etype,
                'source': str(source or 'desktop')[:32],
                'event_name': str(body.get('event_name') or etype)[:64],
                'summary': receipt or str(body.get('prompt') or body.get('todo_title') or body.get('message') or encoded)[:220],
                'at': now_iso,
            }
            card['last_event'] = ev_rec
            card['updated_at'] = now_iso
            self._write_cards_locked(cards)

            events = self._read_events_locked(limit=MAX_EVENTS - 1)
            events.insert(0, ev_rec)
            _atomic_write_text(self.events_path, ''.join(json.dumps(e, ensure_ascii=False) + '\n' for e in events))
            return {'card': card, 'event': ev_rec}
