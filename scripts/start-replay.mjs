// Local internal test only. Start a fresh mock backend and the two loopback sites.
import { randomBytes } from 'node:crypto'
import { spawn } from 'node:child_process'
import { access } from 'node:fs/promises'
import { createServer } from 'node:net'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { setTimeout as wait } from 'node:timers/promises'

const root = fileURLToPath(new URL('../', import.meta.url))
const backend = join(root, 'backend')
const jar = join(backend, 'target/insurance-portal-0.1.0.jar')
const jdk =
  process.env.JAVA_HOME ||
  (process.platform === 'darwin' ? '/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home' : '')
const children = new Set()
let stopping = false
function stop(code) {
  if (stopping) return
  stopping = true
  process.exitCode = code
  for (const child of children) child.kill('SIGTERM')
}
function start(command, args, cwd, env) {
  const child = spawn(command, args, { cwd, stdio: 'inherit', env })
  children.add(child)
  child.on('error', (err) => {
    console.error(err.message)
    stop(1)
  })
  child.on('exit', () => {
    children.delete(child)
    stop(1)
  })
}
for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => stop(0))
try {
  for (const port of [18081, 4182, 4183]) {
    await new Promise((done, fail) => {
      const listener = createServer()
      listener.once('error', () => fail(Error('本地端口已占用 ' + port + '，请检查是否已启动联调服务')))
      listener.listen(port, '127.0.0.1', () => listener.close(done))
    })
  }
  await access(jar).catch(() => {
    throw Error('请先构建投保后端，详见 docs/回溯接入记录.md')
  })
  const token = randomBytes(32).toString('hex')
  const env = { PATH: process.env.PATH, HOME: process.env.HOME, LANG: 'en_US.UTF-8' }
  start(jdk ? join(jdk, 'bin/java') : 'java', ['-jar', jar], backend, {
    ...env,
    REPLAY_ENABLED: 'true',
    REPLAY_APP_ID: 'agri-insurance-test',
    REPLAY_ORIGIN: 'http://127.0.0.1:4182',
    REPLAY_READER_TOKEN: token,
    DEMO_ENABLED: 'true',
    MOCK_UPSTREAM_ENABLED: 'true',
    H2_CONSOLE_ENABLED: 'false',
    SERVER_ADDRESS: '127.0.0.1',
    SERVER_PORT: '18081',
    DB_URL: 'jdbc:h2:file:./data/replay-test;MODE=MySQL',
  })
  const ready = async () => {
    const res = await fetch('http://127.0.0.1:18081/api/v1/products/1?type=1', {
      signal: AbortSignal.timeout(2500),
      redirect: 'error',
    })
    return res.ok && String((await res.json()).ID) === '1'
  }
  let ok = false
  for (let i = 0; !stopping && i < 90; i++) {
    if (await ready().catch(() => false)) {
      ok = true
      break
    }
    await wait(500)
  }
  if (!ok) throw Error('本地模拟产品接口未就绪')
  if (!stopping)
    start(process.execPath, ['replay/local.mjs'], join(root, 'frontend'), {
      ...process.env,
      REPLAY_READER_TOKEN: token,
    })
} catch (e) {
  if (!stopping) console.error(e.message)
  stop(1)
}
