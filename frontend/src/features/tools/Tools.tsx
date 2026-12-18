import { Link } from 'react-router-dom'
import { useState } from 'react'
import { Search } from 'lucide-react'
import { type Registry, type Manifest, binding } from '../../api/types'
import { Title, Badge, Emblem, Empty } from '../../ui/Common'
import { enc } from '../../api/http'

function tools(m: Manifest) {
  return [
    ...m.tools.map((t) => ({ ...t, source: '部门工具' })),
    ...(m.config.enableMemoryProposals
      ? [
          {
            name: 'propose_memory',
            description: '生成记忆提案，确认后写入长期事实。',
            source: '基座工具',
          },
        ]
      : []),
    ...(m.config.sandboxShell
      ? [{ name: 'sandbox_shell', description: '在按需分配的隔离容器中运行脚本。', source: '基座工具' }]
      : []),
  ]
}
export function Declarations({ manifest }: { manifest: Manifest }) {
  const list = tools(manifest)
  return list.length ? (
    <>
      {list.map((t) => (
        <details key={t.name}>
          <summary>
            <span className="text">{t.name}</span>
            <small>{t.source}</small>
          </summary>
          <p>{t.description}</p>
          {'inputSchema' in t && <pre className="snippet">{JSON.stringify(t.inputSchema, null, 2)}</pre>}
        </details>
      ))}
    </>
  ) : (
    <p>当前版本未声明工具。</p>
  )
}
export default function Tools({ data }: { data: Registry }) {
  const [query, search] = useState('')
  const entries = data.agents.flatMap((a) =>
    a.manifest && tools(a.manifest).length ? [{ agent: a, manifest: a.manifest }] : [],
  )
  const filtered = entries.filter(({ agent: a, manifest: m }) =>
    [a.name, a.agentId, a.departmentId, ...tools(m).map((t) => t.name)]
      .join(' ')
      .toLowerCase()
      .includes(query.toLowerCase().trim()),
  )
  return (
    <>
      <Title title="工具清单" note="按 Agent 查看当前发布版本声明的部门工具和基座工具。" />
      <div className="field toolbar">
        <Search />
        <input
          type="search"
          aria-label="搜索工具"
          placeholder="搜索工具、Agent 或部门"
          value={query}
          onChange={(e) => search(e.target.value)}
        />
      </div>
      <div className="grid-cards">
        {filtered.map(({ agent: a, manifest: m }) => (
          <section className="panel card" key={a.agentId}>
            <div className="row split">
              <div className="agent-cell">
                <Emblem name={a.name} />
                <div>
                  <Link to={'/agents/' + enc(a.agentId)}>{a.name}</Link>
                  <small>
                    {binding(m)} · {a.departmentId}
                  </small>
                </div>
              </div>
              <Badge agent={a} />
            </div>
            <Declarations manifest={m} />
          </section>
        ))}
      </div>
      {!filtered.length && (
        <section className="panel">
          <Empty title={entries.length ? '没有匹配的工具' : '还没有工具声明'}>
            {entries.length ? (
              <button onClick={() => search('')}>清除搜索</button>
            ) : (
              <Link to="/agents">前往 Agent 目录发布配置</Link>
            )}
          </Empty>
        </section>
      )}
    </>
  )
}
