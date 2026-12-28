// Cross-project smoke test with a synthetic policy. Never target a remote service.
import { createRequire } from 'node:module'
import { mkdir, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { resolve, join } from 'node:path'
import { execFileSync } from 'node:child_process'
import assert from 'node:assert/strict'
import { journey } from './replay-journey.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const renderer = resolve(process.env.RENDERER_DIR || join(root, '../h5-replay-renderer'))
const { chromium } = createRequire(join(renderer, 'package.json'))('playwright')
const output = join(root, '.tools/replay/checks', String(Date.now()))
await mkdir(output, { recursive: true, mode: 0o700 })
console.log(output)
const h5 = 'http://127.0.0.1:4182'
const video = 'http://127.0.0.1:4183'
const browser = await chromium.launch(
  process.env.BROWSER_PATH ? { executablePath: process.env.BROWSER_PATH } : { channel: 'chrome' },
)
const report = { steps: [], uploads: [], errors: [] }
const checkSessions = process.argv.includes('--sessions')
const context = await browser.newContext({
  isMobile: true,
  hasTouch: true,
  viewport: { width: 390, height: 844 },
  deviceScaleFactor: 2,
  locale: 'zh-CN',
})
const phone = await context.newPage()
const viewer = await browser.newPage({ viewport: { width: 1440, height: 960 } })
const shot = (page, name) => page.screenshot({ path: join(output, name + '.png') })
try {
  for (const page of [phone, viewer]) {
    page.on('pageerror', (e) => report.errors.push(e.message))
    await page.route('**/*', (route) =>
      [h5, video].includes(new URL(route.request().url()).origin) ? route.continue() : route.abort(),
    )
  }
  phone.on('response', (res) => {
    if (res.url() === h5 + '/v1/replay/chunks') report.uploads.push(res.status())
  })
  await viewer.goto(video)
  await phone.goto(
    h5 +
      '/m/product/detail?productId=1&typeId=1' +
      (process.argv.includes('--authorized')
        ? '&contractNo=REPLAY-TEST-' + crypto.randomUUID() + '&name=' + encodeURIComponent('测试用户')
        : ''),
  )
  let resultUrl
  const result = await journey(phone, async (name) => {
    const status = await phone.evaluate(() => window.H5Replay?.getStatus())
    const url = new URL(phone.url())
    const referrer = await phone.evaluate(() => document.referrer)
    assert.equal(referrer, '')
    report.steps.push({ name, path: url.pathname, ...status })
    console.log(name, status?.node, status?.traceId)
    if (name === 'issued') {
      resultUrl = phone.url()
      const shortcut = phone.locator('.replay-tools a[href]')
      await shortcut.waitFor()
      const target = new URL(await shortcut.getAttribute('href'))
      assert.equal(target.origin, video)
      assert.equal(target.searchParams.get('orderId'), url.searchParams.get('orderId'))
      assert.equal(target.searchParams.get('traceId'), report.traceId)
    }
    if (name === 'policy') {
      assert.ok(['paused', 'waiting'].includes(status.recording))
      assert.equal(status.traceId, null)
      assert.equal(status.node, null)
      assert.equal(await phone.locator('.replay-tools [role="status"]').innerText(), '本页不录制')
    } else if (!url.searchParams.has('orderId')) {
      assert.equal(status?.recording, 'waiting')
      assert.equal(report.uploads.length, 0)
    } else {
      assert.equal(status.recording, 'recording')
      assert.equal(status.orderId, url.searchParams.get('orderId'))
      report.traceId ??= status.traceId
      assert.equal(status.traceId, report.traceId)
      assert.ok(status.node)
    }
    await shot(phone, name)
    if (name === 'apply' && checkSessions) {
      await phone.reload()
      await phone.locator('#v-apply').waitFor()
      await phone.waitForFunction(() => window.H5Replay?.getStatus().recording === 'recording')
      const refreshed = await phone.evaluate(() => window.H5Replay.getTraceId())
      assert.equal(refreshed, report.traceId)
      report.afterRefresh = refreshed
    }
  })
  Object.assign(report, result)
  console.log(result)
  const shortcut = phone.locator('.replay-tools a[href]')
  await shortcut.waitFor()
  const target = new URL(await shortcut.getAttribute('href'))
  assert.equal(target.origin, video)
  assert.equal(target.searchParams.get('orderId'), result.orderId)
  assert.equal(target.searchParams.has('traceId'), false)
  await phone.waitForTimeout(2400)
  await phone.waitForFunction(() => window.H5Replay?.getStatus().pendingBatches === 0)
  assert.ok(report.uploads.length && report.uploads.every((s) => s === 204))
  await viewer.locator('#key').fill(result.orderId)
  const found = viewer.waitForResponse((r) => new URL(r.url()).searchParams.get('id') === result.orderId)
  await viewer.locator('#search .search-button').click()
  const data = await (await found).json()
  assert.equal(data.id, result.orderId)
  assert.equal(data.policyNo, result.policyNo)
  assert.equal(data.traces.length, 1)
  const trace = data.traces[0]
  assert.equal(trace.traceId, report.traceId)
  assert.equal(trace.sdkVersion, '0.3.1')
  assert.deepEqual(trace.availableNodes, ['apply', 'result'])
  assert.deepEqual(trace.selectedNodes, trace.availableNodes)
  report.chapters = trace.chapters
  report.issues = trace.issues
  assert.deepEqual(trace.issues, [])
  assert.deepEqual(
    trace.chapters.map((c) => c.node),
    checkSessions ? ['apply', 'apply', 'result'] : ['apply', 'result'],
  )
  assert.equal(trace.segments, checkSessions ? 3 : 2)
  await viewer.locator('#list .trace[title="' + report.traceId + '"]').waitFor()
  const started = viewer.waitForResponse(
    (r) => r.url().includes('/api/traces/' + trace.key + '/render') && r.request().method() === 'POST',
  )
  await viewer.locator('#regen').click()
  assert.equal((await started).status(), 202)
  await viewer.waitForFunction(
    () =>
      (document.querySelector('#movie').videoWidth > 0 && !document.querySelector('#movie').hidden) ||
      (!document.querySelector('#job').hidden && document.querySelector('#job').innerText.includes('失败')),
    null,
    { timeout: 240000 },
  )
  const movie = viewer.locator('#movie')
  assert.ok(await movie.isVisible(), '请检查生成端日志')
  await viewer.locator('#chapters .node:enabled').last().click()
  await viewer.waitForFunction((ms) => {
    const v = document.querySelector('#movie')
    return !v.seeking && v.currentTime >= ms / 1000 - 0.1
  }, trace.chapters.at(-1).start)
  await shot(viewer, 'player')
  const download = viewer.waitForEvent('download')
  await viewer.locator('#download').click()
  const file = await download
  assert.ok(
    file.suggestedFilename().includes(result.orderId) && file.suggestedFilename().includes(report.traceId),
  )
  const dest = join(output, 'replay.mp4')
  await file.saveAs(dest)
  report.video = JSON.parse(
    execFileSync('ffprobe', [
      '-v',
      'error',
      '-show_entries',
      'stream=codec_name,width,height,duration',
      '-of',
      'json',
      dest,
    ]),
  ).streams[0]
  assert.equal(report.video.codec_name, 'h264')
  assert.ok(Math.abs(Number(report.video.duration) - trace.duration / 1000) < 0.1)
  if (checkSessions) {
    const href = resultUrl
    assert.equal(new URL(href).origin, h5)
    await phone.close()
    const reopened = await context.newPage()
    await reopened.route('**/*', (route) =>
      new URL(route.request().url()).origin === h5 ? route.continue() : route.abort(),
    )
    await reopened.goto(href)
    await reopened.locator('.result-hero').waitFor()
    await reopened.locator('.replay-tools a[href]').waitFor()
    await reopened.waitForFunction(() => window.H5Replay?.getStatus().pendingBatches === 0)
    const next = await reopened.evaluate(() => window.H5Replay.getStatus())
    assert.equal(next.orderId, result.orderId)
    assert.ok(next.traceId && next.traceId !== report.traceId)
    const query = await viewer.request.get(video + '/api/orders?id=' + encodeURIComponent(result.orderId))
    const rows = (await query.json()).traces
    assert.equal(rows.length, 2)
    assert.ok(rows.find((t) => t.traceId === report.traceId)?.createdAt)
    assert.deepEqual(
      rows.find((t) => t.traceId === next.traceId)?.chapters.map((c) => c.node),
      ['result'],
    )
    report.afterReopen = next.traceId
    console.log('同一订单新录像', next.traceId)
  }
  assert.deepEqual(report.errors, [])
  report.passed = true
  console.log('PASS', report.video, report.chapters)
} catch (e) {
  report.failure = String(e)
  await Promise.allSettled([shot(phone, 'failure'), shot(viewer, 'failure-viewer')])
  console.error(report.errors)
  throw e
} finally {
  await writeFile(join(output, 'report.json'), JSON.stringify(report, null, 2) + '\n', { mode: 0o600 })
  await browser.close()
}
