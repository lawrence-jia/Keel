import { useEffect, useState, type FormEvent } from 'react'
import { Routes, Route, NavLink, Navigate, Link, useLocation } from 'react-router-dom'
import {
  Boxes,
  Building2,
  Wrench,
  Activity,
  Database,
  LogOut,
  Layers3,
  ArrowRight,
  KeyRound,
  Eye,
  EyeOff,
  ShieldCheck,
  CircleHelp,
  ChevronRight,
  Orbit,
  Menu,
  X,
  Radio,
  RotateCw,
} from 'lucide-react'
import { cache, api, identify, message, useData, ApiError } from '../api/http'
import { type Health, type Registry, registry } from '../api/types'
import { Logo, State, ErrorText, Dialog } from '../ui/Common'
import { Agents, Detail } from '../features/agents/Agents'
import Tools from '../features/tools/Tools'
import Runs from '../features/runs/Runs'
import Memory from '../features/memory/Memory'
import Access from '../features/access/Access'
import Publish from '../features/releases/Publish'
import Releases from '../features/releases/Releases'

const pages = [
  ['agents', 'Agent 目录', Boxes],
  ['releases', '版本发布', Layers3],
  ['tools', '工具清单', Wrench],
  ['access', '部门接入', Building2],
  ['runs', '运行记录', Activity],
  ['memory', '记忆管理', Database],
] as const

function ServiceHealth() {
  const q = useData<Health>('/health')
  const up = q.data?.status === 'UP' && !q.error
  return (
    <button
      className="service"
      title="重新检查基座和记忆存储。模型及远程 Hook 需通过实际调用验证。"
      onClick={() => q.refetch()}
      disabled={q.isFetching}
    >
      <span className={'lamp ' + (up ? 'green' : q.isFetching ? '' : 'red')} />
      {q.isFetching ? '检查服务中' : up ? '基座服务正常' : '服务异常，点击重试'}
      {up && (
        <span className="ports">
          HTTP {q.data?.keelPort} <i /> gRPC {q.data?.grpcPort || '动态端口'}
        </span>
      )}
    </button>
  )
}

function SignIn({ notice, success }: { notice: string; success: () => void }) {
  const [busy, wait] = useState(false),
    [error, fail] = useState(notice)
  const [visible, reveal] = useState(false),
    [help, showHelp] = useState(false)
  async function login(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if (busy) return
    const form = e.currentTarget
    const token = String(new FormData(form).get('token'))
      .trim()
      .replace(/^Bearer\s+/i, '')
      .trim()
    if (!token) return fail('请填写管理员令牌')
    wait(true)
    fail('')
    identify('Bearer ' + token)
    try {
      const reg = await api<Registry>(registry)
      cache.setQueryData([registry], reg)
      success()
    } catch (e) {
      identify('')
      fail(
        e instanceof ApiError && e.status === 401
          ? '令牌无效或已过期，请检查后重新输入。'
          : e instanceof TypeError
            ? '无法连接 Keel，请检查服务地址和网络。'
            : message(e),
      )
    } finally {
      form.reset()
      reveal(false)
      wait(false)
    }
  }
  return (
    <main className="entry">
      <div className="ocean">
        <Logo />
      </div>
      <section className="signin">
        <div className="entry-tools">
          <button className="quiet" onClick={() => showHelp(true)}>
            <CircleHelp />
            连接帮助
          </button>
        </div>
        <form onSubmit={login}>
          <h1>连接控制台</h1>
          <p>管理 Keel 上的 Agent、发布版本和运行记录。</p>
          <label htmlFor="token">管理员令牌</label>
          <div className="field key-field">
            <KeyRound />
            <input
              id="token"
              name="token"
              required
              type={visible ? 'text' : 'password'}
              autoComplete="off"
              autoCapitalize="none"
              spellCheck={false}
              disabled={busy}
              placeholder="请输入访问令牌"
            />
            <button
              className="icon"
              type="button"
              onClick={() => reveal(!visible)}
              aria-label={visible ? '隐藏令牌' : '显示令牌'}
            >
              {visible ? <EyeOff /> : <Eye />}
            </button>
          </div>
          <ErrorText value={error} />
          <button disabled={busy} className="primary enter">
            {busy ? '正在验证…' : '进入控制台'}
            {busy ? <RotateCw className="spin" /> : <ArrowRight />}
          </button>
          <div className="privacy">
            <ShieldCheck />
            令牌仅在当前页面有效，刷新后需重新输入。
          </div>
        </form>
        <ServiceHealth />
      </section>
      {help && (
        <Dialog title="连接帮助" close={() => showHelp(false)}>
          <h3>从哪里获取令牌？</h3>
          <p>
            向基座运维人员申请管理员令牌。本机开发时，使用启动 Keel Server 时设置的{' '}
            <code>KEEL_ADMIN_TOKEN</code>。部门服务令牌没有管理权限。
          </p>
          <h3>无法连接时如何排查？</h3>
          <p>
            确认 Keel Server 正在运行，并检查当前站点的 <code>/api/keel</code>{' '}
            代理。下方状态仅代表服务健康情况。
          </p>
          <ServiceHealth />
        </Dialog>
      )}
    </main>
  )
}

export default function App() {
  const [ready, setReady] = useState(false),
    [notice, setNotice] = useState('')
  const [menu, open] = useState(false)
  const { pathname } = useLocation()
  const q = useData<Registry>(registry, ready)
  function logout(reason = '') {
    identify('')
    setReady(false)
    setNotice(reason)
    open(false)
  }
  useEffect(() => {
    if (!ready) return
    const expired = () => logout('身份已失效，请重新连接')
    window.addEventListener('expired', expired)
    return () => window.removeEventListener('expired', expired)
  }, [ready])
  useEffect(() => {
    open(false)
    window.scrollTo(0, 0)
  }, [pathname])
  useEffect(() => {
    if (!menu) return
    const size = window.matchMedia('(max-width:900px)')
    function closeMenu() {
      open(false)
    }
    size.addEventListener('change', closeMenu)
    return () => size.removeEventListener('change', closeMenu)
  }, [menu])
  const page = pages.find(([key]) => pathname.split('/')[1] === key) ?? pages[0]
  if (!ready) return <SignIn notice={notice} success={() => setReady(true)} />
  return (
    <div
      className="workspace"
      onKeyDown={(e) => {
        if (e.key === 'Escape') open(false)
      }}
    >
      {menu && <div className="scrim" aria-hidden="true" onClick={() => open(false)} />}
      <aside id="sidebar" className={menu ? 'shown' : ''}>
        <Link className="brand" to="/agents">
          <Logo />
        </Link>
        <nav aria-label="控制台导航">
          {pages.map(([path, label, Icon], i) => (
            <div key={path}>
              {(i === 0 || i === 4) && (
                <div className="nav-section">{i === 0 ? '资源管理' : '运行与数据'}</div>
              )}
              <NavLink to={'/' + path} onClick={() => open(false)}>
                <Icon />
                {label}
              </NavLink>
            </div>
          ))}
        </nav>
        <div className="side-art" aria-hidden="true" />
        <div className="identity">
          <span>
            <Orbit />
          </span>
          <div>
            <b>平台管理员</b>
            <small>Keel Console</small>
          </div>
          <button className="icon" title="退出登录" aria-label="退出登录" onClick={() => logout()}>
            <LogOut />
          </button>
        </div>
      </aside>
      <div className="desk">
        <header className="topbar">
          <button
            className="mobile-toggle icon"
            onClick={() => open(!menu)}
            aria-label="切换导航"
            aria-controls="sidebar"
            aria-expanded={menu}
          >
            {menu ? <X /> : <Menu />}
          </button>
          <span className="crumb">
            <Radio />
            运行控制台 <ChevronRight />
          </span>
          <Link to={'/' + page[0]}>{page[1]}</Link>
          <ServiceHealth />
        </header>
        <main className="content" inert={menu}>
          <State q={q} />
          {q.data && (
            <Routes>
              <Route path="/agents" element={<Agents data={q.data} />} />
              <Route path="/agents/:id" element={<Detail data={q.data} />} />
              <Route
                path="/agents/:id/releases/new"
                element={<Publish key={pathname} data={q.data} />}
              />
              <Route path="/releases/:id?" element={<Releases data={q.data} />} />
              <Route path="/tools" element={<Tools data={q.data} />} />
              <Route path="/access" element={<Access data={q.data} />} />
              <Route path="/runs" element={<Runs data={q.data} />} />
              <Route path="/memory" element={<Memory />} />
              <Route path="*" element={<Navigate replace to="/agents" />} />
            </Routes>
          )}
        </main>
      </div>
    </div>
  )
}
