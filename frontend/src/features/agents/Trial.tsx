import { useState, useEffect, useRef } from 'react'
import { Link } from 'react-router-dom'
import { SessionDialog } from '../runs/Session'
import { Play, Square, RefreshCw, Database, MessagesSquare } from 'lucide-react'
import { api, enc, message, refresh } from '../../api/http'
import { stream, type Stream, initial, type Ask } from '../../api/stream'
import type { Agent, Session } from '../../api/types'
import { ErrorText, Id } from '../../ui/Common'
import { EventButton } from '../runs/Events'

const labels = { done: '已完成', offline: '连接中断', cancel: '已取消', error: '执行失败' }
const stages: Record<string, string> = {
  queued: '排队中',
  starting: '开始执行',
  understand: '读取历史与记忆',
  reason: '执行推理',
  tool: '调用工具',
  session: '创建会话',
}
export default function Trial({
  agent,
  sessions,
  maxQueryChars,
}: {
  agent: Agent
  sessions: Session[]
  maxQueryChars?: number
}) {
  const [history, show] = useState(false)
  const [query, edit] = useState(''),
    [session, choose] = useState(''),
    [user, setUser] = useState('')
  const [s, set] = useState<Stream>(),
    [error, fail] = useState(''),
    [stopping, stop] = useState(false)
  const active = useRef<AbortController | null>(null),
    body = useRef<Ask | null>(null)
  useEffect(() => () => active.current?.abort(), [])
  async function start(retry = false) {
    if (active.current) return
    const c = new AbortController()
    active.current = c
    fail('')
    try {
      if (!retry) {
        set({ ...initial(), stage: session ? '' : 'session' })
        const agentId = agent.agentId,
          userId = user.trim()
        const sessionId =
          session ||
          (await api<{ sessionId: string }>('/sessions', 'POST', { userId, agentId }, c.signal))
            .sessionId
        if (!sessionId) throw Error('基座未返回会话 ID')
        choose(sessionId)
        body.current = {
          agentId,
          userId,
          sessionId,
          question: query.trim(),
          requestId: crypto.randomUUID(),
        }
      }
      if (!body.current) return
      await stream(body.current, c.signal, set, retry ? s?.taskId : undefined)
      if (!c.signal.aborted) {
        void refresh('/admin/')
        void refresh('/sessions')
      }
    } catch (e) {
      if (!c.signal.aborted) {
        fail(message(e))
        set(undefined)
      }
    } finally {
      active.current = null
    }
  }
  async function cancel() {
    if (!s?.taskId || stopping) return
    stop(true)
    try {
      await api('/agent/stop?taskId=' + enc(s.taskId), 'POST')
    } catch (e) {
      fail(message(e))
    } finally {
      stop(false)
    }
  }
  const busy = s?.status === 'running'
  const scope = sessions.find((item) => item.conversationId === session)?.scope
  return (
    <div className="stack trial">
      <p>使用获授权的测试用户 ID。本次调用会写入真实会话和运行记录。</p>
      {session ? (
        <div className="row split">
          <div>
            <strong className="text">{user}</strong>
            <Id value={session} />
          </div>
          <button
            disabled={busy}
            onClick={() => {
              choose('')
              edit('')
              set(undefined)
              fail('')
              body.current = null
            }}
          >
            <RefreshCw />
            新会话
          </button>
        </div>
      ) : (
        <label>
          测试用户 ID
          <input
            maxLength={64}
            value={user}
            onChange={(e) => setUser(e.target.value)}
            disabled={busy}
            placeholder="输入企业内部测试用户 ID"
          />
        </label>
      )}
      <label>
        验证问题
        <textarea
          maxLength={maxQueryChars}
          value={query}
          placeholder="输入一条用于验证的问题"
          disabled={busy}
          onChange={(e) => {
            edit(e.target.value)
            set(undefined)
            fail('')
          }}
        />
      </label>
      <div className="row end">
        {busy && (
          <button disabled={stopping || !s.taskId} onClick={cancel}>
            <Square />
            {stopping ? '停止中…' : '停止'}
          </button>
        )}
        {s?.status === 'offline' ? (
          <button onClick={() => start(true)}>重试原请求</button>
        ) : (
          <button
            className="primary"
            disabled={busy || !query.trim() || !user.trim()}
            onClick={() => start()}
          >
            <Play />
            {busy ? (s.stage === 'queued' ? '等待执行…' : '运行中…') : '开始验证'}
          </button>
        )}
      </div>
      <ErrorText value={error} />
      {s && (
        <div>
          <strong role="status">
            {s.status === 'running'
              ? s.preview
                ? '正在生成 · 尚未提交'
                : stages[s.stage || ''] || '正在提交…'
              : labels[s.status]}
          </strong>
          {s.taskId && <Id value={s.taskId} />}
          <ErrorText value={s.error} />
          {(s.text || s.preview) && <pre className="snippet">{s.text || s.preview}</pre>}
          {!busy && session && (
            <div className="row trial-links">
              {s.taskId && <EventButton id={s.taskId} />}
              <button onClick={() => show(true)}>
                <MessagesSquare />
                查看会话
              </button>
              {scope && (
                <Link className="button" to="/memory" state={{ scope }}>
                  <Database />
                  查看记忆
                </Link>
              )}
            </div>
          )}
          {history && (
            <SessionDialog
              id={session}
              close={() => show(false)}
              known={{
                agentId: agent.agentId,
                userId: user.trim(),
                conversationId: session,
                scopeLabel: agent.name + ' · ' + user.trim(),
              }}
            />
          )}
        </div>
      )}
    </div>
  )
}
