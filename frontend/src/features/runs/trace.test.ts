import { it, expect } from 'vitest'
import { interval, traceSummary, type Trace } from './trace'

function event(kind: string, elapsed_ms: number, duration_ms?: number): Trace {
  return { kind, elapsed_ms, duration_ms, sequence: 1, step: 0 }
}

it('measures overlapping spans on the same clock without adding their durations', () => {
  const model = event('MODEL_FINISHED', 80, 60)
  const all = [model, event('TOOL_FINISHED', 90, 35), event('RUN_SUCCESS', 100)]
  const result = traceSummary(all)
  expect(result.total).toBe(100)
  expect(result.longest).toBe(model)
  expect(interval(model, result.elapsed)).toEqual({ left: '20%', width: '60%' })
})

it('shows elapsed offsets but does not guess a duration before the final batch', () => {
  const result = traceSummary([event('RUN_STARTED', 0), event('MODEL_STARTED', 18)])
  expect(result.total).toBeUndefined()
  expect(result.end).toBeUndefined()
  expect(result.longest).toBeUndefined()
  expect(interval(event('TOOL_FINISHED', 6, 0), result.elapsed)?.width).toBe('0%')
})

it('does not put a timeout with a missing clock at the beginning of the chart', () => {
  const end = event('RUN_TIMEOUT', 0)
  const data = traceSummary([event('MODEL_STARTED', 30), end])
  expect(data.end).toBe(end)
  expect(data.total).toBeUndefined()
  expect(data.elapsed).toBe(30)
  expect(interval(end, data.elapsed)).toBeUndefined()
  expect(interval(end, 0)).toBeUndefined()
})

it('retains intermediate failures even if a later step succeeded', () => {
  const failed = event('TOOL_DENIED', 10)
  expect(traceSummary([failed, event('RUN_SUCCESS', 20)]).failures).toEqual([failed])
  expect(traceSummary([]).elapsed).toBe(0)
})

it('keeps measured spans inside the scale with partial telemetry', () => {
  expect(interval(event('MODEL_FINISHED', 14, 18), 28)).toEqual({ left: '0%', width: '50%' })
})

it('treats first output as a timestamp and keeps the longest real stage', () => {
  const first = event('FIRST_OUTPUT', 160, 160)
  const wait = event('QUEUE_WAIT', 110, 110)
  expect(traceSummary([wait, first]).longest).toBe(wait)
  expect(interval(first, 200)).toEqual({ left: '80%', width: '0%' })
})
