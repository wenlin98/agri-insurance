// Loopback-only host for the real Vite build and Spring Boot's mock profile.
import { preview } from 'vite'
import { spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { readFile, writeFile, readdir, mkdir, rename } from 'node:fs/promises'
import { extname, resolve, join } from 'node:path'
import { buildReplay, root, work, site, config, appId } from './build.mjs'

const host = '127.0.0.1'
const port = 4182
const origin = 'http://' + host + ':' + port
const renderer = resolve(process.env.RENDERER_DIR || join(root, '../h5-replay-renderer'))
const data = join(work, 'video-data')
const backend = 'http://127.0.0.1:18081'
const hash = (bytes) => createHash('sha256').update(bytes).digest('hex')
const types = {
  '.jpg': 'image/jpeg',
  '.png': 'image/png',
  '.css': 'text/css',
  '.woff2': 'font/woff2',
  '.svg': 'image/svg+xml',
  '.webp': 'image/webp',
}

// Retain versioned stylesheets locally. Browser events still carry URLs only.
async function preserveAssets() {
  const folder = join(data, 'assets')
  const path = join(folder, 'map.json')
  await mkdir(folder, { recursive: true, mode: 0o700 })
  const map = await readFile(path, 'utf8')
    .then(JSON.parse)
    .catch((e) => {
      if (e.code !== 'ENOENT') throw e
      return {}
    })
  for (const name of await readdir(site, { recursive: true })) {
    const ext = extname(name)
    if (!types[ext]) continue
    const bytes = await readFile(join(site, name))
    const sha256 = hash(bytes)
    const file = sha256 + ext
    await writeFile(join(folder, file), bytes, { mode: 0o600 })
    map[origin + '/' + name.replaceAll('\\', '/')] = { file, type: types[ext], sha256 }
  }
  await writeFile(path + '.tmp', JSON.stringify(map), { mode: 0o600 })
  await rename(path + '.tmp', path)
}
if (JSON.parse(await readFile(join(renderer, 'package.json'))).name !== 'h5-replay-renderer')
  throw Error('请设置 RENDERER_DIR 为视频仓库路径')
const token = process.env.REPLAY_READER_TOKEN
if (!token) throw Error('请通过 node scripts/start-replay.mjs 启动，或为两端配置相同的 REPLAY_READER_TOKEN')
delete process.env.REPLAY_READER_TOKEN
if (config.endpoint !== '/v1/replay/chunks') throw Error('本机内测仅代理固定的 /v1/replay/chunks 入口')
await buildReplay()
await preserveAssets()
const server = await preview({
  root: join(root, 'frontend'),
  configFile: false,
  build: { outDir: site },
  preview: {
    host,
    port,
    strictPort: true,
    cors: false,
    proxy: {
      '/api/v1/': backend,
      [config.endpoint]: backend,
    },
  },
  plugins: [
    {
      name: 'local-test-gateway',
      configurePreviewServer(server) {
        server.middlewares.use((req, res, next) => {
          res.setHeader('Cache-Control', 'no-store')
          res.setHeader('X-Content-Type-Options', 'nosniff')
          if (
            req.headers.host !== host + ':' + port ||
            (req.headers.origin && req.headers.origin !== origin)
          )
            return res.writeHead(403).end()
          const path = req.url.split('?')[0]
          if (path === '/api/v1/replay' || path.startsWith('/api/v1/replay/'))
            return res.writeHead(404).end()
          if (path === config.endpoint) return next()
          if (req.url === '/')
            return res.writeHead(302, { Location: '/m/product/detail?productId=1&typeId=1' }).end()
          if (path.startsWith('/api/')) return next()
          res.setHeader(
            'Content-Security-Policy',
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
          )
          next()
        })
      },
    },
  ],
})
const child = spawn(process.execPath, ['src/server.mjs'], {
  cwd: renderer,
  stdio: 'inherit',
  env: {
    ...process.env,
    APP_ID: appId,
    REPLAY_DATA: data,
    REPLAY_INBOX: '',
    REPLAY_API_URL: backend + '/api/v1/replay',
    REPLAY_READER_TOKEN: token,
    REPLAY_DEMO_URL: origin,
    REPLAY_NODE_NAMES: JSON.stringify({ apply: '投保填写', result: '核保与出单' }),
    PORT: '4183',
  },
})
let stopping = false
function stop() {
  if (stopping) return
  stopping = true
  child.kill('SIGTERM')
  server.httpServer.close()
}
process.once('SIGINT', stop)
process.once('SIGTERM', stop)
child.once('exit', (code) => {
  if (!stopping) process.exitCode = code || 1
  stop()
})
console.log('内测投保', origin, ' · 本机模拟后端', backend)
