import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { ChartNoAxesGantt, RotateCw } from 'lucide-react'
import { api, enc } from '../../api/http'
import { Dialog, Id, State, Empty } from '../../ui/Common'
import { type Trace, stages, traceSummary, isFailure, interval, terminal } from './trace'

export function EventButton({ id }: { id: string }) {
  const [open, set] = useState(false)
  return (
    <>
      <button onClick={() => set(true)}>
        <ChartNoAxesGantt />
        运行事件
      </button>
      {open && <EventDialog id={id} close={() => set(false)} />}
    </>
  )
}

export function EventDialog({ id, close }: { id: string; close: () => void }) {
  const path = '/agent/runs/' + enc(id) + '/events'
  const q = useQuery({
    queryKey: [path],
    queryFn: ({ signal }) => api<Trace[]>(path, 'GET', undefined, signal),
    staleTime: 0,
    // A completed answer can precede the last batch of telemetry.
    refetchInterval: ({ state }) =>
      !state.error && state.dataUpdateCount < 4 && !state.data?.some(terminal) ? 750 : false,
  })
  const events = q.data ?? []
  const first = events[0]
  return (
    <Dialog title="运行事件" close={close} wide>
      <div className="row split event-head">
        <div>
          <small>任务 ID</small> <Id value={id} />
        </div>
        <button disabled={q.isFetching} onClick={() => q.refetch()}>
          <RotateCw className={q.isFetching ? 'spin' : ''} />
          更新事件
        </button>
      </div>
      <State q={q} />
      {first ? (
        <Waterfall events={events} />
      ) : (
        q.data && (
          <Empty title="暂未读取到事件">
            <p>事件异步写入，可稍后手动更新。</p>
          </Empty>
        )
      )}
      {first && (
        <div className="row event-ids">
          {first.trace_id && (
            <div>
              <small>Trace ID</small> <Id value={first.trace_id} />
            </div>
          )}
        </div>
      )}
    </Dialog>
  )
}

function Waterfall({ events }: { events: Trace[] }) {
  const { end, total, elapsed, longest, failures } = traceSummary(events)
  const first = events.find((e) => e.kind === 'FIRST_OUTPUT')?.duration_ms
  const [onlyErrors, filter] = useState(false)
  const errors = !!failures.length && onlyErrors
  const tone = end?.kind === 'RUN_SUCCESS' ? 'ready' : end && isFailure(end) ? 'offline' : ''
  return (
    <>
      <div className="row trace-stats">
        <span className={'badge ' + tone}>{end ? stages[end.kind] : '未收到结束事件'}</span>
        {first != null && (
          <span>
            首字延迟 <b>{first} ms</b>
          </span>
        )}
        {total != null && (
          <span>
            总耗时 <b>{total} ms</b>
          </span>
        )}
        <span>
          已记录 <b>{events.length}</b> 个事件
        </span>
        {longest && (
          <span>
            最耗时{' '}
            <b>
              {longest.step >= 0 && '第 ' + (longest.step + 1) + ' 步 '}
              {longest.tool ||
                longest.hook ||
                (longest.kind.startsWith('MODEL_')
                  ? '模型调用'
                  : stages[longest.kind] || longest.kind)}{' '}
              · {longest.duration_ms} ms
            </b>
          </span>
        )}
        {!!failures.length && (
          <button aria-pressed={errors} onClick={() => filter(!errors)}>
            {errors ? '显示全部' : '只看异常'}（{failures.length}）
          </button>
        )}
      </div>
      <div className="waterfall">
        <div className="scale">
          <span>事件</span>
          <span>
            {elapsed > 0 && (
              <>
                <span>0</span>
                <span>{elapsed / 2}</span>
                <span>{elapsed} ms</span>
              </>
            )}
          </span>
          <span>耗时</span>
        </div>
        {(errors ? failures : events).map((e) => {
          const position = interval(e, elapsed)
          const details = [
            e.tool,
            e.hook,
            e.action,
            e.model_source === 'default'
              ? '默认模型'
              : e.model_source === 'department'
                ? '部门模型'
                : e.model_source,
          ].filter(Boolean)
          const tokens = (e.input_tokens ?? 0) + (e.output_tokens ?? 0)
          return (
            <details
              className="event"
              key={e.sequence}
              data-tone={isFailure(e) ? 'error' : e.kind.split('_')[0]}
            >
              <summary>
                <div>
                  <strong>{stages[e.kind] || e.kind}</strong>
                  {e.step >= 0 && !e.kind.startsWith('RUN_') && <small>第 {e.step + 1} 步</small>}
                  {details.length > 0 && (
                    <small className="event-desc">{details.join(' · ')}</small>
                  )}
                </div>
                <span className="track" aria-hidden="true">
                  {position && (
                    <i
                      style={position}
                      className={e.duration_ms && e.kind !== 'FIRST_OUTPUT' ? 'bar' : 'point'}
                    />
                  )}
                </span>
                <span className="ms">{e.duration_ms != null ? e.duration_ms + ' ms' : '—'}</span>
              </summary>
              <div className="row event-meta">
                <code>{e.kind}</code>
                {(!terminal(e) || e.elapsed_ms > 0) && <span>距开始 {e.elapsed_ms} ms</span>}
                {tokens > 0 && (
                  <span>
                    输入 {e.input_tokens ?? 0} / 输出 {e.output_tokens ?? 0} tokens
                  </span>
                )}
              </div>
            </details>
          )
        })}
      </div>
      <small className="key-hint">
        圆点表示事件发生的时刻，横条表示实测耗时。展开可查看事件详情。
      </small>
    </>
  )
}
