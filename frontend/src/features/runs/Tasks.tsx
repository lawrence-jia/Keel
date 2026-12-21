import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { ChartNoAxesGantt, ChevronLeft, ChevronRight, Square } from 'lucide-react'
import { api, date, enc, message, refresh } from '../../api/http'
import type { Agent } from '../../api/types'
import { Dialog, Empty, ErrorText, Id, State } from '../../ui/Common'

const labels = {
  ACTIVE: '全部在途',
  QUEUED: '排队中',
  RUNNING: '执行中',
  FAILED: '执行失败',
  CANCELLED: '已取消',
  TIMEOUT: '已超时',
  SUCCESS: '已成功',
  ALL: '全部状态',
}
interface Task {
  runId: string
  agentName: string
  userId: string
  status: keyof typeof labels
  createdAt: string
  elapsedMs: number
  errorCode?: string
  errorMessage?: string
}
interface Page {
  queued: number
  running: number
  tasks: Task[]
  more: boolean
}
function duration(ms: number) {
  if (ms < 1000) return ms + ' ms'
  if (ms < 60000) return (ms / 1000).toFixed(1) + ' 秒'
  return Math.floor(ms / 60000) + ' 分 ' + (Math.floor(ms / 1000) % 60) + ' 秒'
}

export default function Tasks({ agents, open }: { agents: Agent[]; open: (id: string) => void }) {
  const [status, filter] = useState('ACTIVE')
  const [agent, choose] = useState('')
  const [offset, page] = useState(0)
  const [target, select] = useState<Task>()
  const [pending, setPending] = useState(false)
  const [error, fail] = useState('')
  const [notice, notify] = useState('')
  const path = '/admin/tasks?status=' + status + '&agentId=' + enc(agent) + '&offset=' + offset
  const q = useQuery({
    queryKey: [path],
    queryFn: ({ signal }) => api<Page>(path, 'GET', undefined, signal),
    staleTime: 0,
    refetchInterval: 3000,
  })
  const data = q.data
  async function cancel() {
    if (!target || pending) return
    setPending(true)
    try {
      await api('/agent/stop?taskId=' + enc(target.runId), 'POST')
      select(undefined)
      notify('已发送取消请求，结果可在“已取消”中核对。')
      await refresh('/admin/tasks')
    } catch (e) {
      fail(message(e))
    } finally {
      setPending(false)
    }
  }
  return (
    <>
      <div className="row controls task-controls">
        <select
          aria-label="任务状态"
          value={status}
          onChange={(e) => {
            filter(e.target.value)
            page(0)
            notify('')
          }}
        >
          {Object.entries(labels).map(([key, label]) => (
            <option key={key} value={key}>
              {label}
            </option>
          ))}
        </select>
        <select
          aria-label="筛选 Agent"
          value={agent}
          onChange={(e) => {
            choose(e.target.value)
            page(0)
            notify('')
          }}
        >
          <option value="">全部 Agent</option>
          {agents.map((a) => (
            <option key={a.agentId} value={a.agentId}>
              {a.name} · {a.departmentId}
            </option>
          ))}
        </select>
        {data && (
          <small>
            全平台执行中 <b>{data.running}</b>，排队 <b>{data.queued}</b> · 每 3 秒更新
          </small>
        )}
      </div>
      {notice && (
        <p className="task-notice" role="status">
          {notice}
        </p>
      )}
      <State q={q} />
      {data?.tasks.map((task) => {
        const active = ['RUNNING', 'QUEUED'].includes(task.status)
        const bad = ['FAILED', 'TIMEOUT'].includes(task.status)
        return (
          <article className="task-row" key={task.runId}>
            <span
              className={
                'badge ' +
                (bad ? 'offline' : task.status === 'SUCCESS' ? 'ready' : active ? 'inflight' : '')
              }
            >
              {labels[task.status]}
            </span>
            <div className="task-agent">
              <strong>{task.agentName}</strong> <small>{task.userId}</small>
              <Id value={task.runId} short />
              {bad && <p>{task.errorMessage || task.errorCode || '请查看运行事件'}</p>}
            </div>
            <div className="task-clock">
              <span>{duration(task.elapsedMs)}</span>
              <small>{date(task.createdAt)} 提交</small>
            </div>
            <div className="row task-actions">
              <button onClick={() => open(task.runId)}>
                <ChartNoAxesGantt />
                运行事件
              </button>
              {active && (
                <button
                  className="danger"
                  onClick={() => {
                    select(task)
                    fail('')
                    notify('')
                  }}
                >
                  <Square />
                  取消任务
                </button>
              )}
            </div>
          </article>
        )
      })}
      {data && !data.tasks.length && (
        <Empty title={offset ? '本页已无任务' : '暂无符合条件的任务'}>
          <p>
            {offset ? '任务状态可能已变化，请返回上一页。' : '可切换任务状态或选择其他 Agent。'}
          </p>
        </Empty>
      )}
      {data && (
        <div className="row split foot">
          <span>
            第 {offset / 50 + 1} 页，共显示 {data.tasks.length} 条
          </span>
          {(offset > 0 || data.more) && (
            <div className="row">
              <button disabled={!offset} onClick={() => page(offset - 50)}>
                <ChevronLeft />
                上一页
              </button>
              <button disabled={!data.more} onClick={() => page(offset + 50)}>
                下一页
                <ChevronRight />
              </button>
            </div>
          )}
        </div>
      )}
      {target && (
        <Dialog
          title="取消这次任务？"
          close={() => {
            if (!pending) select(undefined)
          }}
        >
          <div className="stack">
            <strong>
              {target.agentName} · {target.userId}
            </strong>
            <Id value={target.runId} />
            <p>取消后，该任务无法继续。已发出的外部工具操作仍可能完成。已结束的任务不受影响。</p>
            <ErrorText value={error} />
            <div className="row end">
              <button disabled={pending} onClick={() => select(undefined)}>
                返回
              </button>
              <button disabled={pending} className="danger solid" onClick={cancel}>
                {pending ? '正在取消…' : '确认取消任务'}
              </button>
            </div>
          </div>
        </Dialog>
      )}
    </>
  )
}
