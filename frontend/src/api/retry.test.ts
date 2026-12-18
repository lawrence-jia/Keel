import { afterEach, expect, it, vi } from 'vitest'
import { stream, type Stream } from './stream'
afterEach(() => vi.unstubAllGlobals())
const response = (data: string) =>
  new Response(data, { headers: { 'Content-Type': 'text/event-stream' } })
const body = { agentId: 'a', sessionId: 's', userId: 'u', question: 'q', requestId: 'r' }
it('only replays an interrupted request explicitly, with the same session and request ID', async () => {
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(response('event:meta\ndata:{"taskId":"t"}\n\n'))
    .mockResolvedValueOnce(
      response('event:meta\ndata:{"taskId":"t"}\n\nevent:finish\ndata:{"status":"SUCCESS"}\n\n'),
    )
  vi.stubGlobal('fetch', fetch)
  const states: Stream[] = []
  const ask = () => stream(body, new AbortController().signal, (s) => states.push(s))
  await ask()
  expect(fetch).toHaveBeenCalledTimes(1)
  expect(states.at(-1)).toMatchObject({ status: 'offline', taskId: 't' })
  await ask()
  expect(states.at(-1)?.status).toBe('done')
  expect(fetch.mock.calls.map(([url, init]) => [url, JSON.parse(init.body)])).toEqual([
    ['/api/keel/agent/ask', body],
    ['/api/keel/agent/ask', body],
  ])
})
it('keeps a retry available while the original call is still running', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('{"code":"A000409"}', { status: 409 })))
  const states: Stream[] = []
  await stream(body, new AbortController().signal, (s) => states.push(s), 'task')
  expect(states.at(-1)).toMatchObject({ taskId: 'task', status: 'offline' })
})
