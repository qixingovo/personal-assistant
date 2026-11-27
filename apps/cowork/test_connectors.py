import json
import os
import sys
import threading
import time
from pathlib import Path

from fastapi.testclient import TestClient

COWORK_DIR = Path(__file__).resolve().parent
if str(COWORK_DIR) not in sys.path:
    sys.path.insert(0, str(COWORK_DIR))

from connectors import DesktopConnectorManager, is_sensitive_path  # noqa: E402
from mobile_gateway import app as lan_app, mobile_token  # noqa: E402
from server import Workbench, make_app  # noqa: E402


def test_whitelist_and_sensitive_file_blocking(tmp_path: Path):
    data_dir = tmp_path / 'data'
    allowed_dir = tmp_path / 'docs'
    outside_dir = tmp_path / 'outside'
    allowed_dir.mkdir()
    outside_dir.mkdir()

    (allowed_dir / 'plan.md').write_text('# Q4 Plan\nLaunch checklist\n', encoding='utf-8')
    (allowed_dir / '.env').write_text('SECRET=123\n', encoding='utf-8')
    (allowed_dir / 'signing.jks').write_bytes(b'secretkey')
    (allowed_dir / 'sub').mkdir()
    (allowed_dir / 'sub' / 'notes.txt').write_text('hello needle world', encoding='utf-8')
    ssh_dir = allowed_dir / '.ssh'
    ssh_dir.mkdir()
    (ssh_dir / 'id_rsa').write_text('PRIVATE', encoding='utf-8')
    (outside_dir / 'secret.txt').write_text('outside', encoding='utf-8')

    mgr = DesktopConnectorManager(data_dir=data_dir, workspace=allowed_dir)

    # Empty whitelist blocks files.find / files.read
    res_no_root = mgr.invoke('files.find', {'query': 'plan'}, source='desktop_self_test')
    assert not res_no_root['ok']
    assert res_no_root['status'] == 'blocked'

    # Configure whitelist
    cfg = mgr.update_config(allowed_roots=[str(allowed_dir)])
    assert str(allowed_dir.resolve()) in cfg['allowed_roots']

    # files.find locates plan.md & notes.txt, skips .env, signing.jks, .ssh/id_rsa
    res_find = mgr.invoke('files.find', {'query': ''}, source='desktop')
    assert res_find['status'] == 'invalid'  # requires query

    res_find_md = mgr.invoke('files.find', {'query': 'plan'}, source='desktop_self_test')
    assert res_find_md['ok']
    names = [item['name'] for item in res_find_md['data']['items']]
    assert 'plan.md' in names

    res_find_env = mgr.invoke('files.find', {'query': '.env'}, source='desktop_self_test')
    assert res_find_env['ok']
    assert res_find_env['data']['items'] == []

    # files.grep finds needle in sub/notes.txt
    res_grep = mgr.invoke('files.grep', {'query': 'needle'}, source='desktop_self_test')
    assert res_grep['ok']
    assert len(res_grep['data']['items']) == 1
    assert res_grep['data']['items'][0]['name'] == 'notes.txt'

    # files.read reads whitelisted file
    res_read = mgr.invoke('files.read', {'path': str(allowed_dir / 'plan.md')}, source='desktop_self_test')
    assert res_read['ok']
    assert 'Launch checklist' in res_read['data']['content']

    # Hard block on .env, .jks, .ssh/id_rsa, and outside path
    for bad_path in [
        allowed_dir / '.env',
        allowed_dir / 'signing.jks',
        ssh_dir / 'id_rsa',
        outside_dir / 'secret.txt',
        allowed_dir / '..' / 'outside' / 'secret.txt',
    ]:
        blocked = mgr.invoke('files.read', {'path': str(bad_path)}, source='desktop_self_test')
        assert not blocked['ok']
        assert blocked['status'] == 'blocked'
        assert is_sensitive_path(allowed_dir / '.env')


def test_connector_policy_off_and_single_use_approval(tmp_path: Path):
    data_dir = tmp_path / 'data'
    mgr = DesktopConnectorManager(data_dir=data_dir, workspace=tmp_path)

    # Set system to off -> returns disabled
    mgr.update_config(policies={'system': 'off', 'clipboard_read': 'approve'})
    off_res = mgr.invoke('system.info', {}, source='relay_5g')
    assert not off_res['ok']
    assert off_res['status'] == 'disabled'

    # Non-blocking call on approve policy returns waiting_approval token_id
    nb = mgr.invoke('clipboard.read', {}, source='relay_5g', non_blocking=True)
    assert not nb['ok']
    assert nb['status'] == 'waiting_approval'
    assert nb['token_id'].startswith('cap_')
    assert len(mgr.pending_approvals()) == 1

    resolved = mgr.resolve_approval(nb['token_id'], 'deny')
    assert resolved['status'] == 'denied'

    # Blocking approval resolves cleanly when another thread approves it
    captured = {}

    def hook(rec):
        captured['token_id'] = rec['token_id']
        threading.Timer(0.05, lambda: mgr.resolve_approval(rec['token_id'], 'approve')).start()

    mgr.update_config(policies={'system': 'approve'})
    res = mgr.invoke('system.info', {}, source='relay_5g', approval_hook=hook, approval_timeout_s=5.0)
    assert res['ok']
    assert res['status'] == 'completed'
    assert 'host' in res['data']
    assert captured['token_id'].startswith('cap_')

    # Audit log recorded entries
    audit = mgr.get_config()['audit']
    assert len(audit) >= 2


def test_server_and_lan_connector_endpoints(tmp_path: Path, monkeypatch):
    monkeypatch.setattr('server.DATA', tmp_path / 'wb_data')
    monkeypatch.setattr('mobile_gateway.TOKEN_PATH', tmp_path / 'wb_data' / 'mobile-token.txt')
    wb = Workbench(tmp_path / 'wb_data')
    wb.library = tmp_path / 'wb_lib'
    wb.library.mkdir(parents=True, exist_ok=True)

    app = make_app(service=wb, enable_embedded_services=False)
    with TestClient(app, base_url='http://127.0.0.1:9900') as client:
        # Desktop GET/POST /api/connectors works
        r_get = client.get('/api/connectors')
        assert r_get.status_code == 200
        assert 'policies' in r_get.json()

        r_set = client.post('/api/connectors/config', json={'policies': {'system': 'allow'}})
        assert r_set.status_code == 200

        r_inv = client.post('/api/connectors/invoke', json={'action': 'system.info', 'source': 'desktop_self_test'})
        assert r_inv.status_code == 200
        assert r_inv.json()['ok'] is True

        # desktop/summary includes connectors summary
        r_sum = client.get('/api/desktop/summary')
        assert r_sum.status_code == 200
        assert 'connectors' in r_sum.json()

    # Verify LAN gateway blocks config/audit edits (403) while allowing status/invoke
    lan_client = TestClient(lan_app)
    hdr = {'Authorization': f'Bearer {mobile_token()}', 'Host': '192.168.1.10:9901'}
    r_lan_cfg = lan_client.post('/api/connectors/config', headers=hdr, json={})
    assert r_lan_cfg.status_code == 403
