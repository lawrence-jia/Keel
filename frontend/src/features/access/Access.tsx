import { useState, type FormEvent } from 'react'
import { useLocation } from 'react-router-dom'
import {
  ArrowRight,
  KeyRound,
  Cable,
  LockKeyhole,
  History,
  Copy,
  Eye,
  EyeOff,
  Check,
} from 'lucide-react'
import { api, date, enc, refresh } from '../../api/http'
import { registry, type Registry } from '../../api/types'
import { Dialog, Empty, ErrorText, Title } from '../../ui/Common'

type Mode = 'issue' | 'revoke' | 'callback' | 'credential'
const titles = {
  issue: '签发部门令牌',
  revoke: '撤销部门令牌',
  callback: '保存回调凭证',
  credential: '写入服务凭证',
}
const actions: Record<string, string> = {
  ISSUE: '签发部门令牌',
  REVOKE: '撤销部门令牌',
  PUT: '写入凭证',
  USE: '读取凭证',
}

function IssuedToken({ token }: { token: string }) {
  const [visible, show] = useState(false),
    [notice, set] = useState('')
  return (
    <>
      <p>请通过企业安全渠道交付令牌。关闭后无法再次查看。</p>
      <div className="field">
        <input
          aria-label="新部门令牌"
          readOnly
          type={visible ? 'text' : 'password'}
          value={token}
          autoComplete="off"
          onFocus={(e) => e.target.select()}
        />
        <button
          className="icon"
          aria-label={visible ? '隐藏令牌' : '显示令牌'}
          onClick={() => show(!visible)}
        >
          {visible ? <EyeOff /> : <Eye />}
        </button>
        <button
          className="icon"
          aria-label="复制令牌"
          onClick={async () => {
            try {
              await navigator.clipboard.writeText(token)
              set('已复制')
            } catch {
              set('复制失败，请手动复制')
            }
          }}
        >
          <Copy />
        </button>
      </div>
      {notice && <small role="status">{notice}</small>}
    </>
  )
}

export type Target = { departmentId: string; hookAddress?: string; serviceVersion?: string }
export function AccessDialog({
  mode,
  target,
  close,
  onSaved,
}: {
  mode: Mode
  target: Target
  close: () => void
  onSaved?: () => void
}) {
  const [busy, wait] = useState(false),
    [error, fail] = useState<unknown>()
  const [result, set] = useState<{ note: string; token?: string }>()
  const [publish, allow] = useState(false)
  const { departmentId, hookAddress, serviceVersion } = target
  const callback = mode === 'callback',
    credential = mode === 'credential'
  async function submit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if (busy || result) return
    const form = e.currentTarget
    const input = new FormData(form)
    const read = (name: string) => String(input.get(name) ?? '')
    wait(true)
    fail(undefined)
    try {
      const base = '/admin/departments/' + enc(departmentId) + '/token'
      if (mode === 'issue') {
        const { token } = await api<{ token: string }>(base + '?publish=' + publish, 'PUT')
        set({ note: '已签发' + (publish ? '调用与发布' : '仅调用') + '令牌', token })
      } else if (mode === 'revoke') {
        await api(base, 'DELETE')
        set({ note: '该部门的原令牌已不可用' })
      } else if (callback) {
        await api('/admin/hook-services', 'PUT', {
          departmentId,
          hookAddress: read('address'),
          serviceVersion: read('version'),
          token: read('secret'),
        })
        onSaved?.()
        set({ note: '回调凭证已保存，调用时将验证服务能力' })
      } else {
        const namespace = read('namespace'),
          alias = read('alias')
        if ([namespace, alias].some((v) => v === '.' || v === '..'))
          throw Error('凭证标识不能为路径片段。')
        if (namespace === 'hooks') throw Error('请使用回调凭证入口，按部门、服务和版本保存。')
        await api('/admin/credentials/' + enc(namespace) + '/' + enc(alias), 'PUT', {
          value: read('secret'),
        })
        set({ note: '已写入 ' + namespace + ' / ' + alias })
      }
      form.reset()
      void refresh(registry)
    } catch (e) {
      fail(e)
    } finally {
      wait(false)
    }
  }
  return (
    <Dialog title={titles[mode]} close={() => !busy && close()}>
      {result ? (
        <div className="stack">
          <div role="status" className="row access-ok">
            <Check />
            {departmentId} {result.note}
          </div>
          {result.token && <IssuedToken token={result.token} />}
          <div className="row end">
            <button className="primary" onClick={close}>
              完成
            </button>
          </div>
        </div>
      ) : (
        <form className="stack access-form" autoComplete="off" onSubmit={submit}>
          {!credential && <div className="review">所属部门 {departmentId}</div>}
          {mode === 'issue' && (
            <label className="check">
              <input type="checkbox" checked={publish} onChange={(e) => allow(e.target.checked)} />
              同时授予本部门 Agent 注册与发布权限
            </label>
          )}
          {callback && <HookFields address={hookAddress} version={serviceVersion} />}
          {credential && (
            <>
              <label>
                命名空间
                <input
                  required
                  name="namespace"
                  pattern="[a-zA-Z0-9_.\-]{1,64}"
                  placeholder="服务端使用的命名空间"
                />
              </label>
              <label>
                凭证别名
                <input required name="alias" pattern="[a-zA-Z0-9_.\-]{1,64}" />
              </label>
            </>
          )}
          {(callback || credential) && (
            <label>
              {callback ? '回调令牌' : '凭证值'}
              <input
                name="secret"
                type="password"
                required
                autoComplete="new-password"
                minLength={callback ? 32 : 1}
                maxLength={callback ? 512 : 8192}
                pattern={callback ? '[!-~]{32,512}' : undefined}
                placeholder={callback ? '32 至 512 个可见 ASCII 字符' : '仅写入，不提供回读'}
              />
            </label>
          )}
          <p className="warning">
            {mode === 'issue'
              ? '重复签发会立即替换该部门原有令牌，使用旧令牌的服务需要同步更新。'
              : mode === 'revoke'
                ? '撤销将中断整个部门使用此令牌的后续请求，恢复访问需要重新签发。'
                : callback
                  ? '同部门、同地址和同版本共用此凭证。写入会覆盖旧值，不会发布版本。'
                  : '写入会覆盖同名凭证。基座使用哪个别名由服务端配置决定。'}
          </p>
          <ErrorText value={error} />
          <div className="row end">
            <button type="button" disabled={busy} onClick={close}>
              取消
            </button>
            <button className={mode === 'revoke' ? 'danger solid' : 'primary'} disabled={busy}>
              {busy ? '提交中…' : '确认' + titles[mode]}
            </button>
          </div>
        </form>
      )}
    </Dialog>
  )
}

export function HookFields({
  address,
  version,
  onChange,
}: {
  address?: string
  version?: string
  onChange?: (value: { address?: string; version?: string }) => void
}) {
  return (
    <div className="hook-fields">
      <label>
        服务逻辑地址
        <input
          name="address"
          readOnly={!!address && !onChange}
          onChange={(e) => onChange?.({ address: e.target.value })}
          required
          defaultValue={address}
          placeholder="服务名:端口"
          autoComplete="off"
          spellCheck={false}
          pattern="[a-zA-Z0-9.\-]{1,253}:[0-9]{1,5}"
          title="填写服务名和端口，不包含协议或路径"
        />
      </label>
      <label>
        服务版本
        <input
          name="version"
          readOnly={!!version && !onChange}
          onChange={(e) => onChange?.({ version: e.target.value })}
          required
          defaultValue={version}
          maxLength={64}
          pattern="[a-zA-Z0-9_\-][a-zA-Z0-9_.\-]{0,63}"
          autoComplete="off"
        />
      </label>
    </div>
  )
}

export default function Access({ data }: { data: Registry }) {
  const { state } = useLocation()
  const [department, set] = useState<string>(state?.departmentId || '')
  const [mode, open] = useState<Mode>()
  const departments = [...new Set(data.agents.map((a) => a.departmentId).filter(Boolean))].sort()
  const valid = /^[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,63}$/.test(department)
  const logs = data.auditLogs.filter((l) => l.targetType === 'SERVICE' || l.targetType === 'CREDENTIAL')
  return (
    <>
      <Title
        title="部门接入"
        note="管理部门调用权限和服务凭证。敏感值仅可写入，签发的令牌只展示一次。"
      />
      <div className="stack access">
        <section className="panel card">
          <label>
            部门 ID
            <input
              list="known-departments"
              maxLength={64}
              placeholder="选择已有部门或输入新的部门 ID"
              value={department}
              onChange={(e) => set(e.target.value.trim())}
            />
          </label>
          <datalist id="known-departments">
            {departments.map((d) => (
              <option key={d} value={d} />
            ))}
          </datalist>
          {department && !valid && (
            <ErrorText value="使用字母、数字、点、下划线或连字符，不能以点开头。" />
          )}
          <div className="row split item">
            <div>
              <h3>
                <KeyRound />
                部门服务令牌
              </h3>
              <p>业务端调用 Keel 使用，可选授予发布权限。</p>
            </div>
            <div className="row">
              <button className="danger" disabled={!valid} onClick={() => open('revoke')}>
                撤销
              </button>
              <button disabled={!valid} className="primary" onClick={() => open('issue')}>
                签发或轮换
              </button>
            </div>
          </div>
          <div className="row split item">
            <div>
              <h3>
                <Cable />
                远程 Hook 回调
              </h3>
              <p>Keel 调用部门服务使用，按服务地址和版本保存。</p>
            </div>
            <button disabled={!valid} onClick={() => open('callback')}>
              配置回调
              <ArrowRight />
            </button>
          </div>
          <div className="row split item">
            <div>
              <h3>
                <LockKeyhole />
                基座服务凭证
              </h3>
              <p>按命名空间和别名写入，作用于当前环境，与上方部门选择无关。</p>
            </div>
            <button onClick={() => open('credential')}>
              写入凭证
              <ArrowRight />
            </button>
          </div>
        </section>
        <section className="panel card">
          <h2>
            <History />
            近期访问审计
          </h2>
          <p>从最近 100 条审计中筛选所有部门的令牌和凭证操作。</p>
          {logs.map((l) => (
            <div className="row split item log-line" key={l.id}>
              <b>{actions[l.action] || l.action}</b>
              <span className="text">
                {l.targetType === 'SERVICE'
                  ? l.targetId +
                    (l.action === 'ISSUE'
                      ? l.detail === 'publish=true'
                        ? ' · 调用与发布'
                        : ' · 仅调用'
                      : '')
                  : l.detail + ' / ' + l.targetId}
              </span>
              <small>
                {l.actor} · {date(l.createTime)}
              </small>
            </div>
          ))}
          {!logs.length && <Empty title="近期没有令牌或凭证操作" />}
        </section>
      </div>
      {mode && (
        <AccessDialog
          mode={mode}
          close={() => open(undefined)}
          target={{ departmentId: mode === 'credential' ? '' : department }}
        />
      )}
    </>
  )
}
