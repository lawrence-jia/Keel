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
it('ignores duplicate deltas and events for a different run', () => {
  const state = reduce(start(), 'message', { delta: '答', sequence: 1 })
  expect(reduce(state, 'message', { delta: '复', sequence: 1 })).toBe(state)
  expect(reduce(state, 'cancel', { taskId: 'other' })).toBe(state)
  expect(reduce(state, 'finish', { status: 'SUCCESS' })).toMatchObject({ status: 'done', text: '答' })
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
