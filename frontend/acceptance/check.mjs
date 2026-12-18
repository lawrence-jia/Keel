import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { isolated } from './isolated.mjs'

await isolated(async ({ p, base, admin, callback, boot, remote, disconnect }) => {
  const errors = []
  p.on('pageerror', (error) => errors.push(error.message))
  const by = (text) => p.getByText(text, { exact: true }).first()
  const btn = (name, scope = p) => scope.getByRole('button', { name, exact: true }).first()
  const click = (name) => btn(name).click()
  const modal = p.getByRole('dialog')
  const accept = async (name) => {
    await btn(name, modal).click()
    await modal.waitFor({ state: 'hidden' })
  }
  const shot = async (name, width = 1400, height = 930) => {
    await p.setViewportSize({ width, height })
    await p.evaluate(async () => {
      await document.fonts.ready
      if (!document.querySelector('dialog')) {
        window.scrollTo(0, 0)
        document.querySelectorAll('textarea').forEach((i) => (i.scrollTop = 0))
      }
      await new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)))
    })
    assert.equal(
      await p.evaluate(() => document.documentElement.scrollWidth),
      width,
      name + ' horizontal overflow',
    )
    if (process.env.KEEL_SHOTS)
      await p.screenshot({
        path: resolve(process.env.KEEL_SHOTS, name + '.png'),
        animations: 'disabled',
        fullPage: !(await modal.count()),
      })
    await p.setViewportSize({ width: 1400, height: 930 })
  }
  async function request(token, path, body) {
    return fetch(base + '/api/keel' + path, {
      method: body ? 'POST' : 'GET',
      headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    })
  }
  async function binding() {
    const { data } = await (await request(admin, '/admin/registry')).json()
    return data.agents.find((a) => a.agentId === agent).releaseId
  }
  async function issue(publish) {
    await click('签发或轮换')
    if (publish) await modal.getByRole('checkbox').check()
    await btn('确认签发部门令牌', modal).click()
    const output = p.getByLabel('新部门令牌')
    assert.equal(await output.getAttribute('type'), 'password')
    const token = await output.inputValue()
    await accept('完成')
    assert.equal(await output.count(), 0)
    return token
  }
  async function publish(error) {
    await click('发布版本')
    if (!error) await shot('confirm')
    await accept('确认发布版本')
    if (error) {
      await p.getByRole('alert').filter({ hasText: error }).waitFor()
    } else {
      await by('发布详情').waitFor()
      await p.locator('.review').getByText('调用验证').waitFor()
    }
  }
  async function trial(question, expected, user = 'verify') {
    const form = p.locator('.trial')
    await form.locator('textarea').waitFor()
    if (await form.locator('input').count()) await form.locator('input').fill(user)
    await form.locator('textarea').fill(question)
    await click('开始验证')
    if (expected === '已取消') await click('停止')
    if (expected === '执行失败' || expected === '已取消') {
      await form.getByText(expected, { exact: true }).waitFor({ timeout: 18000 })
    } else {
      await form.locator('pre').filter({ hasText: expected }).waitFor({ timeout: 22000 })
      await form.getByText('已完成', { exact: true }).waitFor()
    }
  }
  await p.goto(base + '/agents')
  await p.getByText('基座服务正常').waitFor()
  await shot('login')
  await p.locator('#token').fill(admin)
  await click('进入控制台')
  await p.locator('.onboarding').waitFor()
  await shot('empty')
  await click('注册 Agent')
  await p.locator('[name=name]').fill('接入验证助手')
  await p.locator('[name=departmentId]').fill('platform')
  await click('确认注册')
  await by('发布首个版本').waitFor()
  const agent = p.url().split('/').at(-1)
  await by('platform').click()
  const read = await issue(false)
  const create = { name: '知识检索助手', departmentId: 'platform' }
  assert.equal((await request(read, '/agents', create)).status, 403)
  const write = await issue(true)
  assert.equal((await request(read, '/admin/registry')).status, 401)
  assert.equal((await request(write, '/admin/registry')).status, 403)
  assert.equal((await request(write, '/agents', { ...create, departmentId: 'other' })).status, 403)
  assert.equal((await request(write, '/agents', create)).status, 200)
  await click('撤销')
  await btn('确认撤销部门令牌', modal).click()
  await accept('完成')
  assert.equal((await request(write, '/admin/registry')).status, 401)
  await by('撤销部门令牌').waitFor()
  await click('写入凭证')
  await modal.locator('[name=namespace]').fill('monitoring')
  await modal.locator('[name=alias]').fill('integration')
  await modal.locator('[name=secret]').fill(crypto.randomUUID())
  await btn('确认写入服务凭证', modal).click()
  await accept('完成')
  await by('monitoring / integration').waitFor()
  assert.equal(await p.evaluate(() => localStorage.length + sessionStorage.length), 0)

  await shot('access')
  await shot('access-mobile', 375, 812)
  console.log('PASS login, registration, rotation, revocation and department boundaries')
  await p.getByRole('link', { name: 'Agent 目录' }).first().click()
  await by(create.name).waitFor()
  await by('接入验证助手').click()
  await by('发布首个版本').click()
  await publish('默认模型未配置')
  await click('同 JVM')
  await publish('没有匹配的本地实现')
  await shot('failed')
  assert.equal(await binding(), null)
  await boot(agent)
  await publish()
  const first = await binding()
  await by('调用验证').click()
  await trial('测试本地实现', '同 JVM 调用成功', 'local-test')
  console.log('PASS missing model, missing local hook, SPI discovery and local call')
  await by('发布新版本').click()
  await click('远程 Hook')
  const address = await remote(agent)
  await p.locator('[name=address]').fill(address)
  await p.locator('[name=version]').fill('v1')
  await p.locator('.tool-input summary').click()
  const tools = [
    {
      name: 'lookup',
      description: '检查部门服务连通性',
      inputSchema: { type: 'object', properties: {} },
    },
  ]
  await p.getByLabel('部门工具声明').fill(JSON.stringify(tools, null, 2))
  await p.getByLabel('允许生成', { exact: false }).check()
  await p.getByLabel('允许在隔离', { exact: false }).check()
  await publish('凭证未配置')
  assert.equal(await binding(), first)
  await click('配置回调凭证')
  assert.equal(await modal.locator('[name=address]').isEditable(), false)
  await modal.locator('[name=secret]').fill(callback)
  await btn('确认保存回调凭证', modal).click()
  await accept('完成')
  await shot('publish')
  await shot('publish-mobile', 375, 812)
  await publish()
  const second = await binding()
  assert.ok(second && first !== second)
  await shot('releases')
  await by('调用验证').click()
  await trial('请记住我的语言偏好为中文，并检查服务与沙箱。', '部门工具执行成功')
  assert.match(await p.locator('.trial pre').innerText(), /sandbox-ok/)
  await by('查看记忆').waitFor()
  await shot('trial')
  await click('查看会话')
  await modal.getByText(/部门工具执行成功/).waitFor()
  await p.keyboard.press('Escape')
  await click('运行事件')
  await p.locator('.trace-stats .ready').waitFor()
  await shot('events')
  await shot('events-mobile', 375, 812)
  await p.keyboard.press('Escape')
  await trial('取消验证', '已取消')
  await click('当前配置')
  await shot('detail')
  await shot('mobile', 375, 812)
  await click('版本记录')
  await by(first).waitFor()
  console.log('PASS credentials, remote gRPC, department tool, sandbox, SSE, events, cancellation')
  await by('记忆管理').click()
  await p.locator('.scope-list button').filter({ hasText: 'verify' }).click()
  await p.getByRole('button', { name: /^待确认/ }).click()
  await by('确认候选').waitFor()
  await shot('proposal')
  await click('确认候选')
  await accept('确认候选')
  await p.getByText('候选已确认为长期事实').waitFor()
  await shot('memory')
  await shot('memory-mobile', 390, 844)
  await by('运行记录').click()
  await p
    .getByText(/请记住我的语言/)
    .first()
    .waitFor()
  await p.locator('.record-row').filter({ hasText: '请记住我的语言' }).click()
  await shot('runs')
  await by('查看记忆').waitFor()
  await click('会话查询')
  await p.getByLabel('查询 Agent').selectOption(agent)
  await p.getByLabel('查询用户 ID').fill('verify')
  await click('查询会话')
  await by('查看会话').waitFor()
  await shot('sessions')
  await shot('sessions-mobile', 360, 800)
  await click('查看会话')
  await modal.getByText(/部门工具执行成功/).waitFor()
  await p.keyboard.press('Escape')
  for (let i = 0; i < 50; i++)
    assert.equal((await request(admin, '/sessions', { userId: 'verify', agentId: agent })).status, 200)
  await click('查询会话')
  await click('下一页')
  await by('第 2 页').waitFor()
  await p
    .getByText(/请记住我的语言/)
    .first()
    .waitFor()
  await by('工具清单').click()
  await p
    .getByText(/lookup/)
    .first()
    .waitFor()
  await shot('tools')
  await p.getByRole('link', { name: 'Agent 目录' }).first().click()
  await by(create.name).waitFor()
  await shot('agents')
  await shot('list-mobile', 375, 812)
  await by('接入验证助手').click()
  await click('调用验证')
  await trial('回忆偏好', '已读取中文偏好')
  await click('新会话')
  await trial('回忆偏好', '无已确认偏好', 'other-user')
  console.log('PASS proposal approval, recall across sessions and memory isolation')
  await click('新会话')
  await trial('回忆偏好', '已读取中文偏好')
  await by('查看记忆').click()
  await click('编辑 语言')
  await modal.locator('textarea').fill('简体中文')
  await btn('核对变更', modal).click()
  const scope = await p.locator('.scope-summary code').getAttribute('title')
  const concurrent = await fetch(base + '/api/keel/admin/memory', {
    method: 'PUT',
    headers: { Authorization: 'Bearer ' + admin, 'Content-Type': 'application/json' },
    body: JSON.stringify({ scope, expected: 1, key: '语言', value: '英文' }),
  })
  assert.equal(concurrent.status, 200)
  await btn('确认保存', modal).click()
  await modal.getByText(/版本冲突/).waitFor()
  assert.equal(await modal.locator('textarea').inputValue(), '简体中文')
  await shot('conflict')
  await btn('核对变更', modal).click()
  await accept('确认保存')
  await by('简体中文').waitFor()
  await click('删除 语言')
  await accept('确认删除')
  await p.getByText(/事实已删除/).waitFor()
  console.log('PASS paginated sessions, conflict, draft retention, edit and delete')
  await p.getByRole('link', { name: 'Agent 目录' }).first().click()
  await by('接入验证助手').click()
  await click('调用验证')
  await disconnect()
  await trial('回忆偏好', '执行失败')
  await click('运行事件')
  await p.getByRole('button', { name: /只看异常/ }).click()
  await shot('errors')
  await p.keyboard.press('Escape')
  await click('版本记录')
  await by(first).click()
  await click('回滚至此版')
  await accept('确认回滚至此版')
  await by('调用验证').click()
  assert.ok(![first, second, null].includes(await binding()))
  await trial('复核回滚结果', '同 JVM 调用成功')
  await click('下线版本')
  const replacement = await request(admin, '/releases/' + first + '/rollback', {})
  const current = (await replacement.json()).data.releaseId
  await btn('确认下线版本', modal).click()
  await modal.getByText(/版本绑定已变化/).waitFor()
  await accept('返回')
  assert.equal(await binding(), current)
  await click('停用')
  await accept('确认停用')
  await by('暂不可调用').waitFor()
  await click('启用')
  await accept('确认启用')
  await click('下线版本')
  await accept('确认下线版本')
  assert.equal(await binding(), null)
  await click('退出登录')
  await p.locator('#token').waitFor()
  assert.deepEqual(errors, [])
  console.log(
    'PASS unavailable remote, rollback, concurrent release, disable, enable, unpublish and logout',
  )
})
