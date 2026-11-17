import importlib.util
import json
import sys
import threading
import time
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

spec = importlib.util.spec_from_file_location('cowork_server', Path(__file__).with_name('server.py'))
s = importlib.util.module_from_spec(spec)
spec.loader.exec_module(s)


@pytest.fixture
def workbench(tmp_path):
    return s.Workbench(tmp_path / 'state', tmp_path / 'personal')


def create(w, token='create-1'):
    return w.create('独立任务', '合成要求', 'general', 'learning', token)


def test_seed_no_fake_personal_facts(workbench):
    files = s.list_files(workbench.library)
    assert {'learning/index.md', 'life/index.md', 'todo/active/index.md', 'profile.md'} <= {f['path'] for f in files}
    assert workbench.tasks() == []


def test_main_chat_dedup_and_not_work_card(workbench):
    chat = workbench.main_chat()
    assert chat['kind'] == 'chat' and chat['agent_id'] == 'default'
    assert workbench.main_chat()['id'] == chat['id']
    workbench.send_chat('hello', 'chat-command')
    workbench.send_chat('hello', 'chat-command')
    events = workbench.detail(chat['id'])['events']
    assert len([e for e in events if e['type'] == 'user']) == 1
    assert not (workbench.library / 'tasks' / chat['id']).exists()


def test_chat_api_does_not_list_as_work(workbench):
    with TestClient(s.make_app(workbench), base_url='http://127.0.0.1:9900') as client:
        assert client.get('/api/chat').json()['task']['kind'] == 'chat'
        assert client.get('/api/state').json()['tasks'] == []


def test_lan_api_requires_token(workbench):
    app = s.make_app(workbench, lan=True, token='synthetic-test-token')
    with TestClient(app, base_url='http://192.168.1.8:9901') as client:
        assert client.get('/api/health').status_code == 401
        assert client.get('/api/health', headers={'Authorization': 'Bearer synthetic-test-token'}).status_code == 200


def test_create_idempotent_and_conflict(workbench):
    a = create(workbench)
    assert a['id'] == create(workbench)['id']
    assert a['status'] == 'draft'
    with pytest.raises(s.HTTPException) as exc:
        workbench.create('different', '合成要求', 'general', 'learning', 'create-1')
    assert exc.value.status_code == 409
    assert (workbench.library / 'tasks' / a['id'] / 'task.md').exists()


def test_queue_dedup_and_per_task_identity(workbench):
    a = create(workbench)
    b = create(workbench, 'create-2')
    assert a['session_id'] != b['session_id'] and a['agent_id'] != b['agent_id']
    workbench.queue(a['id'], '', 'run-1')
    workbench.queue(a['id'], '', 'run-1')
    assert workbench.get(a['id'])['status'] == 'queued'
    with pytest.raises(s.HTTPException):
        workbench.queue(a['id'], '', 'run-2')
    workbench.cancel(a['id'])
    assert workbench.get(a['id'])['status'] == 'cancelled'
    assert workbench.get(b['id'])['status'] == 'draft'


@pytest.mark.parametrize('rel', ['../other', 'a/../../other', '/etc/a', 'C:/a', 'a\\b', 'a//b', 'a/.env', 'NUL.md', 'a/CON.txt', 'a/foo.'])
def test_path_guard(workbench, rel):
    with pytest.raises(s.HTTPException):
        s.safe_path(workbench.library, rel)


def test_revision_conflict_and_tasks_readonly(workbench):
    p = workbench.library_path('learning/sample.md')
    first = workbench.save(p, '# one', None)
    workbench.save(p, '# two', first['revision'])
    with pytest.raises(s.HTTPException) as exc:
        workbench.save(p, '# overwrite stale', first['revision'])
    assert exc.value.status_code == 409
    assert p.read_text(encoding='utf-8') == '# two'
    with pytest.raises(s.HTTPException):
        workbench.library_path('tasks/another/task.md')
    with pytest.raises(s.HTTPException):
        workbench.library_path('Tasks/another/task.md')


def test_task_files_scoped(workbench):
    a = create(workbench)
    with pytest.raises(s.HTTPException):
        workbench.file_path(a['id'], 'MEMORY.md')
    with pytest.raises(s.HTTPException):
        workbench.file_path(a['id'], 'outputs/../../another/MEMORY.md')
    p = workbench.file_path(a['id'], 'outputs/hello.py')
    assert p.is_relative_to(workbench.data / 'workers' / a['id'])


def test_restart_never_replays_running(workbench):
    a = create(workbench)
    workbench.update(a['id'], status='running', request_id='uncertain-receipt')
    workbench.start()
    try:
        assert workbench.get(a['id'])['status'] == 'needs_review'
        with pytest.raises(s.HTTPException):
            workbench.queue(a['id'], 'continue', 'new-token')
    finally:
        workbench.stop()


def test_reconcile_requires_explicit_confirmation(workbench):
    a = create(workbench)
    workbench.update(a['id'], status='needs_review')
    with pytest.raises(s.HTTPException):
        workbench.reconcile(a['id'])
    workbench.reconcile(a['id'], confirmed=True)
    assert workbench.get(a['id'])['status'] == 'cancelled'
    workbench.queue(a['id'], 'explicit next step', 'next-run')
    assert workbench.get(a['id'])['status'] == 'queued'


def test_cancel_ack_does_not_release_uncertain_slot(workbench):
    a = create(workbench)
    class FakeCow:
        def post(self, *args):
            return {'status': 'success', 'cancelled': 0}
    workbench.cow = FakeCow()
    workbench.update(a['id'], status='needs_review')
    workbench.cancel(a['id'])
    assert workbench.get(a['id'])['status'] == 'needs_review'


def test_prepare_cancel_failure_never_dispatches(workbench, monkeypatch):
    a = create(workbench)
    workbench.queue(a['id'], '', 'run-1')
    workbench.update(a['id'], status='running')
    class FakeCow:
        def post(self, *args):
            raise RuntimeError('transport failed')
    workbench.cow = FakeCow()
    def fake_prepare(t):
        workbench.cancel(t['id'])
    monkeypatch.setattr(workbench, 'prepare', fake_prepare)
    workbench.run(a['id'])
    assert workbench.get(a['id'])['status'] == 'needs_review'
    assert workbench.get(a['id'])['request_id'] is None


def test_old_stream_does_not_overwrite_new_generation(workbench, monkeypatch):
    a = create(workbench)
    workbench.queue(a['id'], '', 'run-1')
    workbench.update(a['id'], status='running')
    class Stream:
        def __enter__(self): return self
        def __exit__(self, *args): pass
        def raise_for_status(self): pass
        def iter_lines(self, **kwargs):
            workbench.update(a['id'], run_token='new-generation', final='NEW RESULT')
            yield b'data: {"type":"done","seq":1,"content":"OLD RESULT"}'
    class FakeCow:
        def post(self, *args): return {'status': 'success', 'request_id': 'old-request'}
        def stream(self, *args): return Stream()
    workbench.cow = FakeCow()
    monkeypatch.setattr(workbench, 'prepare', lambda t: None)
    workbench.run(a['id'])
    assert workbench.get(a['id'])['final'] == 'NEW RESULT'
    assert not any(e.get('content') == 'OLD RESULT' for e in workbench.detail(a['id'])['events'])


def test_events_dedup(workbench):
    a = create(workbench)
    workbench.event(a['id'], 'reply', upstream_key='r:1', content='one')
    workbench.event(a['id'], 'reply', upstream_key='r:1', content='one')
    replies = [e for e in workbench.detail(a['id'])['events'] if e['type'] == 'reply']
    assert len(replies) == 1


def test_api_and_origin_guard(workbench):
    app = s.make_app(workbench)
    with TestClient(app, base_url='http://127.0.0.1:9900') as client:
        assert client.get('/api/health').status_code == 200
        assert client.get('/api/state').json()['tasks'] == []
        assert client.post('/api/tasks', json={'title': 'x', 'prompt': 'y'}, headers={'Origin': 'https://example.com'}).status_code == 403
        assert client.get('/api/health', headers={'Host': 'evil.example'}).status_code == 403
        task = client.post('/api/tasks', json={'title': 'x', 'prompt': 'y', 'request_id': 'ui-new'}).json()
        assert task['status'] == 'draft'
        detail = client.get('/api/tasks/' + task['id']).json()
        assert detail['task']['id'] == task['id']
        r = client.post('/api/library/file', json={'path': 'life/new.md', 'content': '# life', 'revision': None})
        assert r.status_code == 200
        assert client.get('/api/library/file', params={'path': 'life/new.md'}).json()['content'] == '# life'


def test_parallel_scheduler_bounded(workbench, monkeypatch):
    gate = threading.Event()
    running = []
    lock = threading.Lock()
    def fake_run(task_id):
        with lock:
            running.append(task_id)
        gate.wait(5)
        workbench.update(task_id, status='completed')
    monkeypatch.setattr(workbench, 'run', fake_run)
    ids = [create(workbench, f'create-{i}')['id'] for i in range(3)]
    for i, task_id in enumerate(ids):
        workbench.queue(task_id, '', f'run-{i}')
    workbench.start()
    try:
        deadline = time.monotonic() + 3
        while len(running) < 2 and time.monotonic() < deadline:
            threading.Event().wait(.02)
        assert len(running) == 2
        assert sum(t['status'] == 'queued' for t in workbench.tasks()) == 1
    finally:
        workbench.stop()
        gate.set()
        for thread in list(workbench.threads):
            thread.join(timeout=3)
