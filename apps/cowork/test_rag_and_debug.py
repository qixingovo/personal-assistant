import sys
from pathlib import Path

from fastapi.testclient import TestClient

COWORK_DIR = Path(__file__).resolve().parent
if str(COWORK_DIR) not in sys.path:
    sys.path.insert(0, str(COWORK_DIR))

from connectors import DesktopConnectorManager  # noqa: E402
from mobile_gateway import app as lan_app, mobile_token  # noqa: E402
from rag_index import LocalRagIndex  # noqa: E402
from server import Workbench, make_app  # noqa: E402


def test_rag_indexing_hybrid_search_and_security(tmp_path: Path):
    data_dir = tmp_path / 'data'
    lib_dir = tmp_path / 'library'
    allowed_dir = tmp_path / 'allowed_docs'
    lib_dir.mkdir(parents=True)
    allowed_dir.mkdir(parents=True)

    (allowed_dir / '报销制度.md').write_text(
        '# 差旅报销规范\n\n## 高铁与机票\n员工出差优先预订二等座与经济舱，发票需在每月 25 日前提交财务。\n',
        encoding='utf-8',
    )
    (allowed_dir / 'architecture.py').write_text(
        'def compute_cache_budget(max_tokens: int) -> int:\n    """Returns target token window for trident compaction."""\n    return max(4096, max_tokens // 2)\n',
        encoding='utf-8',
    )
    (allowed_dir / '.env').write_text('API_SECRET=never_index_this_secret\n', encoding='utf-8')
    (lib_dir / 'learning').mkdir(parents=True)
    (lib_dir / 'learning' / 'algorithms.md').write_text(
        '# 动态规划笔记\n\n状态压缩 DP 适合子集枚举问题，复杂度通常为 O(n * 2^n)。\n',
        encoding='utf-8',
    )

    wb = Workbench(data=data_dir, library=lib_dir)
    wb.create('排查登录态失效', '检查 FastAPI Cookie SameSite 与 CSRF 校验', 'coding', 'projects', 'req_rag_1')
    conn = DesktopConnectorManager(data_dir=data_dir, workspace=allowed_dir)
    conn.update_config(allowed_roots=[str(allowed_dir)])
    rag = LocalRagIndex(data_dir=data_dir, workbench=wb, connectors=conn)
    conn.set_rag_index(rag)

    st = rag.rebuild(force=True)
    assert st['doc_count'] >= 4
    assert st['chunk_count'] >= 4
    assert st['by_source']['whitelist'] == 2
    assert st['by_source']['library'] >= 1
    assert st['by_source']['task'] >= 1

    # Incremental second run skips unchanged docs cleanly
    st2 = rag.rebuild(force=False)
    assert st2['added'] == 0
    assert st2['updated'] == 0
    assert st2['skipped'] >= 4

    # Sensitive .env secret must NEVER enter index or search hits
    env_hits = rag.search('never_index_this_secret', top_k=5)
    assert env_hits['hits'] == []

    # Bilingual hybrid search across whitelist, library & tasks
    zh_hits = rag.search('出差发票什么时候提交财务', top_k=4)
    assert len(zh_hits['hits']) >= 1
    assert zh_hits['hits'][0]['title'] == '报销制度.md'
    assert zh_hits['hits'][0]['source_type'] == 'whitelist'

    code_hits = rag.search('trident compaction token window', top_k=4, source_type='whitelist')
    assert any(h['title'] == 'architecture.py' for h in code_hits['hits'])

    lib_hits = rag.search('状态压缩子集枚举', top_k=4, source_type='library')
    assert any('algorithms' in h['title'] or 'algorithms' in h['source_path'] for h in lib_hits['hits'])

    # Connector action rag.search & config secret redaction
    conn_res = conn.invoke('rag.search', {'query': '发票提交', 'top_k': 3}, source='relay_5g')
    assert conn_res['ok'] is True
    assert len(conn_res['data']['hits']) >= 1
    rag.update_config(embedding_base_url='https://api.example.com/v1', embedding_model='text-embed-3', embedding_api_key='sk-secret-xyz')
    cfg = rag.get_config()
    assert cfg['has_embedding_key'] is True
    assert 'embedding_api_key' not in cfg


def test_pdf_pymupdf_extraction(tmp_path: Path):
    import fitz

    data_dir = tmp_path / 'data'
    docs_dir = tmp_path / 'docs'
    docs_dir.mkdir(parents=True)
    pdf_path = docs_dir / 'handbook.pdf'
    doc = fitz.open()
    page = doc.new_page()
    page.insert_text((72, 72), 'Personal Assistant Semantic RAG Handbook\nChapter One Overview')
    doc.save(str(pdf_path))
    doc.close()

    conn = DesktopConnectorManager(data_dir=data_dir, workspace=docs_dir)
    conn.update_config(allowed_roots=[str(docs_dir)])
    rag = LocalRagIndex(data_dir=data_dir, workbench=None, connectors=conn)
    conn.set_rag_index(rag)

    st = rag.rebuild(force=True)
    assert st['doc_count'] == 1
    res = rag.search('Semantic RAG Handbook', top_k=3)
    assert len(res['hits']) == 1
    assert res['hits'][0]['title'] == 'handbook.pdf'


def test_rag_and_debug_endpoints_and_lan_guards(tmp_path: Path, monkeypatch):
    monkeypatch.setattr('server.DATA', tmp_path / 'wb_data')
    monkeypatch.setattr('mobile_gateway.TOKEN_PATH', tmp_path / 'wb_data' / 'mobile-token.txt')
    wb = Workbench(tmp_path / 'wb_data')
    wb.library = tmp_path / 'wb_lib'
    wb.library.mkdir(parents=True, exist_ok=True)
    (wb.library / 'notes.md').write_text('# 工作备忘\n周会讨论本地知识库检索准确率。\n', encoding='utf-8')
    task = wb.create('演示进行中任务', '编写单元测试并跑通检查', 'coding', 'projects', 'req_dbg_1')
    wb.event(task['id'], 'tool_start', tool='run_command', status='ok', arguments='pytest apps/cowork/', content='Running suite')

    app = make_app(service=wb, enable_embedded_services=False)
    with TestClient(app, base_url='http://127.0.0.1:9900') as client:
        r_reidx = client.post('/api/rag/reindex', json={'force': True, 'sync': True})
        assert r_reidx.status_code == 200
        assert r_reidx.json()['status']['doc_count'] >= 1

        r_search = client.post('/api/rag/search', json={'query': '知识库检索准确率', 'top_k': 4})
        assert r_search.status_code == 200
        assert len(r_search.json()['hits']) >= 1

        r_docs = client.get('/api/rag/docs')
        assert r_docs.status_code == 200
        assert len(r_docs.json()['docs']) >= 1

        r_dbg = client.get('/api/debug/stream')
        assert r_dbg.status_code == 200
        dbg = r_dbg.json()
        assert dbg['ok'] is True
        cats = {tr['category'] for tr in dbg['traces']}
        assert 'agent_tool' in cats
        assert 'rag' in cats

        r_sum = client.get('/api/desktop/summary')
        assert r_sum.status_code == 200
        assert 'rag' in r_sum.json()

    # LAN gateway keeps rag/config, rag/reindex, rag/docs blocked while allowing debug/stream & rag/search
    lan_client = TestClient(lan_app)
    hdr = {'Authorization': f'Bearer {mobile_token()}', 'Host': '192.168.1.10:9901'}
    assert lan_client.get('/api/rag/docs', headers=hdr).status_code == 403
    assert lan_client.post('/api/rag/reindex', headers=hdr, json={}).status_code == 403
    assert lan_client.post('/api/rag/config', headers=hdr, json={}).status_code == 403
