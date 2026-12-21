import { useState } from 'react'
import { Link, useLocation } from 'react-router-dom'
import {
  Search,
  MessagesSquare,
  Database,
  Wrench,
  ChartNoAxesGantt,
  ChevronDown,
} from 'lucide-react'
import { type Registry, type Overview, type Run } from '../../api/types'
import { date, enc, useData } from '../../api/http'
import { Title, Id, State, Empty, Emblem } from '../../ui/Common'
import { EventDialog } from './Events'
import Tasks from './Tasks'
import { Exchange, SessionDialog, HistorySearch } from './Session'

function RunDetails({ r, revision, open }: { r: Run; revision?: number; open: () => void }) {
  const candidate = r.proposal?.revision === revision ? r.proposal : undefined
  return (
    <div className="run-body">
      <div className="row run-stats">
        <span>
          输入 <b>{r.inputBytes.toLocaleString()} B</b>
        </span>
        <span>
          裁剪 <b>{r.dropped}</b>
        </span>
        <span>
          工具调用 <b>{r.toolCalls} 次</b>
        </span>
        <span>
          记忆版本 <b>r{r.revision}</b>
        </span>
      </div>
      <Exchange {...r} />
      <div className="row split">
        <div className="record-ids">
          <div>
            <small>会话 ID</small> <Id value={r.conversationId} short />
          </div>
          <div>
            <small>请求 ID</small> <Id value={r.requestId} short />
          </div>
        </div>
        <div className="row">
          <button onClick={open}>
            <MessagesSquare />
            查看会话
          </button>
          <Link
            className="button"
            to="/memory"
            state={{ scope: r.scope, request: candidate?.requestId }}
          >
            <Database />
            {candidate ? '审核候选' : '查看记忆'}
          </Link>
        </div>
      </div>
    </div>
  )
}

export default function Runs({ data }: { data: Registry }) {
  const { state } = useLocation()
  const [scope, choose] = useState<string>(state?.scope || '')
  const [tab, select] = useState<'runs' | 'tasks' | 'sessions' | 'search'>('runs')
  const [session, open] = useState(''),
    [task, edit] = useState(''),
    [event, setEvent] = useState('')
  const [keyword, search] = useState(''),
    [tools, toggle] = useState(false)
  const [expanded, expand] = useState<number>()
  const q = useData<Overview>(
    '/admin/overview?limit=50' + (scope ? '&scope=' + enc(scope) : ''),
    tab === 'runs' || tab === 'sessions',
  )
  const options = new Map(q.data?.scopes.map((s) => [s.scope, s.label]))
  for (const s of data.recentSessions) options.set(s.scope, s.scopeLabel)
  const match = (...fields: string[]) =>
    fields.some((v) => v.toLowerCase().includes(keyword.trim().toLowerCase()))
  const sessions = data.recentSessions.filter(
    (s) => (!scope || s.scope === scope) && match(s.scopeLabel, s.conversationId, s.agentId),
  )
  const runs =
    q.data?.runs.filter(
      (r) =>
        (!tools || r.toolCalls > 0) &&
        match(r.label, r.question, r.answer, r.requestId, r.conversationId),
    ) ?? []
  const turns = tab === 'runs',
    lookup = tab === 'search'
  const clear = () => {
    choose('')
    search('')
    toggle(false)
  }
  return (
    <>
      <Title title="运行记录" note="查看问答与会话，跟踪在途任务，或按任务 ID 排查异常。" />
      <section className="panel records">
        <div className="table-tools">
          <div className="tabs">
            <button aria-pressed={turns} onClick={() => select('runs')}>
              最近问答
            </button>
            <button aria-pressed={tab === 'tasks'} onClick={() => select('tasks')}>
              任务监控
            </button>
            <button aria-pressed={tab === 'sessions'} onClick={() => select('sessions')}>
              最近会话
            </button>
            <button aria-pressed={lookup} onClick={() => select('search')}>
              会话查询
            </button>
          </div>
          <form
            className="filters"
            onSubmit={(e) => {
              e.preventDefault()
              if (task.trim()) setEvent(task.trim())
            }}
          >
            <div className="field">
              <Search />
              <input
                type="search"
                aria-label="任务 ID"
                placeholder="输入任务 ID"
                value={task}
                onChange={(e) => edit(e.target.value)}
              />
            </div>
            <button className="primary" disabled={!task.trim()}>
              <ChartNoAxesGantt />
              查询事件
            </button>
          </form>
        </div>
        {tab === 'tasks' ? (
          <Tasks agents={data.agents} open={setEvent} />
        ) : lookup ? (
          <HistorySearch agents={data.agents} />
        ) : (
          <>
            <div className="row controls">
              <select value={scope} aria-label="选择范围" onChange={(e) => choose(e.target.value)}>
                <option value="">全部范围</option>
                {scope && !options.has(scope) && <option value={scope}>当前记忆范围</option>}
                {[...options].map(([key, label]) => (
                  <option key={key} value={key}>
                    {label}
                  </option>
                ))}
              </select>
              <div className="field">
                <Search />
                <input
                  type="search"
                  aria-label="搜索记录"
                  placeholder={turns ? '搜索问答、用户或 ID' : '搜索会话、用户或 Agent'}
                  value={keyword}
                  onChange={(e) => search(e.target.value)}
                />
              </div>
              {turns && (
                <label className="check">
                  <input
                    type="checkbox"
                    checked={tools}
                    onChange={(e) => toggle(e.target.checked)}
                  />
                  仅含工具调用
                </label>
              )}
            </div>
            <State q={q} />
            {turns ? (
              <div>
                {!!runs.length && (
                  <div className="record-row record-labels">
                    <span>Agent / 用户</span>
                    <span>用户问题</span>
                    <span>工具调用</span>
                    <span>记录</span>
                  </div>
                )}
                {runs.map((r) => {
                  const active = expanded === r.generation
                  return (
                    <article key={r.generation} className="record">
                      <button
                        className="record-row"
                        aria-expanded={active}
                        onClick={() => expand(active ? undefined : r.generation)}
                      >
                        <span className="agent-cell">
                          <Emblem name={r.label.split(' · ')[0]} />
                          <strong>{r.label}</strong>
                        </span>
                        <span className="question">{r.question}</span>
                        <span className="calls">
                          {r.toolCalls > 0 ? (
                            <>
                              <Wrench />
                              {r.toolCalls} 次
                            </>
                          ) : (
                            '—'
                          )}
                        </span>
                        <small>#{r.generation}</small>
                        <ChevronDown />
                      </button>
                      {active && (
                        <RunDetails
                          r={r}
                          revision={q.data?.scopes.find((s) => s.scope === r.scope)?.revision}
                          open={() => open(r.conversationId)}
                        />
                      )}
                    </article>
                  )
                })}
              </div>
            ) : (
              <div className="segment">
                {sessions.map((s) => (
                  <div className="row split item" key={s.conversationId}>
                    <div className="agent-cell">
                      <Emblem name={s.scopeLabel.split(' · ')[0]} />
                      <div>
                        <strong>{s.scopeLabel}</strong>
                        <Id value={s.conversationId} short />
                      </div>
                    </div>
                    <small>{date(s.updateTime)}</small>
                    <button onClick={() => open(s.conversationId)}>查看会话</button>
                  </div>
                ))}
              </div>
            )}
            {q.data && (turns ? !runs.length : !sessions.length) && (
              <Empty title={turns ? '没有匹配的问答' : '没有匹配的会话'}>
                {scope || keyword || (turns && tools) ? (
                  <button onClick={clear}>清除筛选</button>
                ) : (
                  <Link to="/agents">前往 Agent 目录验证调用</Link>
                )}
              </Empty>
            )}
            {q.data && (
              <div className="foot">
                显示 {turns ? runs.length : sessions.length} 条，
                {turns ? '最多读取最近 50 轮成功问答' : '从最近 20 个会话中筛选'}
              </div>
            )}
          </>
        )}
      </section>
      {event && <EventDialog id={event} close={() => setEvent('')} />}
      {session && <SessionDialog id={session} close={() => open('')} />}
    </>
  )
}
