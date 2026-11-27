"""Authenticated LAN-only adapter to the loopback CowAgent workbench.
No scheduler or model runtime here. The original CowAgent port stays loopback.
"""
import hashlib
import hmac
import ipaddress
import json
import os
import secrets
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
    if not re.fullmatch(r'(health|state|tool-permissions|pair/claim|chat(?:/(?:cancel|reconcile))?|tasks(?:/[a-z0-9-]+(?:/(?:run|cancel|reconcile|file|steer|approvals(?:/[a-zA-Z0-9_-]+)?))?)?|library(?:/file)?)', path):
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


if __name__ == '__main__':
    import uvicorn
    mobile_token()
    uvicorn.run(app, host='0.0.0.0', port=9901, log_level='warning')
