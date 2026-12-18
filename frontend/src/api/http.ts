import { QueryClient, useQuery } from '@tanstack/react-query'
import { registry, type Registry } from './types'
const base = '/api/keel'
export const cache = new QueryClient({
  defaultOptions: {
    queries: { staleTime: 15000, retry: false, refetchOnWindowFocus: false },
    mutations: { retry: false },
  },
})
export class ApiError extends Error {
  constructor(
    message: string,
    readonly status: number,
  ) {
    super(message)
  }
}
let token = ''
let lifetime = new AbortController()
export function identify(next: string) {
  lifetime.abort()
  lifetime = new AbortController()
  cache.clear()
  token = next
}
export const enc = encodeURIComponent
export async function send(path: string, method = 'GET', body?: unknown, signal?: AbortSignal) {
  const auth = token,
    session = lifetime.signal
  const response = await fetch(base + path, {
    method,
    cache: 'no-store',
    credentials: 'omit',
    headers: {
      ...(auth ? { Authorization: auth } : {}),
      ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
    },
    body: JSON.stringify(body),
    signal: signal ? AbortSignal.any([signal, session]) : session,
  })
  session.throwIfAborted()
  return response
}
export async function parse<T>(r: Response): Promise<T> {
  const json = await r.json().catch(() => null)
  if (r.status === 401 || json?.code === 'A000401') {
    window.dispatchEvent(new Event('expired'))
    throw new ApiError(json?.message || '登录已过期，请重新登录', 401)
  }
  if (!r.ok || !json || String(json.code) !== '0') {
    const denied = r.status === 403 || json?.code === 'A000403'
    throw new ApiError(
      denied
        ? '当前账号无权访问此资源'
        : json?.message ||
            (r.status >= 500 ? '服务暂时无法连接，请检查后端是否启动' : '请求失败，请重试'),
      denied ? 403 : r.status,
    )
  }
  return json.data as T
}
export const api = async <T>(path: string, method = 'GET', body?: unknown, signal?: AbortSignal) => {
  const result = await parse<T>(await send(path, method, body, signal))
  if (path === registry) {
    const data = result as Registry
    if (
      !Array.isArray(data?.agents) ||
      !Array.isArray(data.auditLogs) ||
      !Array.isArray(data.recentSessions) ||
      'mcpProviders' in data ||
      data.agents.some((a) => !a?.agentId || !('departmentId' in a) || !('manifest' in a))
    )
      throw new Error('控制台与 Keel 接口不匹配，请检查服务版本和代理地址。')
  }
  return result
}
export async function verifyBinding(id: string, expected?: string | null) {
  const current = (await api<Registry>(registry)).agents.find((a) => a.agentId === id)
  if (!current || current.releaseId !== expected) {
    void refresh(registry)
    throw new Error('版本绑定已变化，请返回详情核对后重试。')
  }
}
export function useData<T>(path: string, enabled = true) {
  return useQuery({
    queryKey: [path],
    enabled,
    queryFn: ({ signal }) => api<T>(path, 'GET', undefined, signal),
  })
}
export function refresh(prefix: string) {
  return cache.invalidateQueries({ predicate: ({ queryKey }) => String(queryKey[0]).startsWith(prefix) })
}
export const message = (e: unknown) => (e instanceof Error ? e.message : '操作未完成')
export const date = (v?: string | number) =>
  v
    ? new Date(v).toLocaleString('zh-CN', {
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
        hour12: false,
      })
    : '—'
