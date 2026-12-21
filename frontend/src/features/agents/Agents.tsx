import { useState, type FormEvent } from 'react'
import { Link, useLocation, useNavigate, useParams, useSearchParams } from 'react-router-dom'
import {
  ArrowLeft,
  ChevronRight,
  ChevronLeft,
  Search,
  Plus,
  Network,
  Layers3,
  Terminal,
  KeyRound,
  MessagesSquare,
} from 'lucide-react'
import { type Registry, type Agent, registry } from '../../api/types'
import { api, date, enc, refresh } from '../../api/http'
import { Title, Id, Dialog, ErrorText, Empty, Emblem } from '../../ui/Common'
import { AddressField, AccessDialog } from '../access/Access'
import { SessionDialog } from '../runs/Session'
import Trial from './Trial'

function Register({ close, departments }: { close: () => void; departments: string[] }) {
  const [busy, setBusy] = useState(false),
    [error, fail] = useState<unknown>()
  const nav = useNavigate()
  async function submit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if (busy) return
    const body = Object.fromEntries(
      [...new FormData(e.currentTarget)]
        .map(([k, v]) => [k, String(v).trim()])
        .filter(([, v]) => v),
    )
    if (!body.departmentId) return fail('请填写部门 ID。')
    setBusy(true)
    try {
      const created = await api<{ agentId: string }>('/agents', 'POST', body)
      await refresh(registry)
      nav('/agents/' + enc(created.agentId))
    } catch (e) {
      fail(e)
      setBusy(false)
    }
  }
  return (
    <Dialog title="注册 Agent" close={() => !busy && close()}>
      <form className="stack" onSubmit={submit}>
        <label>
          名称（可选）
          <input autoFocus name="name" maxLength={128} placeholder="填写便于识别的名称" />
        </label>
        <label>
          所属部门 ID
          <input
            name="departmentId"
            required
            maxLength={64}
            list="departments"
            pattern="[a-zA-Z0-9_\-][a-zA-Z0-9_.\-]{0,63}"
            title="使用字母、数字、点、下划线或连字符，不能以点开头"
            placeholder="选择或填写企业内部部门 ID"
          />
        </label>
        <datalist id="departments">
          {departments.map((d) => (
            <option key={d} value={d} />
          ))}
        </datalist>
        <label>
          描述（可选）
          <textarea name="description" maxLength={500} placeholder="说明用途和使用范围" />
        </label>
        <AddressField optional />
        <p>仅跨进程调用需要地址。留空时按 Agent ID 查找本地 Hook，缺省节点沿用基座默认流程。</p>
        <ErrorText value={error} />
        <div className="row end">
          <button type="button" disabled={busy} onClick={close}>
            取消
          </button>
          <button className="primary" disabled={busy}>
            {busy ? '注册中…' : '确认注册'}
          </button>
        </div>
      </form>
    </Dialog>
  )
}

export function Agents({ data }: { data: Registry }) {
  const [params, update] = useSearchParams(),
    [register, show] = useState(false)
  const search = params.get('q') || '',
    dept = params.get('department') || '',
    route = params.get('route') || ''
  const departments = [...new Set(data.agents.map((a) => a.departmentId).filter(Boolean))].sort()
  const items = data.agents.filter(
    (a) =>
      (!dept || a.departmentId === dept) &&
      [a.name, a.agentId, a.departmentId, a.hookAddress].some((s) =>
        s?.toLowerCase().includes(search.trim().toLowerCase()),
      ),
  )
  const routes = [
    ['', '全部'],
    ['local', '本地'],
    ['remote', '远程'],
  ]
  const matches = (a: Agent, key: string) => !key || (a.hookAddress ? 'remote' : 'local') === key
  const filtered = items.filter((a) => matches(a, route))
  const size = 10,
    pages = Math.max(1, Math.ceil(filtered.length / size)),
    page = Math.min(pages, Math.max(1, parseInt(params.get('page') || '1', 10) || 1))
  function filter(key: string, v: string) {
    const next = new URLSearchParams(params)
    next.delete('page')
    if (v) next.set(key, v)
    else next.delete(key)
    update(next, { replace: true })
  }
  return (
    <>
      <Title title="Agent 目录" note="查看部门归属和回调地址，打开 Agent 验证实际调用。">
        {data.agents.length > 0 && (
          <button className="primary" onClick={() => show(true)}>
            <Plus />
            注册 Agent
          </button>
        )}
      </Title>
      {register && <Register close={() => show(false)} departments={departments} />}
      {!data.agents.length ? (
        <section className="panel onboarding">
          <h2>接入第一个 Agent</h2>
          <p>填写部门 ID 后即可获得 Agent ID。</p>
          <ol>
            <li>
              <Plus />
              <div>
                <h3>申请 ID</h3>
                <p>登记部门，按需填写服务地址。</p>
              </div>
            </li>
            <li>
              <Network />
              <div>
                <h3>按需扩展</h3>
                <p>SDK 在每次运行时提供业务 Hook。</p>
              </div>
            </li>
            <li>
              <Terminal />
              <div>
                <h3>验证调用</h3>
                <p>用测试用户发起问答，检查运行事件。</p>
              </div>
            </li>
          </ol>
          <button className="primary" onClick={() => show(true)}>
            <Plus />
            注册 Agent
          </button>
        </section>
      ) : (
        <section className="panel directory">
          <div className="table-tools">
            <div className="tabs" aria-label="按调用方式筛选">
              {routes.map(([key, label]) => (
                <button key={key} aria-pressed={key === route} onClick={() => filter('route', key)}>
                  {label}
                  <span>{items.filter((a) => matches(a, key)).length}</span>
                </button>
              ))}
            </div>
            <div className="filters">
              <div className="field">
                <Search />
                <input
                  type="search"
                  placeholder="搜索名称、ID、部门或地址"
                  aria-label="搜索 Agent"
                  value={search}
                  onChange={(e) => filter('q', e.target.value)}
                />
              </div>
              <select
                aria-label="所属部门"
                value={dept}
                onChange={(e) => filter('department', e.target.value)}
              >
                <option value="">全部部门</option>
                {departments.map((d) => (
                  <option key={d}>{d}</option>
                ))}
              </select>
            </div>
          </div>
          {filtered.length ? (
            <>
              <table className="agents">
                <thead>
                  <tr>
                    <th>Agent 名称 / ID</th>
                    <th>所属部门</th>
                    <th>调用方式</th>
                    <th>回调地址</th>
                    <th>注册时间</th>
                    <th aria-label="详情" />
                  </tr>
                </thead>
                <tbody>
                  {filtered.slice((page - 1) * size, page * size).map((a) => (
                    <tr key={a.agentId}>
                      <td>
                        <div className="agent-cell">
                          <Emblem name={a.name} />
                          <div>
                            <Link
                              to={{
                                pathname: '/agents/' + enc(a.agentId),
                                search: params.toString(),
                              }}
                            >
                              {a.name}
                            </Link>
                            <Id value={a.agentId} short />
                          </div>
                        </div>
                      </td>
                      <td>{a.departmentId || '—'}</td>
                      <td>
                        <span className="route-kind">{a.hookAddress ? '远程 Hook' : '本地'}</span>
                      </td>
                      <td className="host" title={a.hookAddress || undefined}>
                        {a.hookAddress || '—'}
                      </td>
                      <td title={a.createdAt}>{date(a.createdAt)}</td>
                      <td>
                        <ChevronRight />
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
              <div className="row split foot">
                <span>共 {filtered.length} 个 Agent</span>
                <div className="row">
                  <button
                    className="icon"
                    disabled={page <= 1}
                    aria-label="上一页"
                    onClick={() => filter('page', String(page - 1))}
                  >
                    <ChevronLeft />
                  </button>
                  {page} / {pages}
                  <button
                    className="icon"
                    disabled={page >= pages}
                    aria-label="下一页"
                    onClick={() => filter('page', String(page + 1))}
                  >
                    <ChevronRight />
                  </button>
                </div>
              </div>
            </>
          ) : (
            <Empty title="没有匹配的 Agent">
              <button onClick={() => update({}, { replace: true })}>清除筛选</button>
            </Empty>
          )}
        </section>
      )}
    </>
  )
}

export function Detail({ data }: { data: Registry }) {
  const { id } = useParams(),
    { search } = useLocation()
  const a = data.agents.find((a) => a.agentId === id)
  if (!a)
    return (
      <Empty title="未找到这个 Agent">
        <Link to="/agents">返回目录</Link>
      </Empty>
    )
  return (
    <>
      <Link className="back" to={'/agents' + search}>
        <ArrowLeft />
        返回目录
      </Link>
      <AgentDetail key={a.agentId} a={a} data={data} />
    </>
  )
}
function AgentDetail({ a, data }: { a: Agent; data: Registry }) {
  const [credentials, show] = useState(false)
  const [session, open] = useState('')
  const recent = data.recentSessions.filter((s) => s.agentId === a.agentId).slice(0, 3)
  return (
    <>
      <div className="agent-cell big title">
        <Emblem name={a.name} />
        <div>
          <h1>{a.name}</h1>
          <Id value={a.agentId} />
        </div>
      </div>
      <div className="columns detail">
        <div className="stack">
          <section className="panel card">
            <h2>
              <Layers3 />
              注册信息
            </h2>
            <dl className="facts">
              <dt>所属部门</dt>
              <dd>
                <Link to="/access" state={{ departmentId: a.departmentId }}>
                  {a.departmentId}
                </Link>
              </dd>
              <dt>注册时间</dt>
              <dd>{date(a.createdAt)}</dd>
              {a.description && (
                <>
                  <dt>描述</dt>
                  <dd>{a.description}</dd>
                </>
              )}
              <dt>调用方式</dt>
              <dd>{a.hookAddress ? '远程 Hook' : '本地'}</dd>
              {a.hookAddress && (
                <>
                  <dt>回调地址</dt>
                  <dd>{a.hookAddress}</dd>
                </>
              )}
            </dl>
            {a.hookAddress && (
              <button onClick={() => show(true)}>
                <KeyRound />
                配置回调凭证
              </button>
            )}
            <p className="discovery">
              {a.hookAddress
                ? '每轮先发现远程能力。回调失败时终止本轮，可在运行事件中查看原因。'
                : '每轮按 Agent ID 查找同 JVM 实现。未实现的节点沿用默认流程。'}
            </p>
          </section>
          {!!recent.length && (
            <section className="panel card">
              <h2>
                <MessagesSquare />
                最近会话
              </h2>
              {recent.map((s) => (
                <div className="row split item" key={s.conversationId}>
                  <div>
                    <strong>{s.userId}</strong>
                    <small>{date(s.updateTime)}</small>
                  </div>
                  <button onClick={() => open(s.conversationId)}>查看详情</button>
                </div>
              ))}
            </section>
          )}
        </div>
        <section className="panel card">
          <h2>
            <Terminal />
            调用验证
          </h2>
          <Trial agent={a} sessions={data.recentSessions} maxQueryChars={data.maxQueryChars} />
        </section>
      </div>
      {credentials && a.hookAddress && (
        <AccessDialog
          mode="callback"
          target={{ departmentId: a.departmentId, hookAddress: a.hookAddress }}
          close={() => show(false)}
        />
      )}
      {session && <SessionDialog id={session} close={() => open('')} />}
    </>
  )
}
