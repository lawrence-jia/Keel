import { useState } from 'react'
import { ChevronLeft, ChevronRight } from 'lucide-react'
import { registry, type Agent, type Registry, type Session } from '../../api/types'
import { date, enc, useData } from '../../api/http'
import { Dialog, Empty, Id, State } from '../../ui/Common'
import { EventButton } from './Events'

interface Turn {
  taskId: string
  createdAt: string
  question: string
  answer: string
  status: string
}

export function Exchange({ question, answer }: Pick<Turn, 'question' | 'answer'>) {
  return (
    <div className="turn">
      <div>
        <small>用户</small>
        <pre>{question}</pre>
      </div>
      <div>
        <small>Agent</small>
        <pre>{answer}</pre>
      </div>
    </div>
  )
}

type Target = Pick<Session, 'conversationId' | 'agentId' | 'userId' | 'scopeLabel'>
export function SessionDialog({ id, close, known }: { id: string; close: () => void; known?: Target }) {
  const { data } = useData<Registry>(registry)
  const recent = known ?? data?.recentSessions.find((s) => s.conversationId === id)
  const history = useData<Session>('/admin/sessions/' + enc(id) + '/messages', !recent)
  const session = recent ?? history.data
  return (
    <Dialog title="会话消息" close={close} wide>
      <div className="row split">
        <strong>{session?.scopeLabel}</strong>
        <Id value={id} />
      </div>
      {!recent && <State q={history} />}
      {session && <Turns session={session} />}
    </Dialog>
  )
}

const labels: Record<string, string> = {
  FAILED: '执行失败',
  CANCELLED: '已取消',
  TIMEOUT: '运行超时',
  RUNNING: '运行中',
}
const size = 50
function Turns({ session }: { session: Target }) {
  const [offset, set] = useState(0)
  const params = new URLSearchParams({
    userId: session.userId,
    agentId: session.agentId,
    offset: String(offset),
  })
  const q = useData<Turn[]>('/sessions/' + enc(session.conversationId) + '/turns?' + params)
  return (
    <>
      <State q={q} />
      {q.data && (
        <>
          <Pager count={q.data.length} offset={offset} set={set} />
          {!q.data.length && <Empty title={offset ? '没有更多消息' : '暂无消息'} />}
          {q.data.map((t, i) => (
            <section key={t.taskId} className="session-turn">
              <div className="row split">
                <div className="row">
                  <strong>第 {offset + i + 1} 轮</strong>
                  <small>{date(t.createdAt)}</small>
                  {t.status !== 'SUCCESS' && <small>{labels[t.status] || t.status}</small>}
                </div>
                <EventButton id={t.taskId} />
              </div>
              <Exchange {...t} />
              <small>任务 ID</small> <Id value={t.taskId} />
            </section>
          ))}
        </>
      )}
    </>
  )
}

function Pager({ count, offset, set }: { count: number; offset: number; set: (value: number) => void }) {
  return (
    (offset > 0 || count === size) && (
      <div className="row end">
        <button disabled={!offset} onClick={() => set(offset - size)}>
          <ChevronLeft />
          上一页
        </button>
        <small>第 {offset / size + 1} 页</small>
        <button disabled={count < size} onClick={() => set(offset + size)}>
          下一页
          <ChevronRight />
        </button>
      </div>
    )
  )
}

interface Row {
  conversationId: string
  title: string | null
  lastTime: string
}
export function HistorySearch({ agents }: { agents: Agent[] }) {
  const [agentId, choose] = useState('')
  const [input, edit] = useState('')
  const [userId, search] = useState('')
  const [offset, page] = useState(0)
  const [opened, open] = useState('')
  const agent = agents.find((a) => a.agentId === agentId)
  const params = new URLSearchParams({ agentId, userId, offset: String(offset) })
  const q = useData<Row[]>('/sessions?' + params, !!agent && !!userId)
  if (!agents.length)
    return (
      <Empty title="尚未注册 Agent">
        <p>注册后可按用户查询会话。</p>
      </Empty>
    )
  return (
    <>
      <form
        className="row controls lookup"
        onSubmit={(e) => {
          e.preventDefault()
          if (!agent || !input.trim()) return
          if (userId === input.trim() && !offset) void q.refetch()
          page(0)
          search(input.trim())
        }}
      >
        <select
          required
          aria-label="查询 Agent"
          value={agentId}
          onChange={(e) => {
            choose(e.target.value)
            search('')
          }}
        >
          <option value="">选择 Agent</option>
          {agents.map((a) => (
            <option key={a.agentId} value={a.agentId}>
              {a.name} · {a.departmentId} · {a.agentId.slice(-6)}
            </option>
          ))}
        </select>
        <div className="field">
          <input
            aria-label="查询用户 ID"
            placeholder="输入完整用户 ID"
            required
            maxLength={64}
            value={input}
            onChange={(e) => {
              edit(e.target.value)
              search('')
            }}
          />
        </div>
        <button className="primary" disabled={!agent || !input.trim() || q.isFetching}>
          查询会话
        </button>
      </form>
      {!agent || !userId ? (
        <Empty title="按 Agent 和用户查询历史会话">
          <p>按最近活动排序，每页 50 条。</p>
        </Empty>
      ) : (
        <div className="segment">
          <State q={q} />
          {q.data && (
            <>
              {q.data.map((s) => (
                <div className="row split item" key={s.conversationId}>
                  <div>
                    <strong>{s.title || '未命名会话'}</strong>
                    <Id short value={s.conversationId} />
                  </div>
                  <small>{date(s.lastTime)}</small>
                  <button onClick={() => open(s.conversationId)}>查看会话</button>
                </div>
              ))}
              {!q.data.length && <Empty title={offset ? '没有更多会话' : '没有找到会话'} />}
              <Pager count={q.data.length} offset={offset} set={page} />
            </>
          )}
          {opened && (
            <SessionDialog
              id={opened}
              known={{
                conversationId: opened,
                agentId,
                userId,
                scopeLabel: agent.name + ' · ' + userId,
              }}
              close={() => open('')}
            />
          )}
        </div>
      )}
    </>
  )
}
