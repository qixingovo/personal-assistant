import { z } from 'zod'
import type { ToolRegistry } from './registry.js'

export interface FirecrawlConfig {
  baseUrl?: string
  apiKey?: string
  timeoutMs?: number
  fetchImpl?: typeof fetch
}

export interface FirecrawlSearchOptions {
  limit?: number
  sources?: string[]
  tbs?: string
  scrapeMarkdown?: boolean
}

export interface FirecrawlSourceItem {
  title: string
  url: string
  snippet: string
  highlights: string[]
  markdown?: string
}

export interface FirecrawlSearchResult {
  query: string
  results: FirecrawlSourceItem[]
  sources: Array<{ title: string; url: string; snippet: string }>
  creditsUsed?: number
}

export interface FirecrawlScrapeResult {
  url: string
  title: string
  description: string
  markdown: string
}

const DEFAULT_FIRECRAWL_BASE_URL = 'https://api.firecrawl.dev'
const DEFAULT_TIMEOUT_MS = 25_000
const MAX_MARKDOWN_CHARS = 16_000

function isPrivateOrLocalHost(rawHost: string): boolean {
  const host = rawHost.toLowerCase().replace(/^\[|\]$/g, '')
  if (!host) return true
  if (
    host === 'localhost' ||
    host === '::1' ||
    host.startsWith('::ffff:127.') ||
    host.endsWith('.local') ||
    host.endsWith('.internal')
  ) {
    return true
  }
  const parts = host.split('.')
  if (parts.length !== 4) return false
  const nums = parts.map((p) => (/^\d+$/.test(p) ? Number(p) : -1))
  if (nums.some((n) => n < 0 || n > 255)) return false
  const [a, b] = nums as [number, number, number, number]
  return (
    a === 0 ||
    a === 10 ||
    a === 127 ||
    (a === 169 && b === 254) ||
    (a === 172 && b >= 16 && b <= 31) ||
    (a === 192 && b === 168)
  )
}

/** 校验公开 HTTP/HTTPS URL，拦截内网、回环与带内嵌凭据的 SSRF 目标。 */
export function validatePublicWebUrl(raw: string): string {
  const clean = raw.trim().replace(/[.,;)\]]+$/, '')
  if (!clean || clean.length > 8192) {
    throw new Error('网页链接长度无效')
  }
  let parsed: URL
  try {
    parsed = new URL(clean)
  } catch {
    throw new Error('无效的 HTTP/HTTPS 网页链接')
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new Error('仅支持 HTTP/HTTPS 网页链接')
  }
  if (parsed.username || parsed.password) {
    throw new Error('不允许包含认证凭据的网页链接')
  }
  if (isPrivateOrLocalHost(parsed.hostname)) {
    throw new Error('出于安全限制，不允许访问本机或内网地址')
  }
  return parsed.toString()
}

function resolveFirecrawlConfig(config?: FirecrawlConfig): {
  baseUrl: string
  apiKey: string
  timeoutMs: number
  fetchImpl: typeof fetch
  isOfficialCloud: boolean
} {
  const rawBase = (
    config?.baseUrl ??
    process.env.FIRECRAWL_BASE_URL ??
    DEFAULT_FIRECRAWL_BASE_URL
  )
    .trim()
    .replace(/\/+$/, '')
  if (!rawBase) {
    throw new Error('Firecrawl API 地址不能为空')
  }
  let parsed: URL
  try {
    parsed = new URL(rawBase)
  } catch {
    throw new Error(`Firecrawl API 地址格式错误：${rawBase}`)
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new Error('Firecrawl API 地址仅支持 HTTP/HTTPS')
  }
  const apiKey = (config?.apiKey ?? process.env.FIRECRAWL_API_KEY ?? '').trim()
  const isOfficialCloud = parsed.hostname.toLowerCase() === 'api.firecrawl.dev'
  if (isOfficialCloud && !apiKey) {
    throw new Error('未配置 Firecrawl API Key：请先设置 FIRECRAWL_API_KEY 或改用自建 Firecrawl 地址。')
  }
  return {
    baseUrl: `${parsed.origin}${parsed.pathname}`.replace(/\/+$/, ''),
    apiKey,
    timeoutMs: config?.timeoutMs ?? DEFAULT_TIMEOUT_MS,
    fetchImpl: config?.fetchImpl ?? fetch,
    isOfficialCloud,
  }
}

async function postFirecrawlJson(
  path: string,
  payload: Record<string, unknown>,
  cfg: ReturnType<typeof resolveFirecrawlConfig>,
): Promise<Record<string, unknown>> {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), cfg.timeoutMs)
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    Accept: 'application/json',
  }
  if (cfg.apiKey) {
    headers.Authorization = `Bearer ${cfg.apiKey}`
  }
  try {
    const resp = await cfg.fetchImpl(`${cfg.baseUrl}${path}`, {
      method: 'POST',
      headers,
      body: JSON.stringify(payload),
      signal: controller.signal,
    })
    const text = await resp.text()
    let data: Record<string, unknown> = {}
    try {
      data = text ? (JSON.parse(text) as Record<string, unknown>) : {}
    } catch {
      if (!resp.ok) {
        throw new Error(`Firecrawl 请求失败（HTTP ${resp.status}）`)
      }
      throw new Error('Firecrawl 返回格式无法解析')
    }
    if (!resp.ok || data.success === false) {
      const detail = typeof data.error === 'string' ? data.error : typeof data.message === 'string' ? data.message : ''
      if (resp.status === 401 || resp.status === 403) {
        throw new Error('Firecrawl 鉴权失败，请检查 FIRECRAWL_API_KEY。')
      }
      if (resp.status === 402) {
        throw new Error('Firecrawl 额度不足（HTTP 402）。')
      }
      if (resp.status === 429) {
        throw new Error('Firecrawl 请求过于频繁（HTTP 429），请稍后重试。')
      }
      throw new Error(detail ? `Firecrawl 请求失败：${detail}` : `Firecrawl 请求失败（HTTP ${resp.status}）`)
    }
    return data
  } finally {
    clearTimeout(timer)
  }
}

function normalizeSearchItems(rawData: unknown): Array<Record<string, unknown>> {
  if (Array.isArray(rawData)) {
    return rawData.filter((x): x is Record<string, unknown> => Boolean(x) && typeof x === 'object')
  }
  if (rawData && typeof rawData === 'object') {
    const obj = rawData as Record<string, unknown>
    const out: Array<Record<string, unknown>> = []
    for (const key of ['web', 'news', 'results']) {
      const arr = obj[key]
      if (Array.isArray(arr)) {
        for (const item of arr) {
          if (item && typeof item === 'object') {
            out.push(item as Record<string, unknown>)
          }
        }
      }
    }
    return out
  }
  return []
}

/** 调用 Firecrawl `/v2/search` 执行实时网页检索（默认返回摘要与 highlights，不抓全页 Markdown）。 */
export async function firecrawlSearch(
  query: string,
  options?: FirecrawlSearchOptions,
  config?: FirecrawlConfig,
): Promise<FirecrawlSearchResult> {
  const cleanQuery = query.replace(/[\r\n]+/g, ' ').trim().slice(0, 256)
  if (!cleanQuery) {
    throw new Error('搜索关键词不能为空')
  }
  const cfg = resolveFirecrawlConfig(config)
  const limit = Math.max(1, Math.min(10, Math.floor(options?.limit ?? 6)))
  const payload: Record<string, unknown> = {
    query: cleanQuery,
    limit,
    sources: options?.sources?.length ? options.sources : ['web'],
    highlights: true,
  }
  if (options?.tbs) {
    payload.tbs = options.tbs
  }
  if (options?.scrapeMarkdown === true) {
    payload.scrapeOptions = {
      formats: [{ type: 'markdown' }],
      onlyMainContent: true,
    }
  }

  const root = await postFirecrawlJson('/v2/search', payload, cfg)
  const rawItems = normalizeSearchItems(root.data)
  const results: FirecrawlSourceItem[] = []
  const sources: Array<{ title: string; url: string; snippet: string }> = []

  for (const item of rawItems.slice(0, limit)) {
    const meta = (item.metadata && typeof item.metadata === 'object'
      ? (item.metadata as Record<string, unknown>)
      : {}) as Record<string, unknown>
    const url = String(item.url ?? meta.sourceURL ?? '').trim()
    const title = String(item.title ?? meta.title ?? (url || '无标题网页')).trim()
    const highlights = Array.isArray(item.highlights)
      ? item.highlights.map((h) => String(h).trim()).filter(Boolean)
      : []
    const snippet = String(
      item.description ?? item.snippet ?? highlights[0] ?? meta.description ?? '',
    ).trim()
    const markdown =
      typeof item.markdown === 'string' && item.markdown.trim()
        ? item.markdown.trim().slice(0, MAX_MARKDOWN_CHARS)
        : undefined
    results.push({
      title: title.slice(0, 160),
      url,
      snippet: snippet.slice(0, 600),
      highlights: highlights.slice(0, 5),
      ...(markdown !== undefined ? { markdown } : {}),
    })
    if (url) {
      sources.push({
        title: title.slice(0, 120),
        url,
        snippet: (highlights[0] ?? snippet).slice(0, 220),
      })
    }
  }

  const creditsUsed = typeof root.creditsUsed === 'number' ? root.creditsUsed : undefined
  return { query: cleanQuery, results, sources, ...(creditsUsed !== undefined ? { creditsUsed } : {}) }
}

/** 调用 Firecrawl `/v2/scrape` 提取指定公开网页的正文 Markdown。 */
export async function firecrawlScrape(
  url: string,
  options?: { onlyMainContent?: boolean },
  config?: FirecrawlConfig,
): Promise<FirecrawlScrapeResult> {
  const cleanUrl = validatePublicWebUrl(url)
  const cfg = resolveFirecrawlConfig(config)
  const root = await postFirecrawlJson(
    '/v2/scrape',
    {
      url: cleanUrl,
      formats: ['markdown'],
      onlyMainContent: options?.onlyMainContent ?? true,
    },
    cfg,
  )
  const data = (root.data && typeof root.data === 'object' ? root.data : root) as Record<string, unknown>
  const meta = (data.metadata && typeof data.metadata === 'object'
    ? data.metadata
    : {}) as Record<string, unknown>
  const markdown = String(data.markdown ?? '').trim().slice(0, MAX_MARKDOWN_CHARS)
  if (!markdown) {
    throw new Error(`未能从该网页提取到可读正文内容：${cleanUrl}`)
  }
  const title = String(meta.title ?? data.title ?? cleanUrl).trim()
  const description = String(meta.description ?? '').trim()
  return {
    url: cleanUrl,
    title: title.slice(0, 160),
    description: description.slice(0, 400),
    markdown,
  }
}

/** 向 ToolRegistry 注册 `web.search` 与 `web.scrape` 只读 Firecrawl 工具。 */
export function registerFirecrawlTools(registry: ToolRegistry, config?: FirecrawlConfig): void {
  const searchSchema = z.object({
    query: z.string().min(1),
    limit: z.number().int().min(1).max(10).optional(),
    tbs: z.string().optional(),
    scrapeMarkdown: z.boolean().optional(),
  })

  const scrapeSchema = z.object({
    url: z.string().min(1),
    onlyMainContent: z.boolean().optional(),
  })

  registry.register({
    entry: {
      id: 'web.search',
      name: 'web.search',
      description: '使用 Firecrawl (/v2/search) 搜索实时公开网页并返回摘要、Highlights 与来源 URL。',
      riskLevel: 'low',
      inputSchema: {
        type: 'object',
        properties: {
          query: { type: 'string', description: '搜索关键词' },
          limit: { type: 'integer', description: '返回条数 1-10，默认 6' },
          tbs: { type: 'string', description: '可选时间筛选如 qdr:w' },
          scrapeMarkdown: { type: 'boolean', description: '是否同时抓取每条结果正文 Markdown' },
        },
        required: ['query'],
      },
      timeoutMs: config?.timeoutMs ?? DEFAULT_TIMEOUT_MS,
    },
    argsSchema: searchSchema,
    handler: async (args) => {
      const parsed = args as z.infer<typeof searchSchema>
      return firecrawlSearch(
        parsed.query,
        {
          limit: parsed.limit,
          tbs: parsed.tbs,
          scrapeMarkdown: parsed.scrapeMarkdown,
        },
        config,
      )
    },
  })

  registry.register({
    entry: {
      id: 'web.scrape',
      name: 'web.scrape',
      description: '使用 Firecrawl (/v2/scrape) 抓取指定公开网页并提取干净的 Markdown 正文。',
      riskLevel: 'low',
      inputSchema: {
        type: 'object',
        properties: {
          url: { type: 'string', description: '公开网页 HTTP/HTTPS URL' },
          onlyMainContent: { type: 'boolean', description: '是否仅提取主体正文，默认 true' },
        },
        required: ['url'],
      },
      timeoutMs: config?.timeoutMs ?? 30_000,
    },
    argsSchema: scrapeSchema,
    handler: async (args) => {
      const parsed = args as z.infer<typeof scrapeSchema>
      return firecrawlScrape(
        parsed.url,
        { onlyMainContent: parsed.onlyMainContent },
        config,
      )
    },
  })
}
