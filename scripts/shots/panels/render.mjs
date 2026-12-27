// Renders the store listing pictures from panels.html (see there):
//   node scripts/shots/panels/render.mjs
// Needs Playwright with Chromium (npm i -g playwright && npx playwright install chromium).
import { createRequire } from 'node:module'
import { mkdirSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { execSync } from 'node:child_process'
let playwright
const require = createRequire(import.meta.url)
try { playwright = require('playwright') } catch {
  playwright = require(execSync('npm root -g').toString().trim() + '/playwright')
}
const here = new URL('.', import.meta.url)
const assets = fileURLToPath(new URL('../../../docs/store/assets/', here))

// [set, folder, output width and height, scale from the page's 1320 or 1080]
const JOBS = [
  ['ios', 'app-store/panels/6.9', 1320, 2868, 1],
  ['ios', 'app-store/panels/6.3', 1206, 2622, 1206 / 1320],
  ['play', 'play/panels', 1080, 1920, 1],
]
const browser = await playwright.chromium.launch()
for (const [set, folder, width, height, scale] of JOBS) {
  mkdirSync(assets + folder, { recursive: true })
  const page = await browser.newPage({ viewport: { width, height } })
  await page.goto(new URL(`panels.html?set=${set}`, here).href)
  await page.evaluate(() => document.fonts.ready)
  const [step, count] = await page.evaluate(() => [S.W, S.panels.length])
  const names = await page.evaluate(() => S.panels.map(p => p.phones.at(-1).img.split('/').pop().replace(/^\d+-|^ios-|-light|\.png$/g, '')))
  for (let i = 0; i < count; i++) {
    await page.evaluate(([x, k]) => {
      const s = document.getElementById('strip')
      s.style.transformOrigin = '0 0'; s.style.transform = `scale(${k}) translateX(${-x}px)`
    }, [i * step, scale])
    // An opaque page gives a PNG without alpha, which both stores ask for.
    await page.screenshot({ path: `${assets}${folder}/${String(i + 1).padStart(2, '0')}-${names[i]}.png` })
  }
  await page.close()
}
const page = await browser.newPage({ viewport: { width: 1024, height: 500 } })
await page.goto(new URL('../feature-graphic.html', here).href)
await page.evaluate(() => document.fonts.ready)
await page.screenshot({ path: assets + 'play/feature-graphic.png' })
await browser.close()
