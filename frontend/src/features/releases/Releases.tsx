import { useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { Search, History, GitBranch } from 'lucide-react'
import type { Registry, Release } from '../../api/types'
import { api, enc, date, useData, verifyBinding } from '../../api/http'
import { Title, Action, Id, State, ErrorText, Empty } from '../../ui/Common'

export default function Releases({ data }: { data: Registry }) {
  const { id } = useParams(),
    nav = useNavigate()
  const [value, set] = useState('')
  const q = useData<Release>('/releases/' + enc(id || ''), !!id)
  const r = q.data
  const logs = data.auditLogs.filter((l) => l.targetType === 'RELEASE' && l.action === 'ACTIVATE')
  const names = new Map(data.agents.map((a) => [a.agentId, a.name]))
  const current = new Set(data.agents.map((a) => a.releaseId))
  return (
    <>
      <Title title="版本发布" note="查询发布结果，核对当前绑定或回滚到历史版本。" />
      <form
        className="row toolbar"
        onSubmit={(e) => {
          e.preventDefault()
          if (value.trim()) nav('/releases/' + enc(value.trim()))
        }}
      >
        <div className="field">
          <Search />
          <input
            value={value}
            onChange={(e) => set(e.target.value)}
            aria-label="发布 ID"
            placeholder="输入发布 ID"
          />
        </div>
        <button className="primary" disabled={!value.trim()}>
          查询发布
        </button>
      </form>
      <div className="stack">
        <State q={q} />
        {r && (
          <section className="panel card stack">
            <div className="row split">
              <h2>
                <GitBranch />
                发布详情
              </h2>
              <span className={'badge ' + (r.status === 'FAILED' ? 'offline' : r.active ? 'ready' : '')}>
                {r.status === 'FAILED'
                  ? '发布失败'
                  : r.active
                    ? '当前绑定'
                    : r.status === 'READY'
                      ? '历史版本'
                      : r.status}
              </span>
            </div>
            <dl className="facts">
              <dt>发布 ID</dt>
              <dd>
                <Id value={r.releaseId} />
              </dd>
              <dt>环境</dt>
              <dd>{r.environment}</dd>
              {r.serviceVersion && (
                <>
                  <dt>服务版本</dt>
                  <dd>{r.serviceVersion}</dd>
                </>
              )}
            </dl>
            <ErrorText value={r.error} />
            {r.agentIds.map((a) => {
              const agent = data.agents.find((item) => item.agentId === a)
              return (
                <div key={a} className="review">
                  <Link to={'/agents/' + enc(a)}>{agent?.name || a}</Link>
                  {r.active && agent && (
                    <div className="row split">
                      <p className="version-note">
                        {agent.status !== 'ENABLED'
                          ? 'Agent 已停用，请先启用。'
                          : r.serviceVersion
                            ? '版本已绑定。实际调用时才会发现远程 Hook 并校验工具。'
                            : '版本已绑定，可发起一次真实调用。'}
                      </p>
                      {agent.online && agent.releaseId === r.releaseId && agent.status === 'ENABLED' && (
                        <Link
                          className="button primary"
                          to={'/agents/' + enc(a)}
                          state={{ trial: true }}
                        >
                          调用验证
                        </Link>
                      )}
                    </div>
                  )}
                  {r.status === 'FAILED' && agent && (
                    <Link to={'/agents/' + enc(a) + '/releases/new'}>重新配置</Link>
                  )}
                  {!r.active && (
                    <span>
                      当前绑定 ·{' '}
                      {agent?.releaseId ? (
                        <Link to={'/releases/' + enc(agent.releaseId)}>{agent.releaseId}</Link>
                      ) : (
                        '未绑定版本'
                      )}
                    </span>
                  )}
                </div>
              )
            })}
            {r.status === 'READY' && r.agentIds.length > 0 && !r.active && (
              <div className="row end">
                <Action
                  details={
                    '在 ' +
                    r.environment +
                    ' 重新发布此版本，将替换 ' +
                    r.agentIds.map((a) => names.get(a) || a).join('、') +
                    ' 的当前绑定。'
                  }
                  run={async () => {
                    for (const id of r.agentIds)
                      await verifyBinding(id, data.agents.find((a) => a.agentId === id)?.releaseId)
                    const next = await api<Release>(
                      '/releases/' + enc(r.releaseId) + '/rollback',
                      'POST',
                    )
                    nav('/releases/' + enc(next.releaseId))
                  }}
                >
                  回滚至此版
                </Action>
              </div>
            )}
          </section>
        )}
        <section className="panel card">
          <h2>
            <History />
            近期成功发布
          </h2>
          {logs.map((l) => (
            <div className="row split item" key={l.id}>
              <div>
                <strong>{names.get(l.detail) || l.detail}</strong>
                <Link className="text" to={'/releases/' + enc(l.targetId)}>
                  <code>{l.targetId}</code>
                </Link>
              </div>
              <span className={'badge ' + (current.has(l.targetId) ? 'ready' : '')}>
                {current.has(l.targetId) ? '当前绑定' : '历史版本'}
              </span>
              <small>
                {l.actor} · {date(l.createTime)}
              </small>
            </div>
          ))}
          {!logs.length && (
            <Empty title="近期审计中还没有成功发布">
              <Link to="/agents">前往 Agent 目录</Link>
            </Empty>
          )}
        </section>
      </div>
    </>
  )
}
