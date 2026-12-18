import { useState } from 'react'
import type { Fact, Memory, Proposal } from '../../api/types'
import { api, ApiError, enc, message } from '../../api/http'
import { Dialog, ErrorText } from '../../ui/Common'

export type Change =
  { kind: 'add' } | { kind: 'edit' | 'delete'; fact: Fact } | { kind: 'approve'; fact: Proposal }

export function Comparison({ before, after }: { before?: string; after?: string }) {
  return (
    <div className="comparison">
      <div>
        <small>当前值</small>
        <pre>{before ?? '未设置'}</pre>
      </div>
      <div className={after == null ? 'removal' : 'replacement'}>
        <small>{after == null ? '删除后' : '新值'}</small>
        <pre>{after ?? '移除此条事实'}</pre>
      </div>
    </div>
  )
}

const titles = { add: '添加事实', edit: '编辑事实', delete: '删除事实', approve: '确认候选' }
const path = '/admin/memory'

type Props = {
  change: Change
  memory: Memory
  blocked: boolean
  reload: () => Promise<unknown>
  close: () => void
  saved: (next: Memory) => void
}

export function ChangeDialog({ change, memory: m, blocked, reload, close, saved }: Props) {
  const kind = change.kind
  const editing = kind === 'add' || kind === 'edit'
  const [draft, edit] = useState<Fact>(kind === 'add' ? { key: '', value: '' } : change.fact)
  const [review, setReview] = useState(!editing)
  const [expected, setExpected] = useState(m.revision)
  const [busy, wait] = useState(false)
  const [error, fail] = useState('')
  const key = kind === 'add' ? draft.key.trim() : draft.key
  const value = kind === 'delete' ? undefined : draft.value
  const before = m.facts.find((f) => f.key === key)?.value
  const duplicate = kind === 'add' && before != null
  const changed = m.revision !== expected
  const invalid =
    blocked || busy || !key || duplicate || (editing && (!value?.trim() || value === before))
  const title = review && editing ? '确认保存事实' : titles[kind]
  function back() {
    if (busy) return
    if (review && editing) {
      setReview(false)
      fail('')
    } else close()
  }

  async function submit() {
    if (invalid || changed) return
    wait(true)
    fail('')
    try {
      const scope = m.scope
      const next =
        change.kind === 'approve'
          ? await api<Memory>(path + '/confirm', 'POST', {
              scope,
              conversationId: change.fact.conversationId,
              requestId: change.fact.requestId,
            })
          : kind === 'delete'
            ? await api<Memory>(
                path + '?scope=' + enc(scope) + '&key=' + enc(key) + '&expected=' + expected,
                'DELETE',
              )
            : await api<Memory>(path, 'PUT', { scope, expected, key, value })
      saved(next)
    } catch (e) {
      if (e instanceof ApiError && e.status === 409) {
        await reload()
        if (editing) setReview(false)
        else fail('记忆版本已变化，请关闭窗口并重新选择。')
      } else fail(message(e))
    } finally {
      wait(false)
    }
  }
  return (
    <Dialog title={title} close={back}>
      <div className="change-target">
        <strong>{m.label}</strong>
        <small>r{m.revision}</small>
      </div>
      {changed && editing && (
        <p role="alert">
          版本冲突。记忆已从 r{expected} 更新到 r{m.revision}，草稿已保留。请对照最新值重新核对。
        </p>
      )}
      {blocked && !busy && <p className="warning">正在核对版本或数据读取失败。请刷新后再提交。</p>}
      {review ? (
        <div className="change-review">
          <strong>{key}</strong>
          <Comparison before={before} after={value} />
          {m.pendingProposals.length > (kind === 'approve' ? 1 : 0) && (
            <p className="warning">
              保存后记忆版本会更新，{kind === 'approve' ? '同一版本的其他候选' : '当前版本的待确认候选'}
              将失效。
            </p>
          )}
        </div>
      ) : (
        <div className="stack editor">
          <label>
            事实名称
            <input
              maxLength={100}
              readOnly={kind !== 'add'}
              value={draft.key}
              onChange={(e) => edit({ ...draft, key: e.target.value })}
              placeholder="输入名称"
            />
          </label>
          {duplicate && <p role="alert">名称已存在，请编辑原事实。</p>}
          <label>
            事实内容
            <textarea
              maxLength={500}
              value={draft.value}
              onChange={(e) => edit({ ...draft, value: e.target.value })}
              placeholder="输入需要长期保留的内容"
            />
          </label>
          <small className="count">{draft.value.length} / 500</small>
          {changed && <Comparison before={before} after={value} />}
        </div>
      )}
      <ErrorText value={error} />
      <div className="row end actions">
        <button disabled={busy} onClick={back}>
          {review && editing ? '返回修改' : '取消'}
        </button>
        {review ? (
          <button
            className={kind === 'delete' ? 'danger solid' : 'primary'}
            disabled={invalid || changed}
            onClick={submit}
          >
            {busy
              ? '正在提交…'
              : kind === 'delete'
                ? '确认删除'
                : kind === 'approve'
                  ? '确认候选'
                  : '确认保存'}
          </button>
        ) : (
          <button
            className="primary"
            disabled={invalid}
            onClick={() => {
              setExpected(m.revision)
              fail('')
              setReview(true)
            }}
          >
            核对变更
          </button>
        )}
      </div>
    </Dialog>
  )
}
