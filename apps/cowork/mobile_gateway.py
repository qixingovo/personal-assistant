"""Authenticated LAN-only adapter to the loopback CowAgent workbench.
No scheduler or model runtime here. The original CowAgent port stays loopback.
"""
import hashlib
import hmac
import ipaddress
import json
import os
import secrets
import threading
import time
from pathlib import Path
from urllib.parse import urlparse

import requests
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, Response

ROOT = Path(__file__).resolve().parents[2]
TOKEN_PATH = ROOT / 'cowork-data' / 'mobile-token.txt'


def mobile_token():
    TOKEN_PATH.parent.mkdir(parents=True, exist_ok=True)
    if not TOKEN_PATH.exists():
        try:
            with TOKEN_PATH.open('x', encoding='ascii') as f:
                f.write(secrets.token_urlsafe(32))
        except FileExistsError:
            pass
    token = TOKEN_PATH.read_text(encoding='ascii').strip()
    if len(token) < 32:
        raise RuntimeError('Mobile connection token file is invalid')
    return token


app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)


@app.api_route('/api/{path:path}', methods=['GET', 'POST'])
async def proxy(path: str, request: Request):
    try:
        client_ip = ipaddress.ip_address(request.client.host)
        hostname = urlparse('http://' + request.headers.get('host', '')).hostname or ''
        host_ip = ipaddress.ip_address(hostname)
        if not client_ip.is_private or not host_ip.is_private:
            return JSONResponse({'error': '手机连接入口仅供本机和局域网使用'}, status_code=403)
    except ValueError:
        return JSONResponse({'error': '请使用电脑的局域网 IP 地址'}, status_code=403)
    import re
    is_pair_claim = (request.method == 'POST' and path == 'pair/claim')
    if not is_pair_claim:
        expected = 'Bearer ' + mobile_token()
        if not hmac.compare_digest(request.headers.get('authorization', '').encode(), expected.encode()):
            return JSONResponse({'error': '请检查手机设置中的电脑连接令牌'}, status_code=401)
    if not re.fullmatch(r'(health|state|tool-permissions|pair/claim|connectors/(?:status|invoke|approvals/[a-zA-Z0-9_-]+)|rag/(?:status|search)|debug/stream|cards(?:/[a-zA-Z0-9_-]+(?:/(?:event|delete))?)?|chat(?:/(?:cancel|reconcile))?|tasks(?:/[a-z0-9-]+(?:/(?:run|cancel|reconcile|file|steer|approvals(?:/[a-zA-Z0-9_-]+)?))?)?|library(?:/file)?)', path):
        return JSONResponse({'error': '手机入口不支持此路径'}, status_code=403)
    if request.headers.get('origin') or request.headers.get('sec-fetch-site') == 'cross-site':
        return JSONResponse({'error': '此入口供原生安卓客户端连接'}, status_code=403)
    length = request.headers.get('content-length', '')
    if length.isdigit() and int(length) > 524288:
        return JSONResponse({'error': '请求过大'}, status_code=413)
    body = await request.body()
    if len(body) > 524288:
        return JSONResponse({'error': '请求过大'}, status_code=413)
    # Never forward Authorization, Host or user-provided routing headers.
    # requests runs off the event loop and the target host is fixed.
    from starlette.concurrency import run_in_threadpool
    try:
        result = await run_in_threadpool(requests.request, request.method,
            'http://127.0.0.1:9900/api/' + path, params=list(request.query_params.multi_items()),
            data=body, headers={'Content-Type': 'application/json'}, timeout=35,
            allow_redirects=False)
        return Response(content=result.content, status_code=result.status_code,
                        media_type='application/json', headers={'Cache-Control': 'no-store'})
    except requests.RequestException:
        return JSONResponse({'error': '电脑工作台未连接，请先启动 9900 后端'}, status_code=502)


class LanGatewayManager:
    """In-process lifecycle manager for the LAN-only mobile gateway (port 9901)."""

    def __init__(self, data_dir: Path | None = None, port: int = 9901) -> None:
        self.data_dir = Path(data_dir) if data_dir is not None else (ROOT / 'cowork-data')
        self.config_path = self.data_dir / 'connectivity-config.json'
        self.port = int(port)
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None
        self._server = None
        self._running = False
        self._last_error = ''
        self._enabled = bool(self._read_cfg().get('lan_enabled', True))

    def _read_cfg(self) -> dict:
        if not self.config_path.is_file():
            return {}
        try:
            data = json.loads(self.config_path.read_text(encoding='utf-8'))
            return data if isinstance(data, dict) else {}
        except Exception:
            return {}

    def _write_enabled(self, enabled: bool) -> None:
        self.config_path.parent.mkdir(parents=True, exist_ok=True)
        cur = self._read_cfg()
        cur['lan_enabled'] = bool(enabled)
        tmp = self.config_path.with_suffix('.tmp')
        tmp.write_text(json.dumps(cur, ensure_ascii=False, indent=2), encoding='utf-8')
        os.replace(tmp, self.config_path)

    def start(self) -> None:
        with self._lock:
            if not self._enabled:
                return
            if self._thread and self._thread.is_alive():
                return
            mobile_token()
            import uvicorn

            cfg = uvicorn.Config(app, host='0.0.0.0', port=self.port, log_level='warning', access_log=False)
            srv = uvicorn.Server(cfg)
            self._server = srv
            self._last_error = ''

            def _serve() -> None:
                try:
                    srv.run()
                except BaseException as exc:
                    with self._lock:
                        self._last_error = f'局域网网关启动失败：{str(exc)[:140]}'
                        self._running = False
                finally:
                    with self._lock:
                        if self._server is srv:
                            self._running = False

            th = threading.Thread(target=_serve, name='pa-lan-gateway', daemon=True)
            self._thread = th
            th.start()

        deadline = time.monotonic() + 1.5
        while time.monotonic() < deadline:
            if getattr(srv, 'started', False):
                with self._lock:
                    self._running = True
                    self._last_error = ''
                return
            if not th.is_alive():
                with self._lock:
                    if not self._last_error:
                        self._last_error = f'端口 {self.port} 已被占用或无法监听'
                return
            time.sleep(0.05)

    def stop(self) -> None:
        with self._lock:
            srv = self._server
            th = self._thread
        if srv is not None:
            srv.should_exit = True
        if th is not None and th.is_alive():
            th.join(timeout=2.5)
        with self._lock:
            self._server = None
            self._thread = None
            self._running = False

    def set_enabled(self, enabled: bool) -> dict:
        self._write_enabled(enabled)
        with self._lock:
            self._enabled = bool(enabled)
            self._last_error = ''
        if enabled:
            self.start()
        else:
            self.stop()
        return self.status_view()

    def status_view(self, addresses: list[str] | None = None) -> dict:
        with self._lock:
            alive = bool(self._thread and self._thread.is_alive() and getattr(self._server, 'started', False))
            self._running = alive
            return {
                'enabled': self._enabled,
                'running': alive,
                'port': self.port,
                'addresses': list(addresses or []),
                'last_error': self._last_error,
            }


if __name__ == '__main__':
    import uvicorn
    mobile_token()
    uvicorn.run(app, host='0.0.0.0', port=9901, log_level='warning')
