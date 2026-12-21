import { expect, it } from 'vitest'
import { frames, reduce, initial } from './stream'
it('keeps split UTF-8 and multi-line data across arbitrary packet boundaries', async () => {
  const bytes = new TextEncoder().encode(
    'event: message\r\ndata: 你\r\ndata: 好\r\n\r\nevent:finish\ndata:{}\n\n',
  )
  for (const size of [1, 5, 100]) {
    const out: string[] = []
    await frames(
      new ReadableStream({
        start(c) {
          for (let i = 0; i < bytes.length; i += size) c.enqueue(bytes.slice(i, i + size))
          c.close()
        },
      }),
      (name, data) => {
        out.push(name + data)
        return true
      },
    )
    expect(out).toEqual(['message你\n好', 'finish{}'])
  }
})
const start = () => reduce(initial(), 'meta', { taskId: 'run' })
it('exposes a cancellable ID while queued and keeps meta-only replays working', () => {
  const accepted = reduce(initial(), 'accepted', { runId: 'run' })
  expect(accepted).toMatchObject({ taskId: 'run', stage: 'queued', status: 'running' })
  expect(accepted.traceId).toBeUndefined()
  const cancelled = reduce(accepted, 'cancel', { taskId: 'run' })
  expect(cancelled.status).toBe('cancel')
  const meta = { runId: 'run', traceId: 'trace' }
  expect(reduce(cancelled, 'meta', meta)).toBe(cancelled)
  const running = reduce(accepted, 'meta', meta)
  expect(running).toMatchObject({ taskId: 'run', traceId: 'trace', stage: 'starting' })
  expect(reduce(initial(), 'meta', meta)).toEqual(running)
  expect(reduce(running, 'accepted', { runId: 'run' })).toBe(running)
})
it('ignores duplicate deltas and events for a different run', () => {
  const state = reduce(start(), 'message', { delta: '答', sequence: 1 })
  expect(reduce(state, 'message', { delta: '复', sequence: 1 })).toBe(state)
  expect(reduce(state, 'cancel', { taskId: 'other' })).toBe(state)
  expect(reduce(state, 'finish', { status: 'SUCCESS' })).toMatchObject({
    status: 'done',
    text: '答',
  })
})
it('accepts only successful finishes and preserves failure details', () => {
  expect(reduce(start(), 'finish', { status: 'FAILED' }).status).toBe('error')
  expect(reduce(start(), 'error', { runId: 'run', error: '超时' })).toMatchObject({
    status: 'error',
    error: '超时',
  })
})
it('ignores late messages after cancellation', () => {
  const cancelled = reduce(start(), 'cancel', {})
  expect(reduce(cancelled, 'message', { delta: 'late' })).toBe(cancelled)
})
it('keeps previews separate from the committed answer and discards abandoned drafts', () => {
  const first = reduce(start(), 'preview', { sequence: 1, delta: '草' })
  expect(reduce(first, 'preview', { sequence: 1, delta: '重复' })).toBe(first)
  const draft = reduce(first, 'preview', { sequence: 2, delta: '稿' })
  expect(draft).toMatchObject({ preview: '草稿', text: '', status: 'running' })
  for (const name of ['cancel', 'error', 'progress']) {
    expect(reduce(draft, name, {}).preview).toBeUndefined()
  }
  const answer = reduce(draft, 'message', { sequence: 1, delta: '定稿' })
  expect(answer.preview).toBeUndefined()
  expect(reduce(answer, 'finish', { status: 'SUCCESS' })).toMatchObject({
    text: '定稿',
    status: 'done',
  })
})
