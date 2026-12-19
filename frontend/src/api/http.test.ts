import { afterEach, expect, it, vi } from 'vitest'
import { api, cache, identify, parse } from './http'

afterEach(() => {
  identify('')
  vi.unstubAllGlobals()
})

it('discards the previous console session, including delayed responses', async () => {
  identify('Bearer first')
  cache.setQueryData(['/admin/registry'], { agents: [] })
  const fetch = vi.fn().mockResolvedValue(Response.json({ code: '0', data: [] }))
  vi.stubGlobal('fetch', fetch)
  const previous = api('/admin/registry')
  identify('')
  expect(cache.getQueryData(['/admin/registry'])).toBeUndefined()
  await expect(previous).rejects.toMatchObject({ name: 'AbortError' })
  expect(fetch.mock.calls[0][1].signal.aborted).toBe(true)
  await api('/health')
  expect(fetch.mock.calls[1][1].headers).not.toHaveProperty('Authorization')
})

it('distinguishes forbidden operations from expired credentials', async () => {
  const dispatchEvent = vi.fn()
  vi.stubGlobal('window', { dispatchEvent })
  await expect(parse(Response.json({ code: 'A000403' }, { status: 403 }))).rejects.toMatchObject({
    status: 403,
  })
  expect(dispatchEvent).not.toHaveBeenCalled()
  await expect(parse(Response.json({ code: 'A000401' }, { status: 401 }))).rejects.toMatchObject({
    status: 401,
  })
  expect(dispatchEvent.mock.calls[0][0].type).toBe('expired')
})

it('blocks incompatible registries before rendering even when the agent list is empty', async () => {
  const data = { agents: [], auditLogs: [], recentSessions: [], mcpProviders: [] }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ code: '0', data })))
  await expect(api('/admin/registry')).rejects.toThrow('接口不匹配')
})

it('accepts a registration with no remote hooks', async () => {
  const data = {
    agents: [
      { agentId: 'a', departmentId: 'one', hookAddress: null, createdAt: '2026-12-19T00:00:00Z' },
    ],
    auditLogs: [],
    recentSessions: [],
  }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ code: '0', data })))
  await expect(api('/admin/registry')).resolves.toEqual(data)
})
