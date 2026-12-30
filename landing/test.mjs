// Run from landing/ after build.sh. No npm packages required.
import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
const html = readFileSync('../site/index.html','utf8')
const module = await WebAssembly.compile(readFileSync('../site/landing.wasm'))
assert.deepEqual(WebAssembly.Module.imports(module), [])
const app = new WebAssembly.Instance(module).exports
assert(!html.includes('{{'))
assert(!html.includes('<iframe'))
assert(!html.includes('img/ios-'))
assert.equal(html.match(/class="planet"/g).length,7)
for (let i = 0; i < 7; i++) {
  const turn = app.angle(i,app.period(i)) - app.angle(i,0)
  assert(Math.abs(Math.abs(turn)-2*Math.PI)<.00001)
  assert.equal(app.reveal(i,1.2),1)
}
assert.equal(html.match(/data-chapter=/g).length, 5)
assert(!html.includes('data-page='))
assert(!html.includes('<dialog'))
assert.equal(app.travel(0), 0)
assert.equal(app.travel(-5), -1)
assert.equal(app.travel(5), 1)
assert.equal(app.scrub(.15),0)
assert.equal(app.scrub(.85),1)
for (let i=1; i<=100; i++) {
  const t = i/100
  assert(app.scrub(t) >= app.scrub(t-.01))
  assert(Math.abs(app.scrub(t)+app.scrub(1-t)-1) < 1e-6)
}
assert.equal(html.match(/data-detail=/g).length, 8)
assert.equal(html.match(/data-note=/g).length, 3)
assert(!/<button[^>]+data-route="cloud"/.test(html))
assert(html.includes('Other Password Managers') && html.includes('Vulti never does.'))
assert(!/\{\{(agent|sync|unlock)\}\}/.test(html))

assert.equal(html.match(/(?:orbit|diagrams)\.(?:js|css)\?v=[a-f0-9]{12}/g)?.length, 4)
