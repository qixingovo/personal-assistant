import sys
from pathlib import Path

from fastapi.testclient import TestClient

COWORK_DIR = Path(__file__).resolve().parent
if str(COWORK_DIR) not in sys.path:
    sys.path.insert(0, str(COWORK_DIR))

from cards import InteractiveCardStore, extract_cards_from_markdown  # noqa: E402
from connectors import DesktopConnectorManager  # noqa: E402
from mobile_gateway import app as lan_app, mobile_token  # noqa: E402
from server import Workbench, make_app  # noqa: E402


def test_extract_cards_and_store_roundtrip(tmp_path: Path):
    md = """
下面为你生成一张交互打卡板：

```a2ui
{
  "type": "checklist",
  "title": "每日复盘清单",
  "items": [{"id": "a", "label": "阅读论文"}]
}
```

以及一个自定义 HTML 小工具：

```html
<!doctype html><html><head><title>计时器</title></head><body><button onclick="window.PA_CARD.toast('hi')">Go</button></body></html>
```
"""
    extracted = extract_cards_from_markdown(md, source='task', source_ref='t1')
    assert len(extracted) == 2
    assert extracted[0]['kind'] == 'a2ui'
    assert extracted[0]['title'] == '每日复盘清单'
    assert extracted[1]['kind'] == 'html'
    assert extracted[1]['title'] == '计时器'

    store = InteractiveCardStore(tmp_path / 'data')
    tpl_card = store.create_from_template('habit_board')
    assert tpl_card['kind'] == 'a2ui'
    assert tpl_card['spec']['type'] == 'checklist'

    ev_res = store.record_event(tpl_card['id'], 'save_state', {'checked': {'water': True}})
    assert ev_res['card']['state']['checked']['water'] is True
    assert len(store.recent_events()) == 1

    conn = DesktopConnectorManager(data_dir=tmp_path / 'data', workspace=tmp_path, card_store=store)
    push_res = conn.invoke('cards.push', {
        'title': '远程推送看板',
        'kind': 'a2ui',
        'spec': {'type': 'metrics', 'title': '指标', 'metrics': [{'label': '测试', 'value': '100%'}]},
    }, source='relay_5g')
    assert push_res['ok'] is True
    list_res = conn.invoke('cards.list', {}, source='relay_5g')
    assert list_res['ok'] is True
    assert any(c['title'] == '远程推送看板' for c in list_res['data']['cards'])


def test_cards_api_events_debug_stream_and_lan_guards(tmp_path: Path, monkeypatch):
    monkeypatch.setattr('server.DATA', tmp_path / 'wb_data')
    monkeypatch.setattr('mobile_gateway.TOKEN_PATH', tmp_path / 'wb_data' / 'mobile-token.txt')
    wb = Workbench(tmp_path / 'wb_data')
    wb.library = tmp_path / 'wb_lib'
    wb.library.mkdir(parents=True, exist_ok=True)

    app = make_app(service=wb, enable_embedded_services=False)
    with TestClient(app, base_url='http://127.0.0.1:9900') as client:
        # 1. Create card from template
        r_tpl = client.post('/api/cards', json={'template_id': 'weekly_chart'})
        assert r_tpl.status_code == 200
        card = r_tpl.json()['card']
        cid = card['id']

        # 2. save_state event persists
        r_st = client.post(f'/api/cards/{cid}/event', json={
            'type': 'save_state',
            'payload': {'series_values': {'coding': 20}},
            'source': 'desktop',
        })
        assert r_st.status_code == 200
        assert r_st.json()['card']['state']['series_values']['coding'] == 20

        # 3. add_todo event appends to active/card-todos.md
        r_todo = client.post(f'/api/cards/{cid}/event', json={
            'type': 'add_todo',
            'payload': {'todo_title': '优化时间配比', 'todo_due': '明天 10:00'},
        })
        assert r_todo.status_code == 200
        todo_file = wb.library / 'todo' / 'active' / 'card-todos.md'
        assert todo_file.is_file()
        assert '优化时间配比' in todo_file.read_text(encoding='utf-8')

        # 4. send_to_assistant creates new task when create_task=True
        r_ask = client.post(f'/api/cards/{cid}/event', json={
            'type': 'send_to_assistant',
            'payload': {'prompt': '分析本周耗时数据', 'create_task': True},
        })
        assert r_ask.status_code == 200
        assert r_ask.json()['created_task_id']

        # 5. Oversized payload (>16 KB) rejected cleanly
        r_big = client.post(f'/api/cards/{cid}/event', json={
            'type': 'emit',
            'payload': {'blob': 'x' * 20000},
        })
        assert r_big.status_code == 400

        # 6. Debug stream includes card events
        r_dbg = client.get('/api/debug/stream')
        assert r_dbg.status_code == 200
        cats = {tr['category'] for tr in r_dbg.json()['traces']}
        assert 'card' in cats

        # 7. Delete card works
        r_del = client.post(f'/api/cards/{cid}/delete', json={})
        assert r_del.status_code == 200
        assert r_del.json()['ok'] is True

    # LAN gateway blocks /api/cards/sync
    lan_client = TestClient(lan_app)
    hdr = {'Authorization': f'Bearer {mobile_token()}', 'Host': '192.168.1.10:9901'}
    assert lan_client.post('/api/cards/sync', headers=hdr, json={}).status_code == 403
