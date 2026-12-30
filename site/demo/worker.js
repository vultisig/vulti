// The module lives here, beside the page: whatever it computes, the page goes on. All devices are in one instance, for they share
// its memory and speak to one another in it. A key is hidden in a picture by workers of their own (hiding.js).
import { start, speak } from './machine.js?v=b10de1d3'
import { keepHelp, keepText, work } from './jobs.js?v=b10de1d3'
import { gather, hide } from './hiding.js?v=b10de1d3'

const say = (what, more, move) => postMessage({ what, ...more }, move || [])
const devs = {}
let loadHelpers
let machine = null, module = null, team = null

const STATE = ['flags', 'open', 'entries', 'code', 'vault', 'focus', 'hiding', 'frames', 'ms', 'width', 'height', 'wants', 'ticket', 'more']
const pushed = {}
/// What the page has to know of a device, and what a screen reader is told of it when the picture is another.
function push(d) {
  if (devs[d.key] !== d) return
  clearTimeout(d.soon); d.soon = 0
  const s = {}
  for (const k of STATE) s[k] = d[k]
  if (d.frames !== pushed[d.key]) { pushed[d.key] = d.frames; s.tree = d.tree() }
  say('state', { key: d.key, state: s })
}

async function away(d, job) {
  const here = () => devs[d.key] === d
  let made = null, failed = false
  try { await loadHelpers(); if (here()) made = await hide(job, here) } catch (e) { console.warn('hiding:', e.message); failed = true }
  if (here()) d.hidden(job.no, made?.w || 0, made ? made.h : failed ? 0 : 1, made?.rgba || null)
}

let looks = null, texting = null
function add(key, name, size, canvas, account) {
  const d = key === 'fill' ? machine.fill(canvas, ...size, looks.dark, name, language || ['en', words || new ArrayBuffer(0)]) : key === 'help' ? machine.help(canvas, ...size, looks.dark) : name ? machine.device(name, canvas, ...size, looks.dark, looks.still, key === 'laptop' ? 501 : account || 0) : machine.watch(canvas)
  devs[key] = Object.assign(d, {
    key, soon: 0,
    onclip: (text, ms) => say('clip', { key, text, ms }), ontouch: () => say('touch', { key }), onout: (name, bytes, how) => say('out', { key, name, how, bytes: bytes.buffer }, [bytes.buffer]), onaway: job => away(d, job),
    onjob: work,
    onstep: () => {
      // The panel of AutoFill is over: what came of it is the website's.
      if (key === 'fill' && d.open && devs.fill === d) { const text = machine.filled(); delete devs.fill; delete pushed.fill; d.stop(); clearTimeout(d.soon); say('filled', { key, text }); return }
      d.soon ||= setTimeout(() => { push(d); if (key === 'laptop' && devs.help && devs.help.seen !== d.frames) { devs.help.seen = d.frames; devs.help.step() } }, 60)
    },
  })
  if (d.id < 100 && language) d.words(...language)
}

/// The app's words, the released app's own in one pack (blood/i18n/pack.py), and its help. All are here before the demo says that it is ready: nothing is asked for later.
let words = null, language = null
/// What the page needs of the pack: the texts of a language by the English, without the plurals.
async function table(to) {
  const v = new DataView(words), dec = new TextDecoder(), out = {}
  const block = async name => {
    for (let i = 0; i < v.getUint32(4, true); i++) {
      const d = 8 + 20 * i, [at, size, raw] = [8, 12, 16].map(n => v.getUint32(d + n, true))
      if (dec.decode(new Uint8Array(words, d, 8)).replace(/\0+$/, '') !== name) continue
      const b = words.slice(at, at + size)
      return size === raw ? b : new Response(new Blob([b]).stream().pipeThrough(new DecompressionStream('deflate'))).arrayBuffer()
    }
    return null
  }
  const [keys, values] = [await block('keys'), await block(to)]
  if (!values) return out
  const n = new DataView(keys).getUint32(0, true), kl = new DataView(keys, 4), vl = new DataView(values)
  for (let i = 0, k = 4 + 2 * n, w = 2 * n; i < n; i++) {
    const a = kl.getUint16(2 * i, true), b = vl.getUint16(2 * i, true), en = dec.decode(new Uint8Array(keys, k, a))
    if (b && !en.includes('\x01')) out[en] = dec.decode(new Uint8Array(values, w, b))
    k += a; w += b
  }
  return out
}
async function texts() {
  const get = async f => { const r = await fetch(f + '?v=b10de1d3'); if (!r.ok) throw Error(f); return r.arrayBuffer() }
  const [pack, help] = await Promise.all([get('words.pack'), get('help.json')])
  words = pack
  keepHelp(help)
}

const DO = {
  /// A second time: what was there is closed, and the module begins anew with a memory of its own.
  async open({ dark, still, inline, few, sizes, canvases }) {
    for (const key in devs) { devs[key].stop(); clearTimeout(devs[key].soon); delete devs[key]; delete pushed[key] }
    machine?.close(); machine = null
    module ||= await WebAssembly.compileStreaming(fetch('demo.wasm?v=b10de1d3'))
    machine = await start(module)
    looks = { dark, still }; language = null
    for (const [key, name] of [['laptop', 'Laptop'], ['phone', 'Phone'], ['watch', '']]) add(key, name, sizes[key], canvases[key])
    texting ||= texts().catch(e => { console.warn('words:', e.message); texting = null })
    // Inline visitors only need the picture encoder if they choose a picture.
    const helpers = () => team ||= WebAssembly.compileStreaming(fetch('hide.wasm?v=b10de1d3'))
      .then(m => gather(m, few)).catch(e => { console.warn('helpers:', e.message); team = null; return 0 })
    loadHelpers = helpers
    if (!inline) helpers()
  },
  /// One more app beside the others, on the same bus.
  add({ key, name, size, canvas, account }) { if (devs[key]) throw Error('it is there already'); add(key, name, size, canvas, account) },
  /// Locked first, and its last jobs done, so that its sessions end as the app ends them.
  async remove({ key }) {
    const d = devs[key]
    d.lock()
    for (let i = 0; i < 40 && d.flags & 16; i++) d.step()
    d.remove(); clearTimeout(d.soon); delete devs[key]; delete pushed[key]
  },
  async helpers() { await Promise.all([team, texting]); if (words) await DO.speak({ to: 'en' }) },
  /// All devices in another language; what the page needs of the table is given back.
  speak({ to }) {
    if (!words) return null
    speak(to); language = [to, words]
    for (const k in devs) if (devs[k].id < 100) devs[k].words(...language)
    devs.help?.step()
    return table(to)
  },
  dress({ dark, still }) { looks = { dark, still }; for (const k in devs) if (devs[k].id < 100) { devs[k].planes.back = dark ? '#120D08' : '#FFF8F4'; devs[k].sys(12, dark ? 1 : 0, still ? 1 : 0) } },
  fill({ canvas, size, ask }) { if (devs.fill) { devs.fill.stop(); clearTimeout(devs.fill.soon); delete devs.fill; delete pushed.fill }; if (canvas) { add('fill', ask, size, canvas); devs.fill.step() } },
  sample({ bytes, lines }) { keepText(bytes, lines) },
  bot({ name, change, reason, id }) { return machine.bot(0, name, change, reason, id) },
  /// Help's window came or went.
  window({ canvas, size }) { if (devs.help) { devs.help.stop(); clearTimeout(devs.help.soon); delete devs.help; delete pushed.help }; if (canvas) { add('help', 'help', size, canvas); devs.help.step() } },
  // Both devices move to the same point in a single worker turn.
  tour({ action, time }) {
    for (const device of [devs.laptop, devs.phone]) {
      if (action === 'mark') device.mark(time)
      if (action === 'prepare') device.prepare()
      if (action === 'seek') device.seek(time)
      if (action === 'release') device.release()
    }
  },
  info: () => ({ memory: machine.bytes, reached: [...machine.reached], missing: [...machine.missing] }),
  /// For measure.cjs: `all` views made and drawn anew, `n` times; or at each refresh for `ms`; or what is done at rest.
  async bench({ n, ms, rest }) {
    const all = Object.values(devs), out = []
    if (n) { for (let i = 0; i < n; i++) { const t = performance.now(); for (const d of all) d.anew(); out.push(performance.now() - t); if (i % 20 === 19) await new Promise(requestAnimationFrame) } return { out } }
    const frames = all.map(d => d.frames), busy = all.map(d => d.ms), from = performance.now()
    if (rest) await new Promise(r => setTimeout(r, ms))
    else await new Promise(done => { let last = 0; const f = t => { if (last) out.push(t - last); last = t; for (const d of all) d.anew(); performance.now() - from < ms ? requestAnimationFrame(f) : done() }; requestAnimationFrame(f) })
    return { out, frames: all.map((d, i) => d.frames - frames[i]), busy: all.reduce((s, d, i) => s + d.ms - busy[i], 0) / (performance.now() - from) }
  },
}
const CALLS = new Set(['step', 'resize', 'point', 'type', 'scan', 'drop', 'files', 'chose', 'lock', 'act', 'told', 'anew', 'pick', 'sys', 'seen', 'photo', 'look', 'lay', 'reply'])

// One after another, in the order they were asked for.
let line = Promise.resolve()
onmessage = e => {
  const { n, to, call, args } = e.data
  line = line.then(async () => {
    try {
      let value
      if (to) { const d = devs[to]; if (to === 'fill' && !d) { say('did', { n }); return } if (!d || !CALLS.has(call)) throw Error('no such call'); value = d[call](...args); push(d); if (to === 'help' || to === 'fill') devs.laptop.step() } else value = await DO[call](args)
      say('did', { n, value })
    } catch (x) { say('failed', { n, why: String(x?.message || x), dead: x instanceof WebAssembly.RuntimeError }) }
  })
}
