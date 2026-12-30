// The page: the devices' frames, the visitor's fingers and keys, and a path of a few steps that nobody has to take.
import { around } from './around.js?v=b10de1d3'
import { samples } from './samples.js?v=b10de1d3'
import { programs } from './programs.js?v=b10de1d3'
const EV = { move: 3, down: 4, up: 5, scroll: 6, key: 7, blur: 12 }

const $ = id => document.getElementById(id)
const sleep = ms => new Promise(r => setTimeout(r, ms))
const inline = window !== window.parent && location.search === '?inline'
const still = matchMedia('(prefers-reduced-motion: reduce)')
let guided = inline && !still.matches
if (inline) document.documentElement.classList.add('inline')
document.documentElement.classList.toggle('guided', guided)
const small = matchMedia(inline ? '(max-width: 549px)' : '(max-width: 820px)')
const PRESS = new Set([7, 9, 12, 64, 65, 66, 69, 73]), FIELD = new Set([8, 72])
// The size of each screen in the app's points: as a window of the app, a phone and a watch have them.
const NAME = { laptop: 'Laptop', phone: 'Phone', phone2: 'Phone 2', watch: 'Watch', help: 'Vulti Help', fill: 'AutoFill' }, low = d => NAME[d.key].toLowerCase()
// Their numbers in the module. Whichever has no app is not among them.
const APPS = { laptop: 0, phone: 1, phone2: 2 }
const apps = () => Object.keys(APPS).filter(k => all[k]).map(k => all[k])
const SIZE = { laptop: small => small || inline ? [460, 660] : [820, 620], phone: () => [390, 760], phone2: () => [390, 760], watch: () => [198, 242], help: small => small ? [380, 520] : [640, 560], fill: () => [380, 320] }

let worker = null, all = {}, run = 0, guiding = true, seen = {}, busy = false
const marks = window.demoMarks = {}

// ---- the module, in its worker

const asked = new Map()
let asks = 0
function ask(to, call, args, move = []) {
  return new Promise((done, not) => { const n = ++asks; asked.set(n, [done, not]); worker.postMessage({ n, to, call, args }, move) })
}
const STEADY = ['step', 'resize', 'point', 'type', 'scan', 'drop', 'files', 'chose', 'lock', 'act', 'told', 'anew', 'pick', 'sys', 'seen', 'photo', 'look', 'lay', 'reply']
/// A device as the page knows it: what its screen says was sent by the worker; what is asked of it is done there, in order.
function remote(key) {
  const box = $(key), d = { key, box, screen: box.querySelector('.screen'), told: null, said: { screen: '', nodes: [], fields: [] }, tree: () => d.said, frames: 0 }
  // A device that was taken away is asked nothing more.
  for (const call of STEADY) d[call] = (...args) => all[key] && all[key] !== d ? Promise.resolve() : all[key] ? ask(key, call, args).catch(stopped) : Promise.resolve()
  return d
}
let dead = false
function stopped(e) {
  if (e.message === 'restarted') return
  dead = true
  console.error(e)
  $('loading').hidden = false
  $('loading').textContent = 'The demo stopped. Press Restart demo.'
}

/// A canvas is given to a worker once: each run, and each phone that is added, has a new one.
function fresh(id) {
  const c = document.createElement('canvas'), [width, height] = SIZE[id](small.matches)
  $(id).querySelector('canvas').replaceWith(c)
  all[id] = Object.assign(remote(id), { width, height })
  return c.transferControlToOffscreen()
}

async function open() {
  const mine = ++run
  try {
    worker ||= new Worker('worker.js?v=b10de1d3', { type: 'module' })
    worker.onerror = e => { worker = null; for (const [, not] of asked.values()) not(Error(e.message || 'the worker could not start')); asked.clear() }
    worker.onmessage = ({ data: m }) => {
      const d = all[m.key]
      if (m.what === 'did') { asked.get(m.n)?.[0](m.value); asked.delete(m.n) }
      else if (m.what === 'failed') { asked.get(m.n)?.[1](Error(m.why)); asked.delete(m.n) }
      else if (m.what === 'filled') { filled?.(m.text); filled = null; if (all.fill) { clear(all.fill); delete all.fill } }
      else if (!d) return
      else if (m.what === 'state') { const { tree, ...state } = m.state; const was = d.more; Object.assign(d, state); if (tree) d.said = tree; if (was !== d.more && window.demo.ready) sys.draw(); soon() }
      else if (m.what === 'out') out(d, m)
      else if (m.what === 'clip') copied(d, m.text, m.ms)
      else if (m.what === 'touch') note(d, 'Fingerprint: yes', 1500, '<path d="M6 11a6 6 0 0 1 12 0v2M9 20c1-2.500 1-5 1-8a2 2 0 0 1 4 0c0 3.500 0 6-1.500 9M6 17c.6-1.700.700-3.500.700-5M17.300 17c-.200 1-.500 2-.9 3"/>')
    }
    const sizes = {}, canvases = {}
    for (const id of ['laptop', 'phone', 'watch']) {
      canvases[id] = fresh(id)
      sizes[id] = SIZE[id](small.matches)
    }
    await ask(null, 'open', { dark: useDark(), still: guided || still.matches, inline, few: matchMedia('(pointer: coarse)').matches, sizes, canvases }, Object.values(canvases))
    if (mine !== run) return
    marks.started ||= performance.now()
    for (const id in all) { all[id].box.hidden = false; hands(all[id]) }
    $('loading').hidden = true
    $('more').hidden = $('morephone').hidden = $('ghost').hidden = false
    $('guide').hidden = !guiding
    seen = {}
    await fit()
    if (mine !== run) return
    marks.first ||= performance.now()
    await ask(null, 'helpers')
    if (mine !== run) return
    if ($('tongue').value !== 'en') await speak($('tongue').value)
    window.demo.ready = true; tabs()
    if (inline) window.dispatchEvent(new Event("devices-ready"))
    look()
  } catch (e) {
    if (mine !== run) return
    console.error(e)
    $('loading').hidden = false
    if (inline) window.dispatchEvent(new Event("devices-failed"))
    $('loading').textContent = 'This browser could not start the demo. It needs WebAssembly with SIMD, and a canvas that a worker may draw on.'
  }
}

// ---- a second phone: another instance of the app beside the others; two phones at most

let moving = false
/// It comes, or it goes as if it were lost: a vault that has it still counts it.
/// `account`: not a phone, but the laptop's other account, with a window of the app of its own.
async function second(come, account = false) {
  if (moving || !window.demo.ready || !!all.phone2 === come) return
  const mine = run
  moving = true
  try {
    if (come) {
      NAME.phone2 = account ? 'Second account' : 'Phone 2'
      $('phone2').querySelector('figcaption').textContent = NAME.phone2; $('phone2').setAttribute('aria-label', NAME.phone2); $('phone2').classList.toggle('window', account)
      const canvas = fresh('phone2')
      await ask(null, 'add', { key: 'phone2', name: NAME.phone2, size: SIZE.phone2(), canvas, account: account ? 502 : 0 }, [canvas])
      if (mine !== run) return
      all.phone2.box.hidden = false
      hands(all.phone2)
      if (small.matches) front('phone2')
    } else {
      const d = all.phone2
      await ask(null, 'remove', { key: 'phone2' })
      if (mine !== run) return
      delete all.phone2
      clear(d)
      if (d.box.classList.contains('front')) front('laptop')
    }
    tabs()
    // The next press counts from here on.
    moving = false
    tell(`${NAME.phone2} is ${come ? 'there' : 'gone'}`)
    await fit()
    look()
  } catch (e) { stopped(e) } finally { moving = false }
}
function tabs() {
  const there = !!all.phone2, t = $('tabs').querySelector('[data-to=phone2]')
  t.hidden = false; t.textContent = there ? NAME.phone2 : '+ Phone'
  if (there) t.removeAttribute('aria-label'); else t.setAttribute('aria-label', 'Phone 2: add')
  for (const id of ['more', 'morephone']) $(id).textContent = there ? 'Remove ' + NAME.phone2 : 'Add a phone'
  $('ghost').hidden = there || !window.demo?.ready
}
function clear(d) { d.box.hidden = true; d.box.querySelector('.chooser')?.remove(); under(d).replaceChildren(); d.box.querySelector('.reader')?.remove(); d.box.classList.remove('lift') }
$('more').onclick = $('morephone').onclick = () => second(!all.phone2)
$('ghost').onclick = () => second(true)
// These two are for the mouse, beside the one at the top: they take no focus.
for (const id of ['more', 'ghost']) $(id).onpointerdown = $(id).onmousedown = e => e.preventDefault()

function fit() {
  if (!all.watch || !worker) return
  const wide = $('stage').clientWidth, high = Math.max(420, innerHeight - $('stage').getBoundingClientRect().top - scrollY - 110)
  // All in a row; if they were too small so, the laptop and a phone, and the rest below.
  const row = (...w) => (wide - 34 * (w.length - 1) - 40 - 30 * w.length) / w.reduce((a, b) => a + b), four = row(820, 390, 390, 198)
  const k = Math.min(1.1, !all.phone2 ? row(820, 390, 198) - 150 / 1408 : four >= .6 ? four : row(820, 390), high / 800)
  return Promise.all(Object.keys(all).map(id => {
    const d = all[id], [w, h] = SIZE[id](small.matches)
    const z = inline && ['laptop','phone'].includes(id)
      ? Math.min(1.36, (innerHeight - (guided ? 46 : 114)) / (small.matches ? h : 760),
        small.matches ? (wide - 46) / w : (wide - 100) / 850)
      : small.matches ? Math.min(id === 'watch' ? 1.3 : 1.1, (wide - 24) / w) : id === 'help' || id === 'fill' ? Math.min(1, high / 640) : Math.max(.5, k)
    d.screen.style.width = w * z + 'px'
    d.screen.style.height = h * z + 'px'
    if (id === 'help') d.screen.style.maxHeight = 'none'
    if (id === 'laptop') d.box.querySelector('.lights').style.transform = `scale(${z})`
    d.width = w; d.height = h
    return d.resize(z * Math.min(3, devicePixelRatio || 1), w, h)
  }))
}
let fitting = 0
addEventListener('resize', () => { cancelAnimationFrame(fitting); fitting = requestAnimationFrame(fit) })
small.addEventListener('change', fit)
// Light, dark and motion as the visitor's system has them now, as on a Mac.
// Embedded in the gold landing page. Standalone demos follow the system.
function useDark() { return window !== window.parent || dark.matches }
if (window !== window.parent) document.documentElement.classList.add('embedded')
const dark = matchMedia('(prefers-color-scheme: dark)'), dress = () => { if (window.demo.ready) ask(null, 'dress', { dark: useDark(), still: still.matches }) }
dark.addEventListener('change', dress); still.addEventListener('change', dress)

// ---- help's own window, and the languages

let helping = false
async function helps(on) {
  if (helping || on === !!all.help) return
  helping = true
  try {
    if (on) {
      const canvas = fresh('help')
      await ask(null, 'window', { canvas, size: SIZE.help(small.matches) }, [canvas])
      all.help.box.hidden = false; hands(all.help)
      await fit(); $('help').scrollIntoView({ block: 'nearest' }); all.help.pen.focus({ preventScroll: true }); tell('Vulti Help is open')
    } else {
      const d = all.help
      delete all.help
      await ask(null, 'window', {})
      clear(d); all.laptop?.pen?.focus({ preventScroll: true })
    }
  } catch (e) { stopped(e) } finally { helping = false }
}
$('helpclose').onclick = () => all.laptop.sys(10, 0)

/// AutoFill's panel over the page's example website; what it gave the website, or "cancel".
let filled = null
async function autofill(ask1) {
  if (!all.laptop || !window.demo.ready) return null
  await endFill()
  const canvas = fresh('fill'), done = new Promise(r => { filled = r })
  await ask(null, 'fill', { canvas, size: SIZE.fill(), ask: { ...ask1, data: ask1.data.buffer.slice(0) } }, [canvas])
  // With one login for the site it may be over by now.
  if (all.fill) { all.fill.box.hidden = false; hands(all.fill); await fit(); all.fill?.pen.focus({ preventScroll: true }) }
  return done
}
async function endFill() { filled?.('cancel'); filled = null; if (all.fill) { const d = all.fill; delete all.fill; clear(d); await ask(null, 'fill', {}) } }

/// The app's words in the language chosen; the page itself is English.
let table = {}
async function speak(to) { const t = await ask(null, 'speak', { to }); if (t) { table = to === 'en' ? {} : t; drawn = ''; look() } }
$('tongue').onchange = () => { if (window.demo.ready) speak($('tongue').value).catch(stopped) }
/// What the app says for an English text, or for the first of its texts that begins so.
function tr(text) {
  if (typeof table[text] === 'string') return table[text]
  for (const k in table) if (k.startsWith(text) && typeof table[k] === 'string') return table[k]
  return text
}

// ---- fingers and keys

const KEYS = { Tab: 9, Enter: 13, Escape: 27, Backspace: 127, ArrowUp: 63232, ArrowDown: 63233, ArrowLeft: 63234, ArrowRight: 63235, Delete: 63272, Home: 63273, End: 63275, PageUp: 63276, PageDown: 63277 }
const NAMED = { undo: 'z', cut: 'x', copy: 'c', selectAll: 'a' }

function hands(d) {
  const { screen } = d
  // What a visitor types goes into a box nobody sees: so a phone shows its keyboard, and an input method works. For who listens it is
  // the field that has the cursor: its name, what is in it, and whether it is a secret (`match`).
  const pen = screen.querySelector('input') || screen.appendChild(document.createElement('input'))
  pen.autocapitalize = 'off'; pen.autocomplete = 'off'; pen.spellcheck = false; pen.setAttribute('autocorrect', 'off')
  pen.type = 'text'; pen.value = ''
  pen.tabIndex = d.key === 'watch' ? -1 : 0
  // Nothing is typed on the watch.
  if (d.key === 'watch') pen.setAttribute('aria-hidden', 'true'); else pen.setAttribute('aria-describedby', 'wayout')
  d.pen = pen
  d.match = () => {
    if (composing || d.key === 'watch') return
    // The app's cursor is on a field, or on a button that Tab came to: either way the box is called what the app has there.
    const n = d.focus && d.said.nodes.find(n => n.id === d.focus.id && n.text), field = n && FIELD.has(n.role), type = n?.role === 72 ? 'password' : 'text'
    const label = n ? `${n.name || n.value}, ${low(d)}` : `Keys for ${d.key === 'phone2' ? '' : 'the '}${low(d).replace('phone 2', 'Phone 2')}`, value = field && n.name ? n.value : ''
    // A reader does not tell that a name has changed under the focus: it is told.
    if (n && d.on !== undefined && d.on !== n.id && document.activeElement === pen && !d.pressed) tell(`${n.name || n.value}, ${kind(n)}`)
    d.on = n ? n.id : null
    if (pen.type !== type) pen.type = type
    if (pen.getAttribute('aria-label') !== label) pen.setAttribute('aria-label', label)
    if (pen.value !== value) { pen.value = value; if (document.activeElement === pen) pen.setSelectionRange(value.length, value.length) }
  }
  const at = e => { const r = screen.getBoundingClientRect(); return [(e.clientX - r.left) * d.width / r.width, (e.clientY - r.top) * d.height / r.height] }
  let down = null, scrolling = false, composing = false
  const place = () => {
    if (d.focus) { const z = screen.clientWidth / d.width; pen.style.left = Math.max(0, d.focus.x * z) + 'px'; pen.style.top = Math.max(0, d.focus.y * z) + 'px' }
  }
  // The right button, or a finger that stays: a row's menu.
  let stays = 0
  const ask2 = p => { d.step(EV.move, 0, ...p.map(v => Math.round(v * 16))); d.step(EV.down, 1 << 16, ...p.map(v => Math.round(v * 16))); d.step(EV.up, 1 << 16, ...p.map(v => Math.round(v * 16))).then(look) }
  screen.oncontextmenu = e => e.preventDefault()
  screen.onpointerdown = e => {
    if (d.has?.menu) { d.has.menu = null; d.box.querySelector('.rowmenu')?.remove(); d.pick(-1, -1); return }
    if (e.button === 2 && e.isPrimary) { e.preventDefault(); ask2(at(e)); return }
    if (e.button || !e.isPrimary) return
    e.preventDefault()
    screen.setPointerCapture(e.pointerId)
    down = { at: at(e), y: e.clientY, touch: e.pointerType !== 'mouse', clientX: e.clientX, clientY: e.clientY }
    scrolling = false
    clearTimeout(stays)
    if (down.touch) { const p = down.at; stays = setTimeout(() => { if (!down || scrolling) return; down = null; d.step(EV.blur); ask2(p) }, 550) }
    d.point(EV.move, ...down.at)
    d.point(EV.down, ...down.at)
  }
  screen.onpointermove = e => {
    const p = at(e)
    // A phone that can be held up to a code is taken in the hand by its screen too: the press on it is let go of.
    if (down && liftable(d) && Math.hypot(e.clientX - down.clientX, e.clientY - down.clientY) > 12) {
      const start = down
      down = null; d.step(EV.blur); screen.releasePointerCapture(e.pointerId); lift(d, e, start)
      return
    }
    // A finger that moves scrolls; a mouse that moves drags.
    if (down?.touch) {
      const dy = e.clientY - down.y
      if (!scrolling && Math.abs(dy) < 8) return
      if (!scrolling) { scrolling = true; clearTimeout(stays); d.step(EV.blur) }
      down.y = e.clientY
      // A device that is higher than the window: the page comes along first, until its edge is there.
      const r = screen.getBoundingClientRect()
      if ((dy < 0 && r.bottom > innerHeight - 8) || (dy > 0 && r.top < 8)) { scrollBy(0, -dy); return }
      d.step(EV.scroll, 0, 0, Math.round(dy * 16 * d.width / screen.clientWidth))
    } else if (e.isPrimary) d.point(EV.move, ...p)
  }
  screen.onpointerup = e => {
    clearTimeout(stays)
    if (!down) return
    const p = at(e), touch = down.touch || d.key === 'watch' || d.key === 'help' || d.key === 'fill' || Math.hypot(e.clientX - down.clientX, e.clientY - down.clientY) < 4
    down = null
    // A file's row over a folder, or the key's picture that was pulled out of the window.
    // The module knows whether there is one: what the page last heard may be older than a quick hand.
    if (!touch) {
      d.sys(15, ...p.map(v => Math.round(v * 16)), 1)
      const to = nearest(e.clientX, e.clientY)
      if (to !== d) { d.gives = to; d.sys(16).then(() => { delete d.gives }) }
    }
    if (scrolling) return
    // On a touch screen the keyboard comes only for a field, and only at once: before the worker has answered.
    const mouse = e.pointerType === 'mouse', field = d.said.fields.find(f => p[0] >= f.x && p[0] <= f.x + f.w && p[1] >= f.y && p[1] <= f.y + f.h)
    if (field) pen.type = d.said.nodes.some(n => n.id === field.id && n.role === 72) ? 'password' : 'text'
    if (d.key === 'watch') document.activeElement?.blur()
    else if (mouse || field) pen.focus({ preventScroll: true }); else pen.blur()
    d.point(EV.up, ...p).then(place)
    if (!mouse) d.step(EV.move, 0, -160, -160)
  }
  screen.onpointercancel = () => { clearTimeout(stays); down = null; if (APPS[d.key] !== undefined) d.sys(15, 0, 0, 0); d.step(EV.blur) }
  screen.onpointerleave = () => { if (!down) d.step(EV.move, 0, -160, -160) }
  screen.onwheel = e => {
    if (e.ctrlKey) return
    e.preventDefault()
    d.point(EV.move, ...at(e))
    const n = e.deltaMode === 1 ? 24 : e.deltaMode === 2 ? d.height : 1
    d.step(EV.scroll, 0, Math.round(-e.deltaX * n * 16), Math.round(-e.deltaY * n * 16))
  }
  const send = (key, mods) => { d.step(EV.key, mods, key).then(place) }
  pen.onfocus = () => screen.classList.toggle('focus', pen.matches(':focus-visible') && !down)
  pen.onblur = () => { screen.classList.remove('focus'); composing = false }
  pen.onkeydown = e => {
    if (e.isComposing || composing) return
    const cmd = e.metaKey || e.ctrlKey, mods = (cmd ? 1 : 0) | (e.shiftKey ? 2 : 0) | (e.altKey ? 4 : 0)
    // The way out for who has no mouse: Escape twice leaves the device to the page.
    if (e.key === 'Tab' && pen.dataset.out) { delete pen.dataset.out; return }
    if (e.key === 'Escape') pen.dataset.out = '1'; else if (e.key !== 'Shift') delete pen.dataset.out
    if (cmd && ['?', '/'].includes(e.key) && ['laptop', 'help'].includes(d.key)) { e.preventDefault(); all.laptop.sys(10, 1); return }
    if (KEYS[e.key]) { e.preventDefault(); send(KEYS[e.key], mods); return }
    if (cmd && !e.altKey && ['a', 'c', 'x', 'z', 'f', 'n', 'l'].includes(e.key.toLowerCase())) { e.preventDefault(); send(e.key.toLowerCase().charCodeAt(0), mods) }
  }
  pen.oncompositionstart = () => { composing = true }
  pen.oncompositionend = e => { composing = false; if (e.data) d.type(e.data); d.match() }
  pen.oninput = e => {
    if (composing || e.isComposing) return
    // A phone's keyboard says "delete" without a key.
    if (e.inputType === 'deleteContentBackward') send(127, 0)
    else if (e.inputType === 'insertLineBreak') send(13, 0)
    else for (const c of e.data || '') c === ' ' ? d.step(EV.key, 0, 32) : d.type(c)
    // Of a secret not even the last character stays here.
    if (pen.type === 'password') pen.value = pen.value.replace(/[^•]/gu, '•')
  }
  pen.onpaste = e => { e.preventDefault(); const t = e.clipboardData.getData('text/plain'); if (t) d.type(t); look() }
}

/// To the visitor's clipboard. What the app wants there for a time only is taken out again then, but never what somebody copied
/// meanwhile elsewhere: the page may not look, so it leaves the clipboard alone once the visitor has been away from the page.
let copies = 0, leftPage = false
addEventListener('blur', () => { leftPage = true })
document.addEventListener('copy', () => { copies++ })
async function copied(d, text, ms) {
  const mine = ++copies
  try { await navigator.clipboard.writeText(text) } catch { note(d, 'The browser did not let it copy', 1800); return }
  note(d, ms ? `Copied, for ${Math.round(ms / 1000)} seconds` : 'Copied', 1600)
  if (!ms) return
  leftPage = false
  await sleep(ms)
  if (mine !== copies || leftPage || !document.hasFocus()) return
  try { await navigator.clipboard.writeText(''); note(d, 'Taken off the clipboard', 1600) } catch {}
}

/// What a node is, in words; of a secret field never whether anything is in it, for the app does not say.
function kind(n) {
  const on = n.flags & 5 ? 'on' : 'off', what = n.role === 72 ? 'secret field' : n.role === 8 ? 'field' : n.role === 9 ? `switch, ${on}` : n.role === 65 ? `check box, ${on}` : n.role === 12 ? `radio button, ${on}` : n.role === 73 ? 'menu button' : 'button'
  return n.role === 8 ? `${what}, ${n.name && n.value ? n.value : 'empty'}` : n.flags & 8 ? `${what}, dimmed` : what
}

/// What happened, for who listens: one place that is always there, and only its words change.
let news = [], newsAt = 0
function tell(text) {
  news.push(text)
  newsAt ||= setTimeout(() => { $('news').textContent = news.join('. '); news = []; newsAt = 0 }, 120)
}

/// The page's own words and buttons stand under a device, never on its screen.
const under = d => d.box.querySelector('.under')
function note(d, text, ms, picture) {
  d.box.querySelector('span.note')?.remove()
  const n = document.createElement('span')
  n.className = 'note'
  tell(`${NAME[d.key]}: ${text}`)
  if (picture) n.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${picture}</svg>`
  n.append(text)
  under(d).append(n)
  if (ms) setTimeout(() => n.remove(), ms)
  return n
}

// ---- files: what a device saves goes to the visitor and on the shelf; what it asks for is chosen there or on the visitor's own disk

const TYPES = { png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', csv: 'text/csv', txt: 'text/plain', md: 'text/plain', json: 'application/json', gif: 'image/gif', webp: 'image/webp', pdf: 'application/pdf' }
const ASKS = { 1: 'a file', 2: 'a picture', 3: 'a CSV file', 4: 'a file', 5: 'a photo' }
const ACCEPT = { 2: 'image/*', 3: '.csv', 5: 'image/*' }
let shelf = []
const pictured = x => x.type.startsWith('image/')
function out(d, { name, bytes, how }) {
  // What goes to the Trash goes off the shelf.
  if (how === 3 && name === 'Trash') { const at = shelf.findIndex(x => x.name === new TextDecoder().decode(bytes)); if (at >= 0) { URL.revokeObjectURL(shelf[at].url); shelf.splice(at, 1); stock() } note(d, 'In the Trash', 1800); return }
  if (how === 3) { sys.told(d, name, new TextDecoder().decode(bytes)); return }
  if (how === 2) { copied(d, new TextDecoder().decode(bytes), 0); return }
  // The app writes its own backup over the last one; what a person saves again gets a number, as a browser does it.
  const old = how === 1 ? shelf.findIndex(x => x.kept && x.name === name && x.from === d.key) : -1
  const dot = name.lastIndexOf('.'), type = TYPES[name.slice(dot + 1).toLowerCase()] || 'application/octet-stream'
  if (old < 0) for (let i = 2, first = name; shelf.some(x => x.name === name); i++) name = dot > 0 ? `${first.slice(0, dot)} ${i}${first.slice(dot)}` : `${first} ${i}`
  const x = { name, bytes, type, from: d.key, kept: how === 1, url: URL.createObjectURL(new Blob([bytes], { type })) }
  if (old < 0) shelf.push(x); else { URL.revokeObjectURL(shelf[old].url); shelf[old] = x }
  stock()
  // Dragged out: onto another device, or onto the page.
  if (d.gives !== undefined) { const to = d.gives; delete d.gives; if (to && all[to.key] === to && takes(to, x)) give(to, x); else note(d, 'On the shelf below', 2200); return }
  if (how === 1) { note(d, 'Backup on the shelf below', 2200); return }
  Object.assign(document.createElement('a'), { href: x.url, download: name }).click()
  note(d, 'Saved: downloaded, and on the shelf below', 3200)
}
/// Whether the device can do something with `x` now: a panel is open, or the app takes a picture that is dropped on it.
const takes = (d, x) => d && d.wants !== 6 && !['help', 'fill'].includes(d.key) && (d.wants ? ![2, 5].includes(d.wants) || pictured(x) : pictured(x) && ['locked', 'scanning', 'keyopen', 'checkkey', 'emergencypicture'].includes(d.said.screen))
function give(d, x) {
  tell(`${x.name} given to ${low(d)}`)
  front(d.key)
  const { wants, ticket } = d
  if (wants) { d.wants = 0; return d.chose(ticket, x.name, x.bytes.slice(0)) }
  return d.drop(x.bytes.slice(0))
}
let stocked = '', dragged = null
/// The shelf, and on each thing the devices that would take it now.
function stock() {
  const key = shelf.map(x => x.url + apps().filter(d => takes(d, x)).map(d => d.key)).join('|')
  // Not under a hand that is dragging: the drag would end.
  if (key === stocked || dragged) return
  stocked = key
  $('shelf').hidden = !shelf.length
  const at = document.activeElement?.dataset?.give
  $('shelf').querySelector('ul').replaceChildren(...shelf.map((x, i) => {
    const li = document.createElement('li'), sign = pictured(x) ? Object.assign(new Image(), { src: x.url, alt: '', draggable: false }) : Object.assign(document.createElement('span'), { className: 'file', textContent: 'file' })
    const what = Object.assign(document.createElement('span'), { className: 'what', textContent: x.name })
    what.append(Object.assign(document.createElement('small'), { textContent: `from ${low({ key: x.from })}` }))
    const save = Object.assign(document.createElement('a'), { href: x.url, download: x.name, textContent: 'Download' })
    save.setAttribute('aria-label', `Download ${x.name}`)
    li.append(sign, what, save)
    for (const d of apps()) if (takes(d, x)) {
      const b = Object.assign(document.createElement('button'), { type: 'button', textContent: `Give to ${low(d)}` })
      b.setAttribute('aria-label', `Give ${x.name} to ${low(d)}`); b.dataset.give = `${i} ${d.key}`
      b.onclick = () => give(d, x)
      li.append(b)
    }
    li.draggable = true
    li.ondragstart = e => { e.dataTransfer.setData('text/plain', x.name); e.dataTransfer.effectAllowed = 'copy'; dragged = x }
    li.ondragend = () => { dragged = null; soon() }
    return li
  }))
  if (at) $('shelf').querySelector(`[data-give="${at}"]`)?.focus()
}
const MOST = 64 << 20
const file = async (f, path = f.name) => ({ name: f.name, path, type: f.type || TYPES[f.name.split('.').pop().toLowerCase()] || '', bytes: await f.arrayBuffer() })
/// The files of a folder that was dropped, each with its path in it; the app leaves out more than 200 itself.
async function within(entry, at, out) {
  if (out.length > 200 || entry.name.startsWith('.')) return
  if (entry.isFile) { out.push([await new Promise((y, n) => entry.file(y, n)), at + entry.name]); return }
  const r = entry.createReader()
  for (let some; (some = await new Promise((y, n) => r.readEntries(y, n))).length;) for (const e of some) await within(e, at + entry.name + '/', out)
}
/// The device under a point, or the one it lies next to: a drop on the frame, or a little beside it, is meant for that one.
function nearest(x, y) {
  let best = null, far = 48
  for (const id in all) {
    if (id === 'help' || id === 'fill') continue
    const r = all[id].box.getBoundingClientRect(), d = Math.hypot(Math.max(r.left - x, 0, x - r.right), Math.max(r.top - y, 0, y - r.bottom))
    if (r.width && d < far) { far = d; best = all[id] }
  }
  return best
}
let over = null
/// What is held is over `d`, or over none: the page marks the device, and the app shows what it shows of it.
function hover(d, e) {
  if (over && over !== d) { over.box.classList.remove('over'); if (all[over.key] === over && over.key !== 'watch') over.files(1, 0, 0) }
  if (d && over !== d) d.box.classList.add('over')
  if (d && d.key !== 'watch' && !dragged && (over !== d || e.timeStamp - (d.overAt || 0) > 200)) { d.overAt = e.timeStamp; d.files(0, ...spot(d, e)) }
  over = d
}
const spot = (d, e) => { const r = d.screen.getBoundingClientRect(), c = (v, m) => Math.min(Math.max(v, 1), m - 1); return [c((e.clientX - r.left) * d.width / r.width, d.width), c((e.clientY - r.top) * d.height / r.height, d.height)] }
// From the shelf, or files of the visitor's own: read here, given to the app in this page, and sent nowhere.
addEventListener('dragover', e => {
  e.preventDefault()
  // A drag from the shelf that never told its end is over once a file from outside comes.
  if (e.dataTransfer.types.includes('Files')) dragged = null
  const d = nearest(e.clientX, e.clientY)
  e.dataTransfer.dropEffect = d && d.key !== 'watch' ? 'copy' : 'none'
  hover(d, e)
})
addEventListener('dragleave', e => { if (!e.relatedTarget) hover(null) })
addEventListener('drop', async e => {
  e.preventDefault()
  const d = nearest(e.clientX, e.clientY), x = dragged, at = d && spot(d, e), items = [...e.dataTransfer.items].map(i => i.webkitGetAsEntry?.()).filter(Boolean), plain = [...e.dataTransfer.files]
  dragged = null; hover(null); soon()
  if (!d) { tell('Drop it on a device'); return }
  if (d.key === 'watch') { note(d, 'It takes no files', 1800); return }
  if (x) { if (takes(d, x)) give(d, x); else land(d, [{ ...x, path: x.name }], at); return }
  try {
    const found = []
    if (items.length) for (const i of items) await within(i, '', found); else for (const f of plain) found.push([f, f.name])
    if (!found.length) { note(d, 'That holds no file', 1800); return }
    if (found.some(([f]) => f.size > MOST)) { note(d, 'Too large for the demo', 1800); return }
    const got = await Promise.all(found.map(([f, path]) => file(f, path)))
    if (all[d.key] === d) land(d, got, at)
  } catch (x) { console.info('drop:', x.message); note(d, 'The browser could not read it', 1800) }
})
/// Where the app reads a picture it goes that way; anything else is a file for the vault, as on a Mac.
function land(d, got, at) {
  front(d.key)
  const one = got.length === 1 && got[0]
  if (d.wants) { if (one && takes(d, one)) { give(d, one); return } note(d, 'It asks for ' + ASKS[d.wants], 1800); return }
  if (one && pictured(one) && ['scanning', 'keyopen', 'checkkey', 'emergencypicture'].includes(d.said.screen)) { give(d, one); return }
  tell(`${got.length === 1 ? got[0].name : got.length + ' files'} dropped on ${low(d)}`)
  // A folder is one thing to the app: it goes by the folder's path.
  const roots = [...new Set(got.map(g => '/dropped/' + g.path.split('/')[0]))]
  return d.files(2, ...at, got.map(g => ['/dropped/' + g.path, g.bytes]), roots)
}
/// The panel a device has open, as a Mac shows its own: here under the device.
function choosers() {
  for (const d of apps()) {
    const had = d.box.querySelector('.chooser')
    if (!d.wants || d.wants === 6) { if (had) { const mine = had.contains(document.activeElement); had.remove(); if (mine) d.pen?.focus({ preventScroll: true }) }; continue }
    if (had?.dataset.ticket === String(d.ticket)) continue
    had?.remove()
    const { ticket, wants } = d, box = Object.assign(document.createElement('div'), { className: 'chooser' }), button = (text, go) => { const b = Object.assign(document.createElement('button'), { type: 'button', textContent: text }); b.onclick = go; box.append(b); return b }
    const title = `${NAME[d.key]} asks for ${ASKS[wants]}`
    box.dataset.ticket = ticket
    box.setAttribute('role', 'dialog'); box.setAttribute('aria-label', title)
    box.append(Object.assign(document.createElement('b'), { textContent: title }))
    for (const x of [...shelf].reverse()) if (takes(d, x)) button(x.name, () => give(d, x)).append(Object.assign(document.createElement('small'), { textContent: `, saved on ${low({ key: x.from })}` }))
    for (const s of samples(wants, n => TYPES[n.split('.').pop()] || '')) button('An example: ' + s.name, async () => { const { x, lines } = await s.make(); if (lines) await ask(null, 'sample', { bytes: x.bytes.slice(0), lines }); if (d.wants && d.ticket === ticket) give(d, x) })
    const pick = Object.assign(document.createElement('input'), { type: 'file', hidden: true, accept: ACCEPT[wants] || '' })
    pick.onchange = async () => { if (pick.files[0]) { const x = await file(pick.files[0]); if (d.wants && d.ticket === ticket) give(d, x) } }
    box.append(pick)
    button('A file of yours…', () => pick.click())
    const no = () => { d.wants = 0; d.chose(ticket, '', null) }
    button('Cancel', no)
    box.onkeydown = e => { if (e.key === 'Escape') { e.stopPropagation(); no() } }
    d.box.append(box)
    box.querySelector('button').focus({ preventScroll: true })
    box.scrollIntoView({ block: 'nearest', behavior: still.matches ? 'auto' : 'smooth' })
    tell(title)
  }
}

// ---- the camera: a code on one screen, and another device held up to it

/// Whose code `d` could be held up to now; null: nobody's.
function codeFor(d) {
  if (!d || d.code) return null
  for (const s of apps()) {
    if (s === d || !s.code) continue
    const at = s.tree().screen, vault = at === 'hosting' || (at === 'showqr' && s.vault && ['Scan with your other device', 'Scan with your third device', 'Now scan with your third device'].some(t => has(s, tr(t))))
    // The app reads a code only where it is locked. A device of the vault that is open locks first.
    if (d.open && !(d.vault && vault)) continue
    if (!d.open && !['locked', 'scanning'].includes(d.tree().screen)) continue
    // An unlock, and "your other device", are for one that has the vault; "the new device" is for one that has none.
    if (vault && !d.vault) continue
    if (d.vault && at === 'showqr' && (has(s, tr('Scan with the new device')) || has(s, tr('Now scan with the new device')))) continue
    return s
  }
  return null
}
/// Locked, or on its Scan page: the app opens that by itself when another device of the vault shows a code.
const ready = d => !d.open && ['locked', 'scanning'].includes(d.tree().screen)
async function hold([shows, reads]) {
  if (reads.open) { await reads.lock(); await until(() => ready(reads)) }
  const ok = await reads.scan(APPS[shows.key])
  note(reads, ok ? 'Code seen' : 'No code there', 1200); front(reads.key); look()
  return ok
}
const held = (s, d) => hold([s, d]).catch(e => { if (e.message !== 'restarted') note(d, 'That did not go through', 1800) })

/// The two for whom `d` over `to` means something: who shows a code, and who reads it. The phone may be either.
const pairOf = (d, to) => !d || !to || d === to ? null : codeFor(d) === to ? [to, d] : codeFor(to) === d ? [d, to] : null
const liftable = d => d && d.key !== 'laptop' && !small.matches && !busy && apps().some(to => pairOf(d, to))
/// A phone in the hand: it follows the pointer, and over another device it is held up to it.
function lift(d, e, start = e) {
  const box = d.box, over = () => { const b = box.getBoundingClientRect(); return apps().find(to => { const a = to.box.getBoundingClientRect(); return pairOf(d, to) && b.left < a.right - 40 && b.right > a.left + 40 && b.top < a.bottom - 40 && b.bottom > a.top + 40 }) }
  const move = m => { box.style.transform = `translate(${m.clientX - start.clientX}px,${m.clientY - start.clientY}px) rotate(-2deg)`; const to = over(); for (const x of apps()) x.box.classList.toggle('over', x === to) }
  const end = m => {
    const to = m.type === 'pointerup' && over()
    for (const n of ['pointermove', 'pointerup', 'pointercancel']) removeEventListener(n, n === 'pointermove' ? move : end, true)
    for (const x of apps()) x.box.classList.remove('over')
    box.classList.remove('held'); box.style.transform = ''
    const pair = to && all[d.key] === d && pairOf(d, to)
    if (pair) held(...pair); else if (m.type === 'pointerup' && Math.hypot(m.clientX - start.clientX, m.clientY - start.clientY) > 20) note(d, 'Hold it over the other device', 1600)
  }
  box.classList.add('held')
  addEventListener('pointermove', move, true); addEventListener('pointerup', end, true); addEventListener('pointercancel', end, true)
  if (start !== e) move(e)
}
for (const id of ['phone', 'phone2']) $(id).onpointerdown = e => {
  if (e.button || !e.isPrimary || !liftable(all[id]) || e.target.closest('.screen, .under')) return
  e.preventDefault()
  lift(all[id], e)
}

function camera() {
  for (const d of apps()) {
    const s = busy ? null : codeFor(d), had = d.box.querySelector('button.note'), text = s && `${d.open ? 'Lock it and hold' : 'Hold'} up to ${s.key === 'phone2' ? 'Phone 2' : 'the ' + low(s)}'s code`
    if (s && !had) {
      const b = document.createElement('button')
      b.type = 'button'; b.className = 'note'; b.textContent = text
      b.onpointerdown = e => e.stopPropagation()
      b.onclick = e => {
        const s = codeFor(d), box = d.box.querySelector('.reader')
        // The button goes with the press. Who came by a key or a reader goes on in the device that read the code (`read`).
        if (box && (!e.detail || b.matches(':focus-visible'))) box.focus({ preventScroll: true })
        if (s) held(s, d)
      }
      under(d).append(b)
    } else if (!s) had?.remove()
    else if (had.textContent !== text) had.textContent = text
    if (d.key !== 'laptop') d.box.classList.toggle('lift', !!liftable(d))
  }
}

// ---- the path

const named = (d, text, set) => {
  text = tr(text)
  const ns = d.tree().nodes.filter(n => set.has(n.role) || (set === FIELD && n.role === 0 && n.text)).filter(n => !(n.flags & 8))
  return ns.find(n => n.text === text) || ns.find(n => n.text.startsWith(text)) || ns.find(n => n.text.includes(text))
}
const has = (d, text) => d.tree().nodes.some(n => n.text.includes(text))
/// Presses what a visitor would press, by its name, and waits until it is there.
async function press(d, text, most = 12000) {
  const mine = run, until = performance.now() + most
  front(d.key)
  for (;;) {
    if (mine !== run) throw Error('restarted')
    const n = named(d, text, PRESS)
    if (n) { if (!inline) await sleep(still.matches ? 40 : 380); await d.act(named(d, text, PRESS)?.id ?? n.id, false); return sleep(inline ? 8 : 60) }
    if (performance.now() > until) throw Error(`no "${text}" on the ${low(d)}`)
    await sleep(60)
  }
}
async function write(d, field, text) {
  const end = performance.now() + 4000
  let n
  while (!(n = named(d, field, FIELD)) && performance.now() < end) await sleep(60)
  if (!n) throw Error(`no field "${field}" on the ${low(d)}`)
  await d.act(n.id, true)
  if (inline) return d.type(text)
  for (const c of text) { await d.type(c); if (!still.matches) await sleep(24) }
}
async function until(what, most = 20000) { const mine = run, end = performance.now() + most; while (!what()) { if (mine !== run) throw Error('restarted'); if (performance.now() > end) throw Error('it took too long'); await sleep(80) } }

const LOGINS = [['bridge.example', 'ada', ''], ['amber.example', 'ada@mail.example', 'JBSWY3DPEHPK3PXP']]
// Fictional records, entered through the same forms as a visitor's own samples.
const EXAMPLES = [
  ['Wi-Fi', {'Network name':'Studio Guest', Password:'Studio-Demo-42'}],
  ['ID', {Kind:'Library card', Name:'Ada Example', Number:'LIB-2048', 'Issuer or country':'West Bay Library'}],
  ['Card', {'Bank or issuer':'Summit Credit', Cardholder:'Ada Example', Number:'5555555555554444', Expiry:'12/32', CVV:'456'}],
  ['Card', {'Bank or issuer':'Harbour Bank', Cardholder:'Ada Example', Number:'4111111111111111', Expiry:'09/31', CVV:'123'}],
  ['ID', {Kind:'Passport', Name:'Ada Example', Number:'DEMO00042', 'Issuer or country':'Utopia'}],
  ['Wi-Fi', {'Network name':'Cedar House', Password:'Cedar-Demo-24'}]
]
async function fillVault(d) {
  for (const x of [LOGINS[0], ['studio.example','ada'], ['mail.example','ada@example.com']]) await login(d,x,false)
  async function addItem([kind,fields]) {
    await press(d, 'Add')
    await press(d, kind)
    for (const [key,value] of Object.entries(fields)) await write(d,key,value)
    await press(d, 'Save')
    await until(() => !named(d,'Save',PRESS))
    if (named(d,'Back',PRESS)) await press(d,'Back')
  }
  for (const item of EXAMPLES.slice(0,3)) await addItem(item)
  await press(d,'Files')
  for (const note of ['Cabin check-in\nPick up the key at the marina after 3 pm.', 'Bike locker\nLocker 24 near the north entrance. Demo code 4082.']) {
    await press(d,'Add')
    await press(d,'New Note')
    await write(d,'Text',note)
    await press(d,'Back')
  }
  await until(() => all.phone.entries === d.entries)
  if (guided) await bookmark(1.17)
  await press(d,'Passwords')
  for (const item of EXAMPLES.slice(3)) await addItem(item)
}
async function login(d, [site, user, code], record = guided) {
  await press(d, 'Add'); await press(d, 'Login')
  if (record) await bookmark(1.42)
  await write(d, 'Site', site); await write(d, 'Username', user)
  if (record) await bookmark(1.60)
  await press(d, 'Generate password')
  if (code) { await press(d, 'Enter setup key'); await write(d, 'Setup key', code); await press(d, 'Add') }
  if (record) await bookmark(1.76)
  await press(d, 'Save')
  await until(() => d.entries > 0 && !named(d, 'Save', PRESS))
}

const STEPS = [
  { title: 'Make a vault', at: 'laptop', say: 'On the laptop press <b>Add vault</b>, then <b>This computer, a phone and an emergency key</b>, and give it a name.',
    done: s => s.vault || all.laptop.code,
    async show(l) { await press(l, 'Add vault'); await press(l, 'This computer, a phone'); await write(l, 'Vault name', 'Demo'); await write(l, 'Vault name again', 'Demo'); await press(l, 'Create vault'); await until(() => l.code) } },
  { title: 'Add the phone', at: 'phone', say: 'The laptop shows a code. Hold the phone up to it: drag the phone onto the laptop, or press the button on it.',
    done: s => s.both,
    async show(l, p) { await until(() => l.code); await hold([l, p]); await until(() => seen.both) } },
  { title: 'Keep an emergency key', at: 'laptop', say: 'It opens the vault with one device, if the other is lost. Make one here, as a <b>QR code</b> or a <b>Picture</b>. <b>Save to Files</b> downloads it and puts it on the shelf below; <b>Choose image</b> gives it back for the check. Or press <b>Saved on my other device</b> on both to skip it.',
    done: s => s.opened,
    async show(l, p) { for (const d of [p, l]) if (d.at !== 'unlocked') await press(d, 'Saved on my other device'); await until(() => seen.opened) } },
  { title: 'Let a watch help', at: 'watch', say: 'A watch can help the phone unlock. It never gets the vault. This one is only a sketch: press the tick.',
    done: s => s.watch,
    async show(l, p, w) { await w.told(1); front('watch'); await sleep(700); await press(w, 'Be a co-signer'); await until(() => w.open) } },
  { title: 'Add logins', at: 'laptop', say: 'Press <b>+</b>, <b>Login</b>, fill it in and save. Give one a 2FA code with <b>Enter setup key</b>: JBSWY3DPEHPK3PXP is a made-up one. Watch it arrive on the phone.',
    done: s => s.logins >= 2,
    async show(l) { for (const x of LOGINS.slice(Math.min(1, l.entries))) await login(l, x); await until(() => all.phone.entries >= 2) } },
  { title: 'Search', at: 'phone', say: 'On the phone type a few letters into <b>Search</b>.',
    done: s => s.searched,
    async show(l, p) { front('phone'); await write(p, 'Search', 'amb'); await sleep(900) } },
  { title: 'Lock, then Get', at: 'laptop', say: 'Press <b>Lock</b> on the laptop. While locked it still finds one login at a time: type <b>amber</b> and press <b>Get</b>.',
    done: s => s.got,
    async show(l) { if (l.open) { while (named(l, 'Back', PRESS)) await press(l, 'Back'); await press(l, 'Lock') } await until(() => !l.open); if (!inline) await sleep(1200); await write(l, 'Site, App or File', 'amber'); if (guided) await bookmark(2.42); await press(l, 'Get'); await until(() => seen.got) } },
  { title: 'Ask the phone for the 2FA code', at: 'phone', say: 'The locked laptop has only half of that code. The phone has the other half: press <b>Show code</b> on it.',
    done: s => s.code,
    async show(l, p) { await press(p, 'Show code'); await until(() => seen.code) } },
  { title: 'Unlock with the other device', at: 'laptop', say: 'Lock the phone too. On the laptop empty the field, press <b>Unlock</b>, type the vault\'s name, and hold the phone up to the code: both open.',
    done: s => s.again,
    async show(l, p) {
      if (named(p, 'Done', PRESS)) await press(p, 'Done')
      if (p.open) { await p.lock(); await until(() => !p.open) }
      // What Get found steps aside when its field is empty.
      const f = named(l, 'Site, App or File', FIELD)
      if (f && !named(l, 'Unlock', PRESS)) { await l.act(f.id, true); await l.step(EV.key, 1, 97); await l.step(EV.key, 0, 127) }
      await press(l, 'Unlock'); await write(l, 'Vault name', 'Demo'); await press(l, 'Unlock'); await until(() => l.code); await sleep(600); await hold([l, p]); await until(() => l.open)
    } },
  { title: 'Add a third device', optional: true, at: 'laptop', say: 'If you like: press <b>Add a phone</b>, at the top. On the laptop: the gear, <b>Settings</b>, then <b>Add device</b>. Hold up the first phone to its code, then Phone 2 to the next one. After that any two open the vault.',
    done: s => s.third,
    async show(l, p) {
      if (!all.phone2) await second(true)
      const n = all.phone2
      while (named(l, 'Back', PRESS)) await press(l, 'Back')
      if (!named(l, 'Add device', PRESS)) await press(l, 'Settings')
      await press(l, 'Add device'); await until(() => l.code && has(l, 'Scan with your other device'))
      if (p.open) { await p.lock(); await until(() => ready(p)) }
      await sleep(600); await hold([l, p]); await until(() => l.code && has(l, 'Now scan with the new device'))
      await sleep(600); await hold([l, n]); await until(() => seen.third && p.open)
    } },
]
const DONE = { title: 'That is the path', say: 'Go on as you like: notes, cards, files, <b>Password health</b>, <b>Settings</b>. Restart demo begins anew with nothing kept.' }

/// What has happened so far, read off the screens.
function learn() {
  const { laptop: l, phone: p, watch: w } = all
  const was = { ...seen }
  if (l.vault || p.vault || l.code) seen.vault ||= l.vault || p.vault
  const lt = l.tree(), pt = p.tree(), text = t => t.nodes.map(n => n.text).join('\n'), ls = text(lt), ps = text(pt)
  if (/^emergency|^unlocked|^keepbackup/.test(pt.screen)) seen.both = true
  l.at = lt.screen; p.at = pt.screen
  // The vault is open on both, and its list is what they show.
  if (l.at === 'unlocked' && p.at === 'unlocked') seen.opened = true
  if (w.open) seen.watch = true
  for (const d of apps()) { if (d.entries > (d.heard || 0)) tell(`${NAME[d.key]}: ${d.entries} ${d.entries === 1 ? 'entry' : 'entries'}`); d.heard = d.entries }
  const word = t => tr(t).replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  seen.logins = Math.max(seen.logins || 0, l.entries, p.entries)
  if (new RegExp(`${word('Search')} / .`).test(ls + '\n' + ps)) seen.searched = true
  if (seen.logins && !l.open && ls.includes(tr('Copy password')) && lt.screen === 'locked') seen.got = true
  if (seen.got && (ps.includes(tr('Copy code')) || /seconds left/.test(ps)) && (ps.includes(tr('One-time code')) || /2FA/.test(ps))) seen.code = true
  if (was.shut && l.open) seen.again = true
  if (seen.logins && l.at === 'locked' && l.vault) seen.shut = true
  if (l.open && all.phone2?.open && all.phone2.tree().screen === 'unlocked') seen.third = true
  // The sketch of a watch hears what the phone did.
  if (seen.opened && !was.opened) w.told(1)
  if (was.pshut && p.open) w.told(2)
  seen.pshut = p.vault && !p.open
  if (seen.code && !was.code) w.told(3)
}
const at = () => { const i = STEPS.findIndex(s => !s.done(seen)); return i < 0 ? STEPS.length : i }
let drawn = ''
function look() {
  if (!all.watch?.said.nodes.length || !all.phone.said.screen) return
  learn(); camera(); choosers(); stock(); sys.draw()
  const i = at(), s = STEPS[i] || DONE
  const key = i + ' ' + busy
  if (key !== drawn) {
    drawn = key
    $('count').textContent = i < STEPS.length ? s.optional ? 'One more, if you like' : `Step ${i + 1} of ${STEPS.filter(x => !x.optional).length}` : 'Done'
    $('dots').replaceChildren(...STEPS.map((x, n) => { const l = document.createElement('li'); l.className = n < i ? 'done' : n === i ? 'now' : ''; l.title = x.title; l.append(Object.assign(document.createElement('span'), { className: 'heard', textContent: x.title + (n < i ? ', done' : '') })); if (n === i) l.setAttribute('aria-current', 'step'); return l }))
    $('title').textContent = s.title
    $('say').innerHTML = s.say.replace(/<b>(.*?)<\/b>/g, (_, t) => `<b>${tr(t)}</b>`)
    if (guiding && !busy) tell(`${$('count').textContent}: ${s.title}. ${$('say').textContent}`)
    $('show').hidden = !s.show
    $('show').disabled = busy
    $('show').textContent = busy ? 'Showing…' : 'Show me'
    for (const b of $('tabs').children) b.classList.toggle('calls', b.dataset.to === s.at && !b.classList.contains('on'))
  }
  read()
}
let waits = 0
const soon = () => { waits ||= setTimeout(() => { waits = 0; look() }, 250) }

function front(id) {
  if (guided) return
  displayDevice(id)
}
function displayDevice(id) {
  for (const b of $('tabs').children) { b.classList.toggle('on', b.dataset.to === id); b.setAttribute('aria-pressed', b.dataset.to === id) }
  for (const x in NAME) $(x).classList.toggle('front', x === id)
}
/// What the screens say, for who cannot see them: each device's controls as real ones, beside its picture, with their states.
function read() {
  for (const id in all) {
    const d = all[id], box = d.box.querySelector('.reader') || d.box.appendChild(Object.assign(document.createElement('div'), { className: 'reader', tabIndex: -1 }))
    d.match?.()
    const nodes = d.tree().nodes.filter(n => n.text), key = nodes.map(n => [n.id, n.role, n.flags, n.text]).join('\n')
    if (d.read === key && box.childNodes.length) continue
    d.read = key
    const had = box.contains(document.activeElement)
    box.setAttribute('role', 'group'); box.setAttribute('aria-label', low(d) + ' screen')
    // Each part stays the element it was, and only what is new in it changes: who is reading keeps the place while a code ticks.
    const old = new Map([...box.children].map(e => [e.dataset.node, e])), want = []
    for (const n of nodes) {
      const name = `${id}${n.id}`, fresh = part(d, n), e = old.get(name)
      if (!e || e.tagName !== fresh.tagName) { want.push(fresh); continue }
      old.delete(name)
      if (e.textContent !== fresh.textContent) e.textContent = fresh.textContent
      for (const a of [...e.attributes]) if (!fresh.hasAttribute(a.name) && !(a.name === 'tabindex' && e === document.activeElement)) e.removeAttribute(a.name)
      for (const a of fresh.attributes) if (e.getAttribute(a.name) !== a.value) e.setAttribute(a.name, a.value)
      e.onclick = fresh.onclick
      want.push(e)
    }
    for (const e of [...box.children]) if (!want.includes(e)) e.remove()
    want.forEach((e, i) => { if (box.children[i] !== e) box.insertBefore(e, box.children[i] || null) })
    if (!had || (box.contains(document.activeElement) && document.activeElement !== box && !document.activeElement.disabled)) continue
    // What was pressed went with its screen: the place is where the app has its cursor, or the new screen's name, if that stands
    // before everything but Back, or its first part.
    const head = want.findIndex(e => e.tagName === 'H3'), first = want.findIndex(e => e.tagName === 'BUTTON' && !/^(Back|Lock)$/.test(e.textContent))
    const place = d.focus?.field && d.pen ? d.pen : head >= 0 && (first < 0 || head < first) ? want[head] : want.find(e => !e.disabled && !/^software key$/.test(e.textContent)) || box
    if (!place.hasAttribute('tabindex')) place.tabIndex = -1
    place.focus({ preventScroll: true })
  }
}
function part(d, n) {
  const field = FIELD.has(n.role), e = document.createElement(PRESS.has(n.role) || field ? 'button' : n.role === 5 ? 'h3' : 'p')
  e.textContent = field ? n.name || n.value : n.text
  e.dataset.node = d.key + n.id
  e.tabIndex = -1
  if (e.tagName !== 'BUTTON') { if (n.role !== 5) e.removeAttribute('tabindex'); return e }
  const on = String(!!(n.flags & 5))
  e.type = 'button'; e.disabled = !!(n.flags & 8)
  if (n.role === 9 || n.role === 65) { e.setAttribute('role', n.role === 9 ? 'switch' : 'checkbox'); e.setAttribute('aria-checked', String(!!(n.flags & 1))) }
  else if (n.role === 12) { e.setAttribute('role', 'radio'); e.setAttribute('aria-checked', on) }
  else if (n.role === 66 || n.flags & 16) e.setAttribute('aria-pressed', on)
  if (n.role === 73) { e.setAttribute('aria-haspopup', 'menu'); e.setAttribute('aria-expanded', String(!!(n.flags & 2))) }
  if (field) e.setAttribute('aria-description', kind(n))
  e.onclick = () => {
    // The press itself moves the cursor: the reader hears the box or the new place, not both.
    d.pressed = true
    const done = d.act(n.id, field)
    if (field) { d.pen.type = n.role === 72 ? 'password' : 'text'; d.pen.focus({ preventScroll: true }) }
    done.then(() => { look(); d.pressed = false })
  }
  return e
}

$('show').onclick = async () => {
  const i = at(), mine = run
  if (busy || !STEPS[i]) return
  let failed = false
  busy = true; look()
  try { await STEPS[i].show(all.laptop, all.phone, all.watch) } catch (e) { if (mine === run) { console.warn('guide:', e.message); failed = true } }
  if (mine === run) { busy = false; look(); if (failed) $('say').textContent = 'That did not go through from here. Do the step by hand, or restart the demo.' }
}
$('skip').onclick = () => { guiding = false; $('guide').hidden = true; fit() }
$('tabs').onclick = e => { if (e.target.dataset.to === 'phone2' && !all.phone2) second(true); else if (e.target.dataset.to) { front(e.target.dataset.to); drawn = drawn && drawn + '.'; look() } }
$('restart').onclick = () => {
  // The worker closes the devices and begins anew. One that stopped, or does not answer, is ended with everything in it.
  if (dead || asked.size > 200) { worker?.terminate(); worker = null; dead = false }
  for (const [, not] of asked.values()) not(Error('restarted'))
  asked.clear()
  for (const id in all) clear(all[id])
  for (const x of shelf) URL.revokeObjectURL(x.url)
  dragged = null; hover(null)
  shelf = []; stock(); filled = null; others.reset()
  all = {}; busy = false; moving = false; tabs(); $('more').hidden = $('morephone').hidden = $('ghost').hidden = true; drawn = ''; guiding = true; window.demo.ready = false
  $('loading').hidden = false; $('loading').textContent = 'Starting anew…'
  displayDevice('laptop'); open()
}
const sys = around({ all: () => all, note, tell, still, look, typed: n => TYPES[n.slice(n.lastIndexOf('.') + 1).toLowerCase()] || 'application/octet-stream', name: d => NAME[d.key], help: helps, second })
const others = programs({ all: () => all, bot: a => ask(null, 'bot', a), name: d => NAME[d.key], copy: t => copied(all.laptop, t, 60000), fill: a => autofill(a).catch(e => { console.error(e); return null }), fillEnd: () => endFill().catch(stopped), fillBox: () => $('fill'), fillHome: () => document.querySelector('main').append($('fill')) })
window.demo = { ready: false, get all() { return all }, get seen() { return seen }, get shelf() { return shelf }, ask: (call, args) => ask(null, call, args) }
// Inline playback uses the app's own accessible actions and the same virtual
// devices as the standalone guide. Never seed a vault with visitor data.
const timeline = (action, time) => ask(null, 'tour', {action,time})
async function bookmark(time) {
  await timeline('mark',time)
  await timeline('prepare')
}
if (inline) {
  let focus = 'laptop', seeking = false, requested
  window.demo.seek = async (position, phone) => {
    if (!guided) return
    const id = phone > .5 ? 'phone' : 'laptop'
    if (id !== focus || !$(id).classList.contains('front')) displayDevice(focus = id)
    for (const key of ['laptop','phone']) {
      const a = key === 'phone' ? phone : 1-phone
      const style = $(key).style
      style.setProperty('--zoom', .96+.04*a)
      style.setProperty('--light', .81+.19*a)
      style.setProperty('--rise', (1-a)*7+'px')
    }
    // Coalesce wheel bursts while the worker is busy rendering an app action.
    requested = position
    if (seeking) return
    seeking = true
    try {
      while (requested !== undefined && guided) {
        const next = requested
        requested = undefined
        await timeline('seek',next)
      }
    } finally { seeking = false }
  }
  window.demo.release = async () => {
    guided = false
    document.documentElement.classList.remove('guided')
    await timeline('release')
    await ask(null,'dress',{dark:true,still:still.matches})
    await fit()
  }
  window.demo.restart = () => $('restart').click()
  window.demo.swap = () => front($('phone').classList.contains('front') ? 'laptop' : 'phone')
}
if (inline) window.demo.advance = async index => {
  const {laptop: l, phone: p} = all
  busy = true
  try {
    if (guided) await timeline('prepare')
    if (index < 2) await STEPS[index].show(l, p)
    if (index === 2) {
      await STEPS[2].show(l, p)
      await fillVault(l)
      if (guided) await bookmark(1.32)
      await login(l, LOGINS[1])
      await until(() => p.entries === l.entries)
    }
    if (index === 3) {
      await STEPS[6].show(l, p)
      if (guided) await bookmark(2.67)
      await STEPS[7].show(l, p)
    }
    if (index === 4) {
      if (named(p, 'Done', PRESS)) await press(p, 'Done')
      await p.lock()
      await until(() => !p.open)
      if (guided) await bookmark(3.58)
      await press(p, 'Unlock')
    }
    if (guided) await timeline('mark',index)
  } finally { busy = false; look() }
}
displayDevice('laptop')
open()
