import { useState } from 'react'
import { Link, useLocation } from 'react-router-dom'
import {
  Activity,
  Search,
  Plus,
  Pencil,
  Trash2,
  MessagesSquare,
  CircleCheck,
  Database,
  ChevronsUpDown,
} from 'lucide-react'
import type { Overview, Memory } from '../../api/types'
import { cache, enc, refresh, useData } from '../../api/http'
import { Title, Id, State, Empty, Emblem } from '../../ui/Common'
import { SessionDialog } from '../runs/Session'
import { ChangeDialog, Comparison, type Change } from './Change'

export default function Memories() {
  const { state } = useLocation()
  const [scope, select] = useState<string>(state?.scope || '')
  const [keyword, search] = useState('')
  const [switching, show] = useState(false)
  const [populated, filter] = useState(false)
  const q = useData<Overview>('/admin/overview?limit=1')
  const scopes = q.data?.scopes.filter(
    (s) =>
      (!populated || s.factCount > 0) &&
      [s.label, s.scope].some((v) => v.toLowerCase().includes(keyword.trim().toLowerCase())),
  )
  return (
    <>
      <Title title="记忆管理" note="按 Agent 和用户维护长期事实，核对待确认的记忆变更。" />
      <State q={q} />
      {q.data &&
        (q.data.scopes.length || scope ? (
          <div className="columns memory">
            {scope && (
              <button
                className="scope-toggle"
                aria-controls="memory-directory"
                aria-expanded={switching}
                onClick={() => show(!switching)}
              >
                <ChevronsUpDown />
                {switching ? '收起范围列表' : '切换记忆范围'}
              </button>
            )}
            <section
              id="memory-directory"
              className={'panel directory-panel' + (scope && !switching ? ' collapsed' : '')}
            >
              <div className="controls">
                <div className="field">
                  <Search />
                  <input
                    type="search"
                    aria-label="搜索记忆范围"
                    placeholder="查找用户或 Agent"
                    value={keyword}
                    onChange={(e) => search(e.target.value)}
                  />
                </div>
                <div className="row split">
                  <small>{scopes?.length} 个范围</small>
                  <label className="check">
                    <input
                      type="checkbox"
                      checked={populated}
                      onChange={(e) => filter(e.target.checked)}
                    />
                    仅看已有事实的范围
                  </label>
                </div>
              </div>
              <div className="scope-list">
                {scopes?.map((s) => (
                  <button
                    key={s.scope}
                    aria-pressed={s.scope === scope}
                    onClick={() => {
                      select(s.scope)
                      show(false)
                    }}
                  >
                    <b>{s.label}</b>
                    <small>
                      {s.factCount} 条事实 · {s.runCount} 轮问答
                    </small>
                  </button>
                ))}
                {!scopes?.length && (
                  <Empty title="没有匹配的范围">
                    <button
                      onClick={() => {
                        search('')
                        filter(false)
                      }}
                    >
                      清除筛选
                    </button>
                  </Empty>
                )}
              </div>
            </section>
            {scope ? (
              <Scope
                key={scope}
                scope={scope}
                request={state?.scope === scope ? state.request : undefined}
              />
            ) : (
              <section className="panel">
                <Empty title="选择记忆范围">
                  <p>选择一个 Agent 和用户组合，查看事实、候选与来源会话。</p>
                </Empty>
              </section>
            )}
          </div>
        ) : (
          <section className="panel">
            <Empty title="还没有记忆范围">
              <p>首次调用成功后，可在这里维护用户记忆。</p>
              <Link to="/agents">前往 Agent 目录</Link>
            </Empty>
          </section>
        ))}
    </>
  )
}

function Scope({ scope, request }: { scope: string; request?: string }) {
  const path = '/admin/memory?scope=' + enc(scope)
  const q = useData<Memory>(path)
  const m = q.data
  const [pending, select] = useState(!!request)
  const [query, search] = useState('')
  const [change, set] = useState<Change>()
  const [session, open] = useState('')
  const [notice, notify] = useState('')
  function start(action: Change) {
    notify('')
    set(action)
  }
  function saved(next: Memory) {
    cache.setQueryData([path], next)
    void refresh('/admin/overview')
    set(undefined)
    select(false)
    search('')
    notify(
      change?.kind === 'delete'
        ? '事实已删除'
        : change?.kind === 'approve'
          ? '候选已确认为长期事实'
          : '事实已保存',
    )
  }
  if (!m) return <State q={q} />
  const matches = m.facts.filter((f) =>
    [f.key, f.value].some((v) => v.toLowerCase().includes(query.trim().toLowerCase())),
  )
  const proposals = [...m.pendingProposals].sort(
    (a, b) => Number(b.requestId === request) - Number(a.requestId === request),
  )
  const locked = q.isFetching || !!q.error
  return (
    <section className="panel memory-panel">
      <div className="scope-summary">
        <div className="agent-cell">
          <Emblem name={m.label.split(' · ')[0]} />
          <div>
            <div className="row">
              <h2>{m.label}</h2>
              <small className="revision">r{m.revision}</small>
            </div>
            <Id value={scope} short />
          </div>
        </div>
        <Link className="button" to="/runs" state={{ scope }}>
          <Activity />
          查看运行
        </Link>
      </div>
      <State q={q} />
      <div className="tabs inset">
        <button aria-pressed={!pending} onClick={() => select(false)}>
          已确认事实<span>{m.facts.length}</span>
        </button>
        <button aria-pressed={pending} onClick={() => select(true)}>
          待确认<span>{proposals.length}</span>
        </button>
      </div>
      {notice && (
        <div className="memory-notice" role="status">
          <CircleCheck />
          {notice}，当前版本 r{m.revision}
        </div>
      )}
      {pending ? (
        <div className="proposals">
          {request && !proposals.some((p) => p.requestId === request) && (
            <p className="warning">目标候选未出现在当前列表，请核对版本和请求 ID。</p>
          )}
          {proposals.map((p) => (
            <article key={p.requestId}>
              <div className="row split">
                <h3>{p.key}</h3>
                <small>
                  {p.requestId === request ? '所选问答 · ' : ''}基于 r{p.revision}
                </small>
              </div>
              <Comparison before={m.facts.find((f) => f.key === p.key)?.value} after={p.value} />
              <div className="row split">
                <div>
                  <small>请求 ID</small> <Id value={p.requestId} short />
                </div>
                <div className="row">
                  <button onClick={() => open(p.conversationId)}>
                    <MessagesSquare />
                    来源会话
                  </button>
                  <button
                    className="primary"
                    disabled={locked}
                    onClick={() => start({ kind: 'approve', fact: p })}
                  >
                    确认候选
                  </button>
                </div>
              </div>
            </article>
          ))}
          {!proposals.length && (
            <Empty title="当前版本没有待确认的候选">
              <button onClick={() => select(false)}>查看已确认事实</button>
            </Empty>
          )}
        </div>
      ) : (
        <>
          <div className="row split memory-tools">
            <div className="field">
              <Search />
              <input
                type="search"
                aria-label="搜索事实"
                placeholder="搜索名称或内容"
                value={query}
                onChange={(e) => search(e.target.value)}
              />
            </div>
            <button className="primary" disabled={locked} onClick={() => start({ kind: 'add' })}>
              <Plus />
              添加事实
            </button>
          </div>
          <div className="facts-list">
            {matches.map((f) => (
              <div className="fact" key={f.key}>
                <strong>{f.key}</strong>
                <pre>{f.value}</pre>
                <div className="row">
                  <button
                    title="编辑"
                    aria-label={'编辑 ' + f.key}
                    className="icon"
                    disabled={locked}
                    onClick={() => start({ kind: 'edit', fact: f })}
                  >
                    <Pencil />
                  </button>
                  <button
                    title="删除"
                    aria-label={'删除 ' + f.key}
                    className="icon remove"
                    disabled={locked}
                    onClick={() => start({ kind: 'delete', fact: f })}
                  >
                    <Trash2 />
                  </button>
                </div>
              </div>
            ))}
            {!matches.length &&
              (query ? (
                <Empty title="没有匹配的事实">
                  <button onClick={() => search('')}>清除搜索</button>
                </Empty>
              ) : (
                <div className="no-facts">
                  <Database />
                  <h3>还没有已确认的事实</h3>
                  {proposals.length > 0 ? (
                    <button onClick={() => select(true)}>查看 {proposals.length} 条待确认候选</button>
                  ) : (
                    <p>可手动添加事实，或在 Agent 提出记忆候选后确认。</p>
                  )}
                </div>
              ))}
          </div>
        </>
      )}
      {change && (
        <ChangeDialog
          change={change}
          memory={m}
          blocked={locked}
          reload={q.refetch}
          close={() => set(undefined)}
          saved={saved}
        />
      )}
      {session && <SessionDialog id={session} close={() => open('')} />}
    </section>
  )
}
