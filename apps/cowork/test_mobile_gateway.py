import importlib.util
from pathlib import Path
from fastapi.testclient import TestClient

spec = importlib.util.spec_from_file_location('gateway', Path(__file__).with_name('mobile_gateway.py'))
g = importlib.util.module_from_spec(spec)
spec.loader.exec_module(g)


def test_gateway_token_and_path_allowlist(monkeypatch):
    monkeypatch.setattr(g, 'mobile_token', lambda: 'synthetic-token')
    calls = []
    class FakeResponse:
        content = b'{"status":"ok"}'
        status_code = 200
    def fake_request(*args, **kwargs):
        calls.append((args, kwargs))
        return FakeResponse()
    monkeypatch.setattr(g.requests, 'request', fake_request)
    with TestClient(g.app, base_url='http://192.168.1.8:9901', client=('192.168.1.10', 5000)) as c:
        assert c.get('/api/state').status_code == 401
        headers = {'Authorization': 'Bearer synthetic-token'}
        assert c.get('/api/connection', headers=headers).status_code == 403
        assert c.get('/api/tasks/../connection', headers=headers).status_code == 403
        assert c.get('/api/state', headers={**headers, 'Origin': 'https://evil.example'}).status_code == 403
        assert c.get('/api/health', headers=headers).status_code == 200
        assert calls[-1][0][1] == 'http://127.0.0.1:9900/api/health'
        assert 'Authorization' not in calls[-1][1]['headers']
        assert c.get('/api/tool-permissions', headers=headers).status_code == 200
        assert c.post('/api/tasks/task-1/steer', headers=headers, json={'message': 'hi'}).status_code == 200
        assert c.get('/api/tasks/task-1/approvals', headers=headers).status_code == 200
        assert c.post('/api/tasks/task-1/approvals/apr_123', headers=headers, json={'decision': 'approve'}).status_code == 200
        assert c.get('/api/connectivity', headers=headers).status_code == 403
        assert c.post('/api/relay/login', headers=headers, json={'username': 'u', 'password': 'secret'}).status_code == 403
        assert c.get('/api/desktop/summary', headers=headers).status_code == 403
        assert c.post('/api/web/search', headers=headers, json={'query': 'test'}).status_code == 403
