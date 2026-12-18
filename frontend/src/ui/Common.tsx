import { useEffect, useRef, useState, type ReactNode } from 'react'
import { useIsFetching } from '@tanstack/react-query'
import {
  Copy,
  Check,
  RotateCw,
  X,
  AlertCircle,
  Compass,
  LoaderCircle,
  Sailboat,
  Ship,
  Radar,
  Anchor,
  Waves,
} from 'lucide-react'
import { message, refresh } from '../api/http'
import { agentLabels, agentState, type Agent } from '../api/types'

export function Logo() {
  return (
    <strong className="logo">
      <img src="/keel.svg" alt="" />
      Keel
    </strong>
  )
}
export function Emblem({ name }: { name: string }) {
  const i = Array.from(name).reduce((n, c) => n + c.charCodeAt(0), 0) % 5
  const Icon = [Sailboat, Ship, Radar, Anchor, Waves][i]
  return (
    <span className={'emblem tone-' + i}>
      <Icon />
    </span>
  )
}
export function Badge({ agent }: { agent: Agent }) {
  const state = agentState(agent)
  return <span className={'badge ' + state}>{agentLabels[state]}</span>
}
export function Dialog({
  wide = false,
  title,
  close,
  children,
}: {
  wide?: boolean
  title: string
  close: () => void
  children: ReactNode
}) {
  const ref = useRef<HTMLDialogElement>(null)
  useEffect(() => {
    const d = ref.current!
    d.showModal()
    return () => d.close()
  }, [])
  return (
    <dialog
      className={wide ? 'wide' : undefined}
      aria-label={title}
      ref={ref}
      onCancel={(e) => {
        e.preventDefault()
        close()
      }}
    >
      <div className="row split dialog-head">
        <h2>{title}</h2>
        <button className="icon" type="button" aria-label="关闭" onClick={close}>
          <X />
        </button>
      </div>
      {children}
    </dialog>
  )
}

export function Action({
  children,
  details,
  run,
  danger = false,
  disabled = false,
  confirm,
}: {
  children: ReactNode
  details: ReactNode
  run: () => Promise<unknown>
  danger?: boolean
  disabled?: boolean
  confirm?: string
}) {
  const [open, show] = useState(false),
    [busy, set] = useState(false),
    [error, fail] = useState('')
  async function submit() {
    if (busy) return
    set(true)
    try {
      await run()
      await refresh('/')
      show(false)
    } catch (e) {
      fail(message(e))
    } finally {
      set(false)
    }
  }
  const label =
    confirm ??
    (typeof children === 'string'
      ? children.startsWith('确认')
        ? children
        : '确认' + children
      : '确认变更')
  return (
    <>
      <button
        type="button"
        className={danger ? 'danger' : 'primary'}
        disabled={disabled || busy}
        onClick={() => {
          fail('')
          show(true)
        }}
      >
        {children}
      </button>
      {open && (
        <Dialog title={label} close={() => !busy && show(false)}>
          <div className="review">{details}</div>
          <ErrorText value={error} />
          <div className="row end actions">
            <button disabled={busy} onClick={() => show(false)}>
              {error ? '返回' : '取消'}
            </button>
            <button
              className={danger ? 'danger solid' : 'primary'}
              disabled={busy || !!error}
              onClick={submit}
            >
              {busy ? '提交中…' : label}
            </button>
          </div>
        </Dialog>
      )}
    </>
  )
}
export function Id({ value, short = false }: { value: string; short?: boolean }) {
  const [result, set] = useState('')
  return (
    <span className="id">
      <code title={value}>
        {short && value.length > 23 ? value.slice(0, 12) + '…' + value.slice(-6) : value}
      </code>
      <button
        type="button"
        title={'复制 ' + value}
        aria-label={'复制 ' + value}
        className="icon"
        onClick={async () => {
          try {
            await navigator.clipboard.writeText(value)
            set('已复制')
          } catch {
            set('复制失败')
          }
          setTimeout(() => set(''), 1600)
        }}
      >
        {result === '已复制' ? <Check /> : <Copy />}
        {result && <span role="status">{result}</span>}
      </button>
    </span>
  )
}
export function ErrorText({ value }: { value: unknown }) {
  return value ? (
    <p role="alert">
      <AlertCircle />
      {typeof value === 'string' ? value : message(value)}
    </p>
  ) : null
}
export function State({ q }: { q: { isLoading: boolean; error: unknown; refetch: () => unknown } }) {
  return q.isLoading ? (
    <div className="row loading" role="status">
      <LoaderCircle className="spin" />
      正在读取…
    </div>
  ) : q.error ? (
    <div className="row">
      <ErrorText value={q.error} />
      <button onClick={() => q.refetch()}>重新读取</button>
    </div>
  ) : null
}
export function Title({
  title,
  note,
  children,
}: {
  title: ReactNode
  note?: string
  children?: ReactNode
}) {
  const busy = useIsFetching() > 0
  return (
    <div className="row split title">
      <div>
        <h1>{title}</h1>
        {note && <p>{note}</p>}
      </div>
      <div className="row">
        <button onClick={() => refresh('/')} aria-label="刷新数据" title="刷新数据" disabled={busy}>
          <RotateCw className={busy ? 'spin' : ''} />
          <span className="refresh-label">刷新</span>
        </button>
        {children}
      </div>
    </div>
  )
}
export function Empty({ title, children }: { title: string; children?: ReactNode }) {
  return (
    <div className="empty">
      <Compass />
      <h3>{title}</h3>
      {children}
    </div>
  )
}
