import { execFileSync, spawn } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { once } from 'node:events'
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs'
import { createServer } from 'node:net'
import { tmpdir } from 'node:os'
import { resolve, delimiter } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { preview } from 'vite'
import { chromium } from 'playwright-core'

async function stop(child) {
  if (child?.pid && child.exitCode === null && child.signalCode === null) {
    const done = once(child, 'exit')
    child.kill()
    await done
  }
}
const docker = (...args) => execFileSync('docker', args, { encoding: 'utf8' }).trim()
const host = '127.0.0.1'
const random = () => randomBytes(32).toString('hex')
const clean = Object.fromEntries(
  ['PATH', 'HOME', 'JAVA_HOME', 'TMPDIR', 'LANG', 'DOCKER_HOST', 'DOCKER_CONTEXT'].map((k) => [
    k,
    process.env[k],
  ]),
)

// No connection to a developer's Keel, database or model provider.
export async function isolated(test) {
  const dir = mkdtempSync(resolve(tmpdir(), 'keel-ui-'))
  const admin = random(),
    callback = random()
  let database, server, provider, web, browser
  const cp = ['.', 'BOOT-INF/classes', 'BOOT-INF/lib/*'].join(delimiter)
  const java = (name, args, env, classpath = cp) =>
    spawn('java', ['-cp', classpath, name, ...args], {
      cwd: dir,
      env: { ...clean, ...env },
      stdio: ['pipe', 'pipe', 'inherit'],
    })
  try {
    const jar = resolve(process.env.KEEL_TEST_JAR || '../keel-server/target/keel-server-0.1.0.jar')
    execFileSync('jar', ['xf', jar, 'BOOT-INF/lib', 'BOOT-INF/classes'], { cwd: dir })
    execFileSync(
      'javac',
      [
        '-encoding',
        'UTF-8',
        '-proc:none',
        '-cp',
        cp,
        '-d',
        '.',
        resolve('acceptance/Department.java'),
      ],
      { cwd: dir },
    )
    docker('image', 'inspect', 'alpine:3.21', '--format', '{{.Id}}')
    database = docker(
      'run',
      '-d',
      '--rm',
      '--pull=never',
      '-p',
      host + '::5432',
      '-e',
      'POSTGRES_PASSWORD=acceptance',
      'pgvector/pgvector:pg16',
    )
    const port = docker('port', database, '5432/tcp').split(':').at(-1)
    for (let n = 0; n < 60; n++) {
      try {
        docker('exec', database, 'pg_isready', '-h', host, '-U', 'postgres')
        break
      } catch {
        await sleep(250)
      }
    }
    async function freePort() {
      const socket = createServer().listen(0, host)
      await once(socket, 'listening')
      const port = String(socket.address().port)
      await new Promise((resolve) => socket.close(resolve))
      return port
    }
    const http = await freePort()
    process.env.API_ORIGIN = 'http://' + host + ':' + http
    const settings = {
      KEEL_ADMIN_TOKEN: admin,
      KEEL_MASTER_KEY: randomBytes(32).toString('base64'),
      KEEL_PORT: http,
      KEEL_GRPC_PORT: '0',
      KEEL_MAX_QUERY_CHARS: '18000',
      KEEL_DB_URL: 'jdbc:postgresql://' + host + ':' + port + '/postgres',
      KEEL_DB_USER: 'postgres',
      KEEL_DB_PASSWORD: 'acceptance',
    }
    async function boot(agent, modelUrl, stream = true) {
      await stop(server)
      if (agent) {
        mkdirSync(resolve(dir, 'spi/META-INF/services'), { recursive: true })
        writeFileSync(
          resolve(dir, 'spi/META-INF/services/com.keel.client.BeforeLLMHook'),
          'Department$Local\n',
        )
      }
      server = java(
        'com.keel.KeelApplication',
        [],
        {
          ...settings,
          LOCAL_AGENT: agent,
          ...(modelUrl
            ? {
                KEEL_MODEL: 'mock',
                KEEL_MODEL_URL: modelUrl,
                KEEL_MODEL_STREAM: String(stream),
                // Hold one inference open to exercise real queue cancellation.
                KEEL_POOL_CORE: '1',
                KEEL_POOL_MAX: '1',
                KEEL_POOL_QUEUE: '2',
              }
            : {}),
        },
        'spi' + delimiter + cp,
      )
      let logs = ''
      server.stdout.on('data', (chunk) => {
        logs = (logs + chunk).slice(-2000)
      })
      for (let i = 0; i < 150 && server.exitCode === null; i++) {
        const ready = await fetch(process.env.API_ORIGIN + '/api/keel/health', {
          signal: AbortSignal.timeout(1500),
        }).catch(() => null)
        if (ready?.ok && (await ready.json()).data?.status === 'UP') return
        await sleep(300)
      }
      throw Error('Keel did not start. ' + logs)
    }
    async function remote(id, port) {
      provider = java('Department', [id, port], { CALLBACK_TOKEN: callback })
      return new Promise((resolve, reject) => {
        let out = ''
        const timer = setTimeout(() => reject(Error('Hook startup timeout')), 12000)
        provider.stdout.on('data', (chunk) => {
          out += chunk
          const match = out.match(/READY (\d+)\s/)
          if (match) {
            clearTimeout(timer)
            resolve(host + ':' + match[1])
          }
        })
        provider.on('exit', () => {
          clearTimeout(timer)
          reject(Error('Hook stopped'))
        })
      })
    }
    await boot()
    web = await preview({ preview: { host, port: 0, strictPort: true }, logLevel: 'error' })
    browser = await chromium.launch({ channel: 'chrome', headless: true })
    const p = await browser.newPage({ locale: 'zh-CN', viewport: { width: 1400, height: 930 } })
    p.setDefaultTimeout(7000)
    const base = 'http://' + host + ':' + web.httpServer.address().port
    await test({
      p,
      base,
      admin,
      callback,
      boot,
      remote,
      freePort,
      disconnect: () => stop(provider),
    })
  } finally {
    await browser?.close()
    await web?.close()
    await Promise.all([stop(provider), stop(server)])
    if (database) docker('stop', '-t', '2', database)
    rmSync(dir, { recursive: true })
  }
}
