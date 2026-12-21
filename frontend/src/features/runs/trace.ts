export interface Trace {
  sequence: number
  elapsed_ms: number
  duration_ms?: number | null
  step: number
  kind: string
  tool?: string
  trace_id?: string
  hook?: string
  action?: string
  model_source?: string
  input_tokens?: number
  output_tokens?: number
}

export const stages: Record<string, string> = {
  RUN_STARTED: '开始运行',
  QUEUE_WAIT: '排队等待',
  FIRST_OUTPUT: '首次输出',
  MEMORY_HIT: '召回记忆',
  MEMORY_MISS: '未召回记忆',
  MODEL_STARTED: '请求模型',
  MODEL_FINISHED: '模型返回',
  MODEL_FAILED: '模型失败',
  HOOK_FAILED: 'Hook 失败',
  TOOL_STARTED: '调用工具',
  TOOL_FINISHED: '工具返回',
  TOOL_DENIED: '工具调用被拒绝',
  TOOL_INVALID: '工具参数无效',
  TOOL_FAILED: '工具调用失败',
  MEMORY_WRITTEN: '写入记忆',
  RUN_SUCCESS: '执行成功',
  RUN_FAILED: '执行失败',
  RUN_TIMEOUT: '运行超时',
  RUN_CANCELLED: '已取消',
}

export function terminal(e: Trace) {
  return /^RUN_(SUCCESS|FAILED|CANCELLED|TIMEOUT)$/.test(e.kind)
}
export function isFailure(e: Trace) {
  return /_(FAILED|DENIED|INVALID|TIMEOUT)$/.test(e.kind)
}

export function traceSummary(events: Trace[]) {
  const end = events.find(terminal)
  const longest = events.reduce<Trace | undefined>(
    (max, e) =>
      e.kind !== 'FIRST_OUTPUT' && (e.duration_ms ?? 0) > (max?.duration_ms ?? 0) ? e : max,
    undefined,
  )
  const elapsed = Math.max(0, ...events.map((e) => e.elapsed_ms))
  // Cross-instance cancellation may record a terminal event with no local clock.
  const total = end && end.elapsed_ms > 0 && end.elapsed_ms === elapsed ? elapsed : undefined
  return { end, elapsed, total, longest, failures: events.filter(isFailure) }
}

export function interval(e: Trace, elapsed: number) {
  if (!elapsed || (terminal(e) && !e.elapsed_ms)) return
  const duration =
    e.kind === 'FIRST_OUTPUT' ? 0 : Math.max(0, Math.min(e.duration_ms ?? 0, e.elapsed_ms))
  return {
    left: ((e.elapsed_ms - duration) * 100) / elapsed + '%',
    width: (duration * 100) / elapsed + '%',
  }
}
