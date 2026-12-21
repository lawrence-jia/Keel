import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { once } from 'node:events'
import { resolve } from 'node:path'
import { isolated } from './isolated.mjs'

await isolated(async ({ p, base, admin, callback, boot, remote, freePort, disconnect }) => {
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
  async function issue(register) {
    await click('签发或轮换')
    if (register) await modal.getByRole('checkbox').check()
    await btn('确认签发部门令牌', modal).click()
    const output = p.getByLabel('新部门令牌')
    assert.equal(await output.getAttribute('type'), 'password')
    const token = await output.inputValue()
    await accept('完成')
    assert.equal(await output.count(), 0)
    return token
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
  await p.locator('[name=name]').fill('本地助手')
  await p.locator('[name=departmentId]').fill('platform')
  await click('确认注册')
  await p.locator('.trial').waitFor()
  const localId = p.url().split('/').at(-1)
  assert.equal(await p.locator('.trial textarea').getAttribute('maxlength'), '18000')
  await by('platform').click()
  const read = await issue(false)
  const create = { name: '知识检索助手', departmentId: 'platform' }
  assert.equal((await request(read, '/agents', create)).status, 403)
  const write = await issue(true)
  assert.equal((await request(read, '/admin/registry')).status, 401)
  assert.equal((await request(write, '/admin/registry')).status, 403)
  assert.equal((await request(write, '/admin/tasks')).status, 403)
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
  await by('本地助手').click()
  await trial('验证默认路径', '执行失败', 'local-test')
  await p.getByText(/默认模型未配置/).waitFor()
  await boot(localId)
  await trial('测试本地实现', '同 JVM 调用成功', 'local-test')
  console.log('PASS direct session creation without a model, SPI discovery and local call')
  await p.getByRole('link', { name: 'Agent 目录' }).first().click()
  await click('注册 Agent')
  await modal.locator('[name=name]').fill('接入验证助手')
  await modal.locator('[name=departmentId]').fill('platform')
  const port = await freePort()
  await modal.locator('[name=hookAddress]').fill('127.0.0.1:' + port)
  await shot('register')
  await click('确认注册')
  await p.locator('.trial').waitFor()
  const agent = p.url().split('/').at(-1)
  await remote(agent, port)
  await shot('detail')
  await shot('mobile', 375, 812)
  await click('配置回调凭证')
  assert.equal(await modal.locator('[name=hookAddress]').isEditable(), false)
  await modal.locator('[name=secret]').fill(callback)
  await btn('确认保存回调凭证', modal).click()
  await accept('完成')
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
    assert.equal(
      (await request(admin, '/sessions', { userId: 'verify', agentId: agent })).status,
      200,
    )
  await click('查询会话')
  await click('下一页')
  await by('第 2 页').waitFor()
  await p
    .getByText(/请记住我的语言/)
    .first()
    .waitFor()
  await p.getByRole('link', { name: 'Agent 目录' }).first().click()
  await by(create.name).waitFor()
  await shot('agents')
  await shot('list-mobile', 375, 812)
  await by('接入验证助手').click()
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
  await disconnect()
  await trial('回忆偏好', '执行失败')
  await click('运行事件')
  await p.getByRole('button', { name: /只看异常/ }).click()
  await shot('errors')
  await p.keyboard.press('Escape')
  await by('运行记录').click()
  await click('任务监控')
  await p.getByLabel('任务状态').selectOption('FAILED')
  await p.locator('.task-row').filter({ hasText: '接入验证助手' }).waitFor()
  await shot('failed-tasks')
  await shot('failed-tasks-mobile', 360, 800)
  // Leave the polling view before restarting the disposable server with its model gateway.
  await p.getByRole('link', { name: 'Agent 目录' }).first().click()
  await by(create.name).waitFor()

  // Hold the final chunk until the browser has actually displayed the provisional answer.
  let finish
  const calls = []
  const gateway = createServer(async (req, res) => {
    let body = ''
    for await (const chunk of req) body += chunk
    const input = JSON.parse(body)
    calls.push(input)
    if (!input.stream) {
      const partial = input.messages.at(-1).content === '测试非流式截断'
      res.writeHead(200, { 'Content-Type': 'application/json' })
      res.end(
        JSON.stringify({
          choices: [
            {
              message: { content: partial ? '未完成的半句话' : '完整回答' },
              finish_reason: partial ? 'length' : 'stop',
            },
          ],
        }),
      )
      return
    }
    res.writeHead(200, { 'Content-Type': 'text/event-stream' })
    res.write('data: {"choices":[{"delta":{"content":"第一段"}}]}\n\n')
    finish = () =>
      res.end(
        'data: {"choices":[{"delta":{"content":"第二段"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n',
      )
  })
  gateway.listen(0, '127.0.0.1')
  await once(gateway, 'listening')
  try {
    const url = 'http://127.0.0.1:' + gateway.address().port
    await boot(localId, url, false)
    await by(create.name).click()
    const form = p.locator('.trial')
    const first = p.waitForRequest((req) => req.url().endsWith('/agent/ask'))
    await trial('测试非流式截断', '执行失败', 'truncation-test')
    await form.getByText(/模型达到输出上限/).waitFor()
    assert.equal(await form.locator('pre').count(), 0)
    const replay = await request(admin, '/agent/ask', (await first).postDataJSON())
    const events = await replay.text()
    assert.match(events, /INCOMPLETE_OUTPUT/)
    assert.match(events, /FAILED/)
    assert.doesNotMatch(events, /accepted|未完成的半句话|SUCCESS/)
    assert.equal(calls.length, 1)
    await trial('继续提问', '完整回答')
    assert.doesNotMatch(JSON.stringify(calls[1].messages), /测试非流式截断|未完成的半句话/)
    console.log('PASS truncated JSON, replay without resubmission and clean next-turn context')

    await click('新会话')
    await boot(localId, url)
    await form.locator('input').fill('stream-test')
    await form.locator('textarea').fill('测试分段回答')
    await click('开始验证')
    await form.getByText('第一段', { exact: true }).waitFor()
    await form.getByText(/尚未提交/).waitFor()
    await shot('preview')
    finish()
    await form.getByText('已完成', { exact: true }).waitFor()
    assert.equal(await form.locator('pre').innerText(), '第一段第二段')
    await form.locator('textarea').fill('验证从监控中取消')
    await click('开始验证')
    await form.getByText('第一段', { exact: true }).waitFor()
    const n = calls.length
    await p.getByRole('link', { name: 'Agent 目录' }).first().click()
    await by(create.name).click()
    await form.locator('input').fill('queue-test')
    await form.locator('textarea').fill('在模型执行前取消')
    await click('开始验证')
    await form.getByText('排队中', { exact: true }).waitFor()
    assert.equal(await btn('等待执行…', form).isDisabled(), true)
    assert.equal(await btn('停止', form).isEnabled(), true)
    await shot('queued')
    await click('停止')
    await form.getByText('已取消', { exact: true }).waitFor()
    assert.equal(calls.length, n)
    console.log('PASS trial cancellation while queued, without calling the model')
    await by('运行记录').click()
    await click('任务监控')
    await p.locator('.task-row').filter({ hasText: 'stream-test' }).waitFor()
    await shot('tasks')
    await shot('tasks-mobile', 375, 812)
    await click('取消任务')
    await accept('确认取消任务')
    await p.getByLabel('任务状态').selectOption('CANCELLED')
    await p.locator('.task-row').filter({ hasText: 'stream-test' }).waitFor()
    await p.locator('.task-row').filter({ hasText: 'queue-test' }).waitFor()
    assert.equal(calls.length, n)
    console.log(
      'PASS incremental preview, committed answer, task monitoring, failure filter and manual cancellation',
    )
  } finally {
    finish?.()
    gateway.closeAllConnections()
    gateway.close()
  }
  await click('退出登录')
  await p.locator('#token').waitFor()
  assert.deepEqual(errors, [])
  console.log('PASS unavailable remote and logout')
})
