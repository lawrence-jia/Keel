import { useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import {
  ArrowLeft,
  Layers3,
  Rocket,
  KeyRound,
  SlidersHorizontal,
  Boxes,
  Network,
  Cpu,
} from 'lucide-react'
import { binding, type Release, type Registry, type Manifest } from '../../api/types'
import { api, enc, useData, message, verifyBinding } from '../../api/http'
import { Action, Id, Empty, State } from '../../ui/Common'
import { AccessDialog, HookFields } from '../access/Access'
import { draftFrom, prepare, modes, type Draft, type Mode } from './manifest'

const icons = { default: Boxes, local: Cpu, remote: Network }
const notes = {
  default: '使用基座模型和内置能力，无需部署 Hook 服务。',
  local: '同 JVM 实现须随 Keel 部署。发布时会按 Agent ID 检查本地实现和工具。',
  remote: '发布时检查地址和回调凭证。实际能力在运行时通过 gRPC 发现，发布后请验证调用。',
}

export default function Publish({ data }: { data: Registry }) {
  const { id } = useParams(),
    nav = useNavigate()
  const a = data.agents.find((a) => a.agentId === id)
  const [original] = useState(a?.releaseId)
  const m = a?.manifest ?? null
  const [d, set] = useState(() => draftFrom(m))
  const [failure, fail] = useState<Release>()
  const [saved, setSaved] = useState('')
  const [callback, show] = useState(false)
  const q = useData<Release>('/releases/' + enc(a?.releaseId || ''), !!a?.releaseId)
  if (!a)
    return (
      <Empty title="未找到 Agent">
        <Link to="/agents">返回目录</Link>
      </Empty>
    )
  const base = '/agents/' + enc(a.agentId)
  const live = q.data
  const ready =
    a.releaseId === original &&
    (!a.releaseId ||
      (!!m && live?.status === 'READY' && live.active && live.agentIds.includes(a.agentId) && !q.error))
  const update = (patch: Partial<Draft>) => set((v) => ({ ...v, ...patch }))
  const remote = d.mode === 'remote'
  const target = d.address.trim() + ' / ' + d.version.trim()
  let config: Manifest | undefined,
    issue = ''
  try {
    config = prepare(d, m)
  } catch (e) {
    issue = message(e)
  }
  async function submit() {
    if (!config || !ready || !id) return
    await verifyBinding(id, original)
    const r = await api<Release>('/releases', 'POST', {
      agentId: id,
      environment: live?.environment,
      ...config,
    })
    if (r.status === 'FAILED') {
      fail(r)
      return
    }
    nav('/releases/' + enc(r.releaseId))
  }
  return (
    <>
      <Link to={base} className="back">
        <ArrowLeft />
        返回 Agent
      </Link>
      <div className="title">
        <h1>{a.releaseId ? '发布新版本' : '发布首个版本'}</h1>
        <p>选择接入方式并核对配置。已开始的运行会继续使用原版本。</p>
      </div>
      <div className="columns publish">
        <section className="panel card">
          <h2>
            <Layers3 />
            发布目标
          </h2>
          <dl className="facts">
            <dt>名称</dt>
            <dd>{a.name}</dd>
            <dt>部门</dt>
            <dd>{a.departmentId}</dd>
            <dt>环境</dt>
            <dd>{live?.environment || '当前基座环境'}</dd>
            <dt>当前版本</dt>
            <dd>{a.releaseId ? <Id short value={a.releaseId} /> : '未发布'}</dd>
            <dt>接入方式</dt>
            <dd>
              {m && binding(m) !== modes[d.mode] ? binding(m) + ' → ' : ''}
              {modes[d.mode]}
            </dd>
            <dt>部门工具</dt>
            <dd>{config ? config.tools.length + ' 个' : '待核对'}</dd>
          </dl>
          <State q={q} />
          {!ready && !q.isLoading && (
            <p className="warning">当前绑定已变化或无法读取，请返回详情检查。</p>
          )}
          {a.status !== 'ENABLED' && <p className="warning">发布不会启用已停用的 Agent。</p>}
        </section>
        <section className="panel card">
          <h2>
            <SlidersHorizontal />
            运行配置
          </h2>
          <div className="stack">
            <div>
              <div className="modes" aria-label="接入方式">
                {(Object.keys(modes) as Mode[]).map((mode) => {
                  const Icon = icons[mode]
                  return (
                    <button key={mode} aria-pressed={d.mode === mode} onClick={() => update({ mode })}>
                      <Icon />
                      {modes[mode]}
                    </button>
                  )
                })}
              </div>
              <p className="mode-note">{notes[d.mode]}</p>
            </div>
            {remote && (
              <>
                <HookFields address={d.address} version={d.version} onChange={update} />
                <div className="row split">
                  {saved === target ? (
                    <small className="access-ok" role="status">
                      已为当前服务版本保存凭证
                    </small>
                  ) : (
                    <small>回调令牌与部门服务令牌独立。</small>
                  )}
                  <button onClick={() => show(true)} disabled={!d.address.trim() || !d.version.trim()}>
                    <KeyRound />
                    配置回调凭证
                  </button>
                </div>
              </>
            )}
            {d.mode !== 'default' && (
              <details className="tool-input" open={!!d.source}>
                <summary>
                  部门工具声明
                  <small>
                    {d.source.trim() ? (config ? config.tools.length + ' 个' : '待核对') : '可选'}
                  </small>
                </summary>
                <p>
                  填入 JSON 数组。每项需要 name、description 和 inputSchema。参数只支持
                  string、integer、number、boolean，不能开放额外属性。
                </p>
                {!d.source.trim() && (
                  <button
                    className="template"
                    onClick={() =>
                      update({
                        source: JSON.stringify(
                          [
                            {
                              name: '',
                              description: '',
                              inputSchema: { type: 'object', properties: {} },
                            },
                          ],
                          null,
                          2,
                        ),
                      })
                    }
                  >
                    插入空白模板
                  </button>
                )}
                <textarea
                  aria-label="部门工具声明"
                  spellCheck={false}
                  rows={6}
                  value={d.source}
                  onChange={(e) => update({ source: e.target.value })}
                  placeholder="留空表示不声明部门工具"
                />
              </details>
            )}
            <label>
              系统提示词（可选）
              <textarea
                rows={4}
                value={d.prompt}
                placeholder="说明 Agent 的职责与回答要求"
                onChange={(e) => update({ prompt: e.target.value })}
              />
            </label>
            <label className="check">
              <input
                type="checkbox"
                checked={d.memory}
                onChange={(e) => update({ memory: e.target.checked })}
              />
              允许生成待确认的记忆提案
            </label>
            <label className="check">
              <input
                type="checkbox"
                checked={d.sandbox}
                onChange={(e) => update({ sandbox: e.target.checked })}
              />
              允许在隔离沙箱中执行脚本
            </label>
            {issue && (
              <p className="warning" role="status">
                {issue}
              </p>
            )}
            {failure && (
              <div className="warning" role="alert">
                上次发布失败，当前绑定未变。{failure.error}{' '}
                <Link to={'/releases/' + enc(failure.releaseId)}>查看发布记录</Link>
              </div>
            )}
            <div className="row end publish-actions">
              <Link to={base} className="button">
                取消
              </Link>
              <Action
                disabled={!ready || !config || q.isFetching}
                confirm="确认发布版本"
                details={
                  <>
                    <b>
                      {a.name} · {a.departmentId}
                    </b>
                    <Id value={a.agentId} />
                    <span>
                      {modes[d.mode]}
                      {remote && ' · ' + d.address.trim() + ' · ' + d.version.trim()}
                    </span>
                    <span>
                      记忆提案{d.memory ? '开启' : '关闭'}，脚本沙箱{d.sandbox ? '开启' : '关闭'}
                    </span>
                    {!!config?.tools.length && (
                      <span>部门工具 {config.tools.map((t) => t.name).join('、')}</span>
                    )}
                    {m && (m.localHooks || m.hookAddress) && d.mode === 'default' && (
                      <p className="warning">本次发布会解除原 Hook 及部门工具绑定。</p>
                    )}
                    {a.releaseId ? '成功后替换当前版本，失败时保留原绑定。' : '成功后绑定首个版本。'}
                  </>
                }
                run={submit}
              >
                <Rocket />
                发布版本
              </Action>
            </div>
          </div>
        </section>
      </div>
      {callback && (
        <AccessDialog
          mode="callback"
          target={{
            departmentId: a.departmentId,
            hookAddress: d.address.trim(),
            serviceVersion: d.version.trim(),
          }}
          onSaved={() => {
            setSaved(target)
            fail(undefined)
          }}
          close={() => show(false)}
        />
      )}
    </>
  )
}
