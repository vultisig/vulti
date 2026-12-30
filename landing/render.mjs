// Pre-render the first frame for crawlers, reduced motion and browsers without WASM.
import {createHash} from 'node:crypto'
import {readFileSync, writeFileSync} from 'node:fs'
const {instance} = await WebAssembly.instantiate(readFileSync('../site/landing.wasm'))
const {angle, radius} = instance.exports
let i = 0
const page = readFileSync('.blood/hero.html', 'utf8').replaceAll("class='planet'", () => {
  const a = angle(i, 0), r = radius(i++) / .3192
  return `class="planet" style="transform:rotate(${a}rad) translateX(${r.toFixed(3)}%) rotate(${-a}rad)"`
})
if (i !== 7 || !page.includes('</html>')) throw Error('Incomplete landing page')
// A cached script or stylesheet must match the markup that uses it.
const versioned = page.replace(/(href|src)="((?:orbit|diagrams)\.(?:js|css))"/g, (_, attr, file) => {
  const hash = createHash('sha256').update(readFileSync('../site/' + file)).digest('hex').slice(0, 12)
  return `${attr}="${file}?v=${hash}"`
})
writeFileSync('../site/index.html', versioned)
