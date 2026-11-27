"""Firecrawl web search & scrape client (/v2/search, /v2/scrape) for PC Cowork workbench."""

from __future__ import annotations

from dataclasses import dataclass
import ipaddress
import json
import os
from pathlib import Path
import re
from typing import Any, Callable
from urllib.parse import urlparse

import requests

DEFAULT_FIRECRAWL_BASE_URL = 'https://api.firecrawl.dev'
MAX_MARKDOWN_CHARS = 16_000


@dataclass
class FirecrawlConfig:
    base_url: str = DEFAULT_FIRECRAWL_BASE_URL
    api_key: str = ''
    timeout_seconds: int = 40


def _config_path(data_dir: Path) -> Path:
    return data_dir / 'firecrawl-config.json'


def _normalize_base_url(raw: str) -> str:
    clean = (raw or DEFAULT_FIRECRAWL_BASE_URL).strip().rstrip('/')
    if not clean:
        clean = DEFAULT_FIRECRAWL_BASE_URL
    parsed = urlparse(clean)
    if parsed.scheme not in ('http', 'https') or not parsed.netloc:
        raise ValueError(f'Firecrawl API 地址格式错误: {raw}')
    if parsed.username or parsed.password:
        raise ValueError('Firecrawl API 地址不允许包含内嵌用户名或密码')
    path = re.sub(r'(?:(?:/v[12])?/(?:search|scrape)|/v[12])$', '', parsed.path.rstrip('/'), flags=re.IGNORECASE)
    return f'{parsed.scheme}://{parsed.netloc}{path}'


def load_firecrawl_config(data_dir: Path | None = None) -> FirecrawlConfig:
    env_base = (os.environ.get('FIRECRAWL_BASE_URL') or '').strip()
    env_key = (os.environ.get('FIRECRAWL_API_KEY') or '').strip()
    saved_base = DEFAULT_FIRECRAWL_BASE_URL
    saved_key = ''
    if data_dir is not None:
        cfg_file = _config_path(data_dir)
        if cfg_file.is_file():
            try:
                data = json.loads(cfg_file.read_text(encoding='utf-8'))
                if isinstance(data, dict):
                    if data.get('base_url'):
                        saved_base = _normalize_base_url(str(data['base_url']))
                    if data.get('api_key'):
                        saved_key = str(data['api_key']).strip()
            except Exception:
                pass
    final_base = _normalize_base_url(env_base or saved_base)
    final_key = env_key or saved_key
    return FirecrawlConfig(base_url=final_base, api_key=final_key)


def save_firecrawl_config(
    data_dir: Path,
    base_url: str | None = None,
    api_key: str | None = None,
    clear_key: bool = False,
) -> dict[str, Any]:
    data_dir.mkdir(parents=True, exist_ok=True)
    current = load_firecrawl_config(data_dir)
    next_base = _normalize_base_url(base_url) if base_url is not None else current.base_url
    if clear_key:
        next_key = ''
    elif api_key is not None and api_key.strip():
        next_key = re.sub(r'^bearer\s+', '', api_key.strip(), flags=re.IGNORECASE).strip()
    else:
        next_key = current.api_key
    payload = {'base_url': next_base, 'api_key': next_key}
    tmp = _config_path(data_dir).with_suffix('.tmp')
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding='utf-8')
    os.replace(tmp, _config_path(data_dir))
    return view_firecrawl_config(data_dir)


def view_firecrawl_config(data_dir: Path) -> dict[str, Any]:
    cfg = load_firecrawl_config(data_dir)
    return {
        'base_url': cfg.base_url,
        'has_key': bool(cfg.api_key),
    }


def _is_private_host(host: str) -> bool:
    clean = (host or '').lower().strip('[]')
    if not clean:
        return True
    if clean in ('localhost', '::1') or clean.endswith('.local') or clean.endswith('.internal'):
        return True
    try:
        ip = ipaddress.ip_address(clean)
        return ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_reserved or ip.is_multicast
    except ValueError:
        return False


def validate_public_web_url(raw: str) -> str:
    clean = re.sub(r'[.,;)\]]+$', '', (raw or '').strip())
    if not clean or len(clean) > 8192:
        raise ValueError('网页链接长度无效')
    parsed = urlparse(clean)
    if parsed.scheme not in ('http', 'https') or not parsed.netloc:
        raise ValueError('仅支持有效的 HTTP/HTTPS 网页链接')
    if parsed.username or parsed.password:
        raise ValueError('不允许包含认证凭据的网页链接')
    if _is_private_host(parsed.hostname or ''):
        raise ValueError('出于安全限制，不允许抓取本机或内网地址')
    return clean


def _post_firecrawl(
    path: str,
    payload: dict[str, Any],
    cfg: FirecrawlConfig,
    http_post: Callable[..., Any] = requests.post,
) -> dict[str, Any]:
    parsed = urlparse(cfg.base_url)
    is_official = (parsed.hostname or '').lower() == 'api.firecrawl.dev'
    if is_official and not cfg.api_key:
        raise RuntimeError('未配置 Firecrawl API Key：请在「工具权限与搜索」中配置 API Key 或填写自建 Firecrawl 地址。')
    headers = {'Content-Type': 'application/json', 'Accept': 'application/json'}
    if cfg.api_key:
        headers['Authorization'] = f'Bearer {cfg.api_key}'
    resp = http_post(
        f'{cfg.base_url}{path}',
        json=payload,
        headers=headers,
        timeout=cfg.timeout_seconds,
    )
    data = resp.json() if getattr(resp, 'content', None) else {}
    if not getattr(resp, 'ok', False) or (isinstance(data, dict) and data.get('success') is False):
        code = getattr(resp, 'status_code', 500)
        if code in (401, 403):
            raise RuntimeError('Firecrawl 鉴权失败，请检查 Firecrawl API Key。')
        if code == 402:
            raise RuntimeError('Firecrawl 额度不足（HTTP 402）。')
        if code == 429:
            raise RuntimeError('Firecrawl 请求过于频繁（HTTP 429），请稍后重试。')
        detail = data.get('error') or data.get('message') or f'HTTP {code}'
        raise RuntimeError(f'Firecrawl 请求失败：{detail}')
    if not isinstance(data, dict):
        raise RuntimeError('Firecrawl 返回格式无法解析')
    return data


def _extract_search_items(raw_data: Any) -> list[dict[str, Any]]:
    if isinstance(raw_data, list):
        return [x for x in raw_data if isinstance(x, dict)]
    if isinstance(raw_data, dict):
        out: list[dict[str, Any]] = []
        for key in ('web', 'news', 'results'):
            arr = raw_data.get(key)
            if isinstance(arr, list):
                out.extend(x for x in arr if isinstance(x, dict))
        return out
    return []


def firecrawl_search(
    query: str,
    *,
    limit: int = 6,
    scrape_markdown: bool = False,
    tbs: str = '',
    max_age: int | None = None,
    config: FirecrawlConfig | None = None,
    data_dir: Path | None = None,
    http_post: Callable[..., Any] = requests.post,
) -> dict[str, Any]:
    clean_query = re.sub(r'[\r\n]+', ' ', query or '').strip()[:256]
    if not clean_query:
        raise ValueError('搜索关键词不能为空')
    cfg = config or load_firecrawl_config(data_dir)
    clamped_limit = max(1, min(10, int(limit)))
    payload: dict[str, Any] = {
        'query': clean_query,
        'limit': clamped_limit,
        'sources': ['web'],
        'timeout': 35_000,
    }
    if tbs.strip():
        payload['tbs'] = tbs.strip()
    if scrape_markdown:
        scrape_opts: dict[str, Any] = {'formats': ['markdown'], 'onlyMainContent': True}
        if max_age is not None:
            scrape_opts['maxAge'] = int(max_age)
        payload['scrapeOptions'] = scrape_opts

    root = _post_firecrawl('/v2/search', payload, cfg, http_post=http_post)
    items = _extract_search_items(root.get('data'))
    results: list[dict[str, Any]] = []
    for item in items[:clamped_limit]:
        meta = item.get('metadata') if isinstance(item.get('metadata'), dict) else {}
        url = str(item.get('url') or meta.get('sourceURL') or '').strip()
        title = str(item.get('title') or meta.get('title') or url or '无标题网页').strip()
        highlights = [str(h).strip() for h in (item.get('highlights') or []) if str(h).strip()][:5]
        snippet = str(
            item.get('description') or item.get('snippet') or (highlights[0] if highlights else '') or meta.get('description') or ''
        ).strip()
        md = str(item.get('markdown') or '').strip()[:MAX_MARKDOWN_CHARS]
        entry: dict[str, Any] = {
            'title': title[:160],
            'url': url,
            'snippet': snippet[:600],
            'highlights': highlights,
        }
        if md:
            entry['markdown'] = md
        results.append(entry)

    lines = [f'Firecrawl 检索关键词：{clean_query}']
    if not results:
        lines.append('未检索到相关公开网页结果。')
    else:
        for idx, r in enumerate(results, 1):
            lines.append(f"\n[{idx}] {r['title']}")
            if r['url']:
                lines.append(f"URL: {r['url']}")
            if r['highlights']:
                lines.append('Highlights: ' + ' | '.join(r['highlights'][:2]))
            elif r['snippet']:
                lines.append(f"摘要: {r['snippet']}")
            if r.get('markdown'):
                lines.append('正文摘录：\n' + r['markdown'][:3200])
    return {'query': clean_query, 'results': results, 'text': '\n'.join(lines).strip()}


def firecrawl_scrape(
    url: str,
    *,
    only_main_content: bool = True,
    max_age: int | None = 0,
    config: FirecrawlConfig | None = None,
    data_dir: Path | None = None,
    http_post: Callable[..., Any] = requests.post,
) -> dict[str, Any]:
    clean_url = validate_public_web_url(url)
    cfg = config or load_firecrawl_config(data_dir)
    payload: dict[str, Any] = {
        'url': clean_url,
        'formats': ['markdown'],
        'onlyMainContent': bool(only_main_content),
        'timeout': 35_000,
    }
    if max_age is not None:
        payload['maxAge'] = int(max_age)
    root = _post_firecrawl(
        '/v2/scrape',
        payload,
        cfg,
        http_post=http_post,
    )
    data = root.get('data') if isinstance(root.get('data'), dict) else root
    meta = data.get('metadata') if isinstance(data.get('metadata'), dict) else {}
    markdown = str(data.get('markdown') or '').strip()[:MAX_MARKDOWN_CHARS]
    if not markdown:
        raise RuntimeError(f'未能从该网页提取到可读正文内容：{clean_url}')
    title = str(meta.get('title') or data.get('title') or clean_url).strip()[:160]
    return {
        'url': clean_url,
        'title': title,
        'markdown': markdown,
        'text': f'网页标题：{title}\n来源 URL：{clean_url}\n\n{markdown}',
    }
