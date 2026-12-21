import { ApiError, parse, send, message } from './http'
export interface Ask {
  userId: string
  agentId: string
  sessionId: string
  question: string
  requestId: string
}
interface Payload {
  taskId?: string
  runId?: string
  traceId?: string
  status?: string
  stage?: string
  delta?: string
  sequence?: number
  error?: string
}
export interface Stream {
  taskId?: string
  traceId?: string
  text: string
  sequence: number
  preview?: string
  previewSequence?: number
  status: 'running' | 'cancel' | 'done' | 'offline' | 'error'
  stage?: string
  error?: string
}
export const initial = (): Stream => ({ text: '', sequence: 0, status: 'running' })
export function reduce(s: Stream, name: string, p: Payload): Stream {
  const id = p.taskId || p.runId
  if (s.status !== 'running' || (id && s.taskId && s.taskId !== id)) return s
  switch (name) {
    case 'accepted':
      return id && !s.stage ? { ...s, taskId: id, stage: 'queued' } : s
    case 'meta':
      return { ...s, taskId: id ?? s.taskId, traceId: p.traceId, stage: 'starting' }
    case 'progress':
      return { ...s, stage: p.stage, preview: undefined }
    case 'preview':
      if (p.sequence == null || p.sequence <= (s.previewSequence ?? 0) || s.sequence > 0) return s
      return { ...s, preview: (s.preview ?? '') + (p.delta ?? ''), previewSequence: p.sequence }
    case 'message':
      return p.sequence != null && p.sequence <= s.sequence
        ? s
        : {
            ...s,
            preview: undefined,
            text: s.text + (p.delta || ''),
            sequence: p.sequence ?? s.sequence + 1,
          }
    case 'cancel':
      return { ...s, preview: undefined, status: 'cancel' }
    case 'error':
      return { ...s, preview: undefined, status: 'error', error: p.error || '本轮未完成' }
    case 'finish':
      return p.status === 'SUCCESS'
        ? { ...s, preview: undefined, status: 'done' }
        : { ...s, preview: undefined, status: 'error', error: p.status || '没有收到成功状态' }
    default:
      return s
  }
}

// One explicit invocation per POST. A disconnected browser cannot infer the Run outcome.
export async function stream(
  body: Ask,
  signal: AbortSignal,
  update: (s: Stream) => void,
  taskId?: string,
) {
  let state: Stream = { ...initial(), taskId }
  const publish = () => {
    if (!signal.aborted) update(state)
  }
  publish()
  try {
    const res = await send('/agent/ask', 'POST', body, signal)
    if (!res.ok || !res.body || !res.headers.get('content-type')?.includes('text/event-stream')) {
      await parse(res)
      throw new Error('服务没有返回事件流')
    }
    await frames(res.body, (name, data) => {
      if (signal.aborted) return false
      state = reduce(state, name, JSON.parse(data))
      publish()
      return state.status === 'running'
    })
    if (state.status === 'running') throw Error('连接中断')
  } catch (e) {
    if (signal.aborted) return
    const offline = !(e instanceof ApiError) || e.status >= 500 || e.status === 409
    state = {
      ...state,
      preview: undefined,
      status: offline ? 'offline' : 'error',
      error:
        e instanceof ApiError && e.status === 409
          ? message(e) + '。请先核对运行状态，再重试原请求。'
          : offline
            ? '尚未取得最终结果。请稍后重试原请求。'
            : message(e),
    }
    publish()
  }
}

export async function frames(
  r: ReadableStream<Uint8Array>,
  receive: (name: string, payload: string) => boolean,
) {
  const reader = r.getReader(),
    decoder = new TextDecoder()
  let rest = '',
    name = '',
    data: string[] = []
  try {
    while (true) {
      const part = await reader.read()
      rest += part.done ? '\n\n' : decoder.decode(part.value, { stream: true })
      let pos: number
      while ((pos = rest.indexOf('\n')) !== -1) {
        const line = rest.slice(0, pos).replace(/\r$/, '')
        rest = rest.slice(pos + 1)
        if (!line) {
          if (data.length && !receive(name || 'message', data.join('\n'))) return
          data = []
          name = ''
        } else if (line.startsWith('event:')) name = line.slice(6).trim()
        else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
      }
      if (part.done) return
    }
  } finally {
    await reader.cancel().catch(() => {})
  }
}
