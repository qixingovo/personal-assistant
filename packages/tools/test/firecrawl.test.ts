import { describe, expect, it } from 'vitest'
import { PA_ERROR_CODES } from '@pa/contract'
import {
  ToolInvoker,
  ToolRegistry,
  firecrawlScrape,
  firecrawlSearch,
  registerFirecrawlTools,
  validatePublicWebUrl,
} from '../src/index.js'

describe('Firecrawl web search & scrape', () => {
  it('validates public URLs and rejects SSRF loopback/private targets', () => {
    expect(validatePublicWebUrl('https://docs.firecrawl.dev/features/search')).toBe(
      'https://docs.firecrawl.dev/features/search',
    )
    expect(() => validatePublicWebUrl('http://127.0.0.1:8080/secret')).toThrow()
    expect(() => validatePublicWebUrl('http://192.168.1.1/admin')).toThrow()
    expect(() => validatePublicWebUrl('https://user:pass@example.com/a')).toThrow()
    expect(() => validatePublicWebUrl('file:///etc/passwd')).toThrow()
  })

  it('requires API key for official cloud endpoint but allows keyless self-hosted baseUrl', async () => {
    await expect(
      firecrawlSearch('latest rust release', {}, { baseUrl: 'https://api.firecrawl.dev', apiKey: '' }),
    ).rejects.toThrow(/Firecrawl API Key/)

    let capturedAuth: string | undefined
    let capturedBody: Record<string, unknown> | undefined
    const selfHostedFetch: typeof fetch = async (_url, init) => {
      capturedAuth = (init?.headers as Record<string, string>)?.Authorization
      capturedBody = JSON.parse(String(init?.body ?? '{}')) as Record<string, unknown>
      return new Response(
        JSON.stringify({
          success: true,
          data: [
            {
              url: 'https://example.org/news',
              title: 'Self-hosted result',
              description: 'Snippet from array payload',
              highlights: ['Important point'],
            },
          ],
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )
    }

    const res = await firecrawlSearch(
      'ai agents',
      { limit: 3 },
      { baseUrl: 'https://fc.example.internal:3002', fetchImpl: selfHostedFetch },
    )
    expect(capturedAuth).toBeUndefined()
    expect(capturedBody?.scrapeOptions).toBeUndefined()
    expect(res.results).toHaveLength(1)
    expect(res.results[0]).toMatchObject({
      title: 'Self-hosted result',
      url: 'https://example.org/news',
      highlights: ['Important point'],
    })
  })

  it('parses Firecrawl v2 data.web search and /v2/scrape markdown via ToolInvoker', async () => {
    const fakeFetch: typeof fetch = async (url) => {
      const u = String(url)
      if (u.endsWith('/v2/search')) {
        return new Response(
          JSON.stringify({
            success: true,
            creditsUsed: 1,
            data: {
              web: [
                {
                  url: 'https://example.com/guide',
                  title: 'Firecrawl Guide',
                  description: 'Guide summary',
                  highlights: ['Search & scrape in one API'],
                },
              ],
            },
          }),
          { status: 200 },
        )
      }
      if (u.endsWith('/v2/scrape')) {
        return new Response(
          JSON.stringify({
            success: true,
            data: {
              markdown: '# Firecrawl Guide\n\nClean markdown body.',
              metadata: { title: 'Firecrawl Guide', description: 'Docs page' },
            },
          }),
          { status: 200 },
        )
      }
      return new Response('not found', { status: 404 })
    }

    const registry = new ToolRegistry()
    registerFirecrawlTools(registry, { apiKey: 'fc-test-key', fetchImpl: fakeFetch })
    const invoker = new ToolInvoker(registry)

    const sRes = await invoker.invoke({
      invocationId: 'fc-1',
      capabilityId: 'web.search',
      args: { query: 'firecrawl v2' },
    })
    expect(sRes.status).toBe('ok')
    expect((sRes.result as { sources: Array<{ url: string }> }).sources[0]!.url).toBe(
      'https://example.com/guide',
    )

    const pRes = await invoker.invoke({
      invocationId: 'fc-2',
      capabilityId: 'web.scrape',
      args: { url: 'https://example.com/guide' },
    })
    expect(pRes.status).toBe('ok')
    expect((pRes.result as { markdown: string }).markdown).toContain('Clean markdown body.')

    const ssrfRes = await invoker.invoke({
      invocationId: 'fc-3',
      capabilityId: 'web.scrape',
      args: { url: 'http://10.0.0.1/secret' },
    })
    expect(ssrfRes.status).toBe('error')
    expect(ssrfRes.errorCode).toBe(PA_ERROR_CODES.tool.invocationFailed)
  })
})
