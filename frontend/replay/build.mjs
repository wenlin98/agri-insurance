// Opt-in internal test build. Neither the SDK nor the test tools are in public/.
import { build } from 'vite'
import { createHash } from 'node:crypto'
import { readFile, mkdir, copyFile } from 'node:fs/promises'
import { resolve, join } from 'node:path'
import { fileURLToPath } from 'node:url'

export const root = fileURLToPath(new URL('../../', import.meta.url))
export const work = join(root, '.tools/replay')
export const site = join(work, 'site')
export const appId = 'agri-insurance-test'
export const config = JSON.parse(await readFile(new URL('./replay.json', import.meta.url)))
export async function buildReplay() {
  const sdk = resolve(process.env.SDK_DIST || join(root, '../可回溯项目/dist'))
  const manifest = JSON.parse(await readFile(join(sdk, 'manifest.json')))
  const js = await readFile(join(sdk, 'recorder.min.js'))
  if (
    manifest.protocol !== 1 ||
    manifest.version !== '0.3.1' ||
    manifest.integrity !== 'sha384-' + createHash('sha384').update(js).digest('base64')
  ) {
    throw Error('请检查 SDK 版本与完整性清单')
  }
  await build({
    root: join(root, 'frontend'),
    mode: 'replay',
    build: { outDir: site, emptyOutDir: true },
    plugins: [
      {
        name: 'agri-local-replay',
        transformIndexHtml(html) {
          // Preserve the site's privacy policy in every build.
          return {
            html,
            tags: [
              {
                tag: 'script',
                attrs: {
                  defer: true,
                  src: '/replay/recorder.min.js',
                  'data-config': '/replay/replay.json',
                  'data-app-id': appId,
                },
                injectTo: 'head',
              },
              { tag: 'script', attrs: { defer: true, src: '/replay/receipt.js' }, injectTo: 'head' },
            ],
          }
        },
      },
    ],
  })
  const target = join(site, 'replay')
  await mkdir(target, { recursive: true })
  for (const name of ['recorder.min.js', 'manifest.json', 'THIRD_PARTY_NOTICES.txt'])
    await copyFile(join(sdk, name), join(target, name))
  for (const name of ['replay.json', 'receipt.js'])
    await copyFile(new URL('./' + name, import.meta.url), join(target, name))
}
if (process.argv[1] === fileURLToPath(import.meta.url)) await buildReplay()
