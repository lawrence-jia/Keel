import { useState, type FormEvent } from 'react'
import { Link, useLocation, useNavigate, useParams, useSearchParams } from 'react-router-dom'
import {
  ArrowLeft,
  ChevronRight,
  ChevronLeft,
  Search,
  Plus,
  Rocket,
  Layers3,
  History,
  Wrench,
  Terminal,
  SlidersHorizontal,
} from 'lucide-react'
import { agentLabels, agentState, binding, type Registry, type Agent, registry } from '../../api/types'
import { api, date, enc, refresh, verifyBinding } from '../../api/http'
import { Action, Title, Id, Badge, Dialog, ErrorText, Empty, Emblem } from '../../ui/Common'
import Trial from './Trial'
import { Declarations } from '../tools/Tools'

function Register({ close, departments }: { close: () => void; departments: string[] }) {
  const [busy, setBusy] = useState(false),
    [error, fail] = useState<unknown>()
  const nav = useNavigate()
  async function submit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if (busy) return
    const body = Object.fromEntries(
      [...new FormData(e.currentTarget)].map(([k, v]) => [k, String(v).trim()]),
    )
    if (!body.name || !body.departmentId) return fail('请填写名称和部门 ID。')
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
          名称
          <input autoFocus name="name" required maxLength={128} placeholder="填写便于识别的名称" />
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
        <p>注册后将分配独立 ID。请核对部门归属，完成版本发布后才可调用。</p>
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
    state = params.get('state') || ''
  const departments = [...new Set(data.agents.map((a) => a.departmentId).filter(Boolean))].sort()
  const items = data.agents.filter(
    (a) =>
      (!dept || a.departmentId === dept) &&
      [a.name, a.agentId, a.departmentId].some((s) =>
        s?.toLowerCase().includes(search.trim().toLowerCase()),
      ),
  )
  const filtered = items
    .filter((a) => !state || agentState(a) === state)
    .sort((a, b) => b.updatedAt.localeCompare(a.updatedAt))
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
  const states = ['', 'ready', 'draft', 'disabled']
  if (state === 'offline' || data.agents.some((a) => agentState(a) === 'offline')) states.push('offline')
  return (
    <>
      <Title title="Agent 目录" note="管理各部门的 Agent、发布版本与接入方式。">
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
          <p>只需名称和部门 ID，就能开始注册。</p>
          <ol>
            <li>
              <Plus />
              <div>
                <h3>申请 ID</h3>
                <p>由 Keel 分配唯一的 Agent ID。</p>
              </div>
            </li>
            <li>
              <Rocket />
              <div>
                <h3>发布版本</h3>
                <p>选择模型接入方式和工具。</p>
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
            <div className="tabs" aria-label="按状态筛选">
              {states.map((s) => (
                <button key={s} aria-pressed={s === state} onClick={() => filter('state', s)}>
                  {s ? agentLabels[s as keyof typeof agentLabels] : '全部'}
                  <span>{items.filter((a) => !s || agentState(a) === s).length}</span>
                </button>
              ))}
            </div>
            <div className="filters">
              <div className="field">
                <Search />
                <input
                  type="search"
                  placeholder="搜索名称、ID 或部门"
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
                    <th>状态</th>
                    <th>接入方式</th>
                    <th>最近更新</th>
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
                              to={{ pathname: '/agents/' + enc(a.agentId), search: params.toString() }}
                            >
                              {a.name}
                            </Link>
                            <Id value={a.agentId} short />
                          </div>
                        </div>
                      </td>
                      <td>{a.departmentId || '—'}</td>
                      <td>
                        <Badge agent={a} />
                      </td>
                      <td>{binding(a.manifest)}</td>
                      <td title={a.updatedAt}>{date(a.updatedAt)}</td>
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
  const m = a.manifest,
    base = '/agents/' + enc(a.agentId),
    enabled = a.status === 'ENABLED'
  const { state } = useLocation()
  const [tab, select] = useState(state?.trial ? 'trial' : 'config')
  const releases = data.auditLogs.filter(
    (l) => l.targetType === 'RELEASE' && l.action === 'ACTIVATE' && l.detail === a.agentId,
  )
  return (
    <>
      <div className="row split title">
        <div className="agent-cell big">
          <Emblem name={a.name} />
          <div>
            <div className="row">
              <h1>{a.name}</h1>
              <Badge agent={a} />
            </div>
            <Id value={a.agentId} />
          </div>
        </div>
        <div className="row">
          <Action
            danger={enabled}
            details={
              enabled
                ? '停用「' + a.name + '」后将拒绝新调用。当前版本绑定会保留。'
                : '重新启用「' + a.name + '」。只有就绪版本可被调用。'
            }
            run={() =>
              api('/admin' + base + '/status', 'PATCH', { status: enabled ? 'DISABLED' : 'ENABLED' })
            }
          >
            {enabled ? '停用' : '启用'}
          </Action>
          <Link className="button primary" to={base + '/releases/new'}>
            <Rocket />
            {a.releaseId ? '发布新版本' : '发布首个版本'}
          </Link>
        </div>
      </div>
      <div className="columns detail">
        <section className="panel card">
          <h2>
            <Layers3 />
            基本信息
          </h2>
          <dl className="facts">
            <dt>所属部门</dt>
            <dd>
              <Link title="管理部门接入" to="/access" state={{ departmentId: a.departmentId }}>
                {a.departmentId}
              </Link>
            </dd>
            <dt>更新时间</dt>
            <dd>{date(a.updatedAt)}</dd>
            <dt>描述</dt>
            <dd>{a.description || '暂无描述'}</dd>
            <dt>版本绑定</dt>
            <dd>
              {!a.releaseId ? (
                '未绑定'
              ) : (
                <Link className="version-link" title={a.releaseId} to={'/releases/' + enc(a.releaseId)}>
                  <code>
                    {a.releaseId.slice(0, 10)}…{a.releaseId.slice(-6)}
                  </code>
                  <ChevronRight />
                </Link>
              )}
            </dd>
            <dt>接入方式</dt>
            <dd>{binding(m)}</dd>
            {m?.hookAddress && (
              <>
                <dt>服务地址</dt>
                <dd>{m.hookAddress}</dd>
                <dt>服务版本</dt>
                <dd>{m.serviceVersion}</dd>
              </>
            )}
          </dl>
          {a.releaseId && (
            <Action
              danger
              details={'下线「' + a.name + '」的当前版本后将无法发起新调用，历史记录保留。'}
              run={async () => {
                await verifyBinding(a.agentId, a.releaseId)
                return api(base + '/unpublish', 'POST')
              }}
            >
              下线版本
            </Action>
          )}
        </section>
        <section className="panel">
          <div className="tabs inset">
            <button aria-pressed={tab === 'config'} onClick={() => select('config')}>
              <SlidersHorizontal />
              当前配置
            </button>
            <button aria-pressed={tab === 'trial'} onClick={() => select('trial')}>
              <Terminal />
              调用验证
            </button>
            <button aria-pressed={tab === 'history'} onClick={() => select('history')}>
              <History />
              版本记录
            </button>
          </div>
          <div className="card" hidden={tab !== 'config'}>
            {!m ? (
              <Empty title={a.releaseId ? '当前版本未就绪' : '等待首次发布'}>
                <p>发布配置后，可在此核对工具并发起调用。</p>
              </Empty>
            ) : (
              <>
                <dl className="facts">
                  <dt>模型调用</dt>
                  <dd>
                    {m.localHooks || m.hookAddress ? '由 Hook 接管或沿用基座模型' : '基座默认模型'}
                  </dd>
                  <dt>循环上限</dt>
                  <dd>{a.maxToolSteps} 步</dd>
                  <dt>记忆提案</dt>
                  <dd>{m.config.enableMemoryProposals ? '开启' : '关闭'}</dd>
                  <dt>脚本沙箱</dt>
                  <dd>{m.config.sandboxShell ? '开启' : '关闭'}</dd>
                </dl>
                <h3>系统提示词</h3>
                <pre className="snippet">{m.config.systemPrompt || '未设置'}</pre>
                <h3>
                  <Wrench />
                  工具声明
                </h3>
                <Declarations manifest={m} />
              </>
            )}
          </div>
          {tab === 'history' && (
            <div className="card stack">
              <p>最近 100 条审计中的成功发布。更早的版本可在「版本发布」中按发布 ID 查询。</p>
              {releases.map((l) => (
                <div className="row split item" key={l.id}>
                  <div>
                    <Link to={'/releases/' + enc(l.targetId)}>
                      <code>{l.targetId}</code>
                    </Link>
                    <small>
                      {l.actor} · {date(l.createTime)}
                    </small>
                  </div>
                  {a.releaseId === l.targetId && <span className="badge ready">当前绑定</span>}
                </div>
              ))}
              {!releases.length && <Empty title="近期没有成功发布" />}
            </div>
          )}
          <div className="card" hidden={tab !== 'trial'}>
            {agentState(a) === 'ready' ? (
              <Trial key={a.releaseId} agent={a} sessions={data.recentSessions} />
            ) : (
              <Empty title="暂不可调用">
                <p>请先启用 Agent 并发布可用版本。</p>
              </Empty>
            )}
          </div>
        </section>
      </div>
    </>
  )
}
