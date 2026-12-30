// What a Mac has around the app's window and a page has not: a row's menu, the field for a date, the camera, Quick Look, help's own window, and what
// the system tells the app (it sleeps, nobody is there, the window closes). Named stand-ins, laid over the device or under the page.
const make = (tag, props = {}, ...kids) => { const e = Object.assign(document.createElement(tag), props); e.append(...kids); return e }
const button = (textContent, onclick, more = {}) => make('button', { type: 'button', textContent, onclick, ...more })
const two = n => String(n).padStart(2, '0')

/// `Dev.more` (blood/web/exports.blood), as an object.
export function parse(text) {
  const m = { lines: [] }
  for (const l of (text || '').split('\n')) {
    const p = l.split('\t'), n = p.slice(1).map(Number)
    if (p[0] === 'menu') m.menu = { x: n[0], y: n[1] }
    else if (p[0] === 'line') m.lines.push({ line: n[0], more: n[1], on: !!n[2], name: p[4] })
    else if (p[0] === 'day') m.day = { x: n[0], y: n[1], w: n[2], h: n[3], day: `${String(n[4]).padStart(4, '0')}-${two(n[5])}-${two(n[6])}` }
    else if (p[0] === 'camera') m.camera = { x: n[0], y: n[1], w: n[2], h: n[3], of: p[5] }
    else if (p[0]) m[p[0]] = p[1] || true
  }
  return m
}

/// What a camera can be shown here: each is a made-up one.
const SHOWN = {
  setup: ['A 2FA code of an example site', 'otpauth://totp/Example:ada?secret=JBSWY3DPEHPK3PXP&issuer=Example'],
  wifi: ['A Wi-Fi network\'s code', 'WIFI:T:WPA;S:Harbour Cafe;P:made-up-key-1;;'],
  transfer: ['Codes of Google Authenticator', 'otpauth-migration://offline?data=' + encodeURIComponent('CiQKCkhlbGxvId6tvu8SB2V4YW1wbGUaB0V4YW1wbGUgASgBMAIQARgBIAA=')],
  way: ['A passkey sign-in code', 'FIDO:/13086400838107303667332719012595115747821895775708323189557153075146383351399743589971313508078026948312026786722471666005727649643501784024544726574771401798171307406596245'],
}

/// `x`: what the page gives this file (demo.js).
export function around(x) {
  const { note, tell, still } = x, z = d => d.screen.clientWidth / d.width
  const put = (d, e, r) => { const k = z(d); Object.assign(e.style, { left: r.x * k + 'px', top: r.y * k + 'px', width: r.w * k + 'px', height: r.h * k + 'px' }) }
  const back = d => d.pen?.focus({ preventScroll: true })

  // ---- a row's menu: what is in it the app says (`row_choices`)
  function menu(d, m) {
    const had = d.box.querySelector('.rowmenu'), key = m.menu && JSON.stringify([m.menu, m.lines])
    if (had && had.dataset.key === key) return
    const mine = had?.contains(document.activeElement)
    had?.remove()
    if (!m.menu) { if (mine) back(d); return }
    const box = make('div', { className: 'rowmenu' }), items = []
    box.dataset.key = key; box.setAttribute('role', 'menu')
    const gone = (line, more) => { box.remove(); if (d.has) d.has.menu = null; back(d); d.pick(line, more) }
    const line = (l, parent) => { const b = button(l.name, () => gone(l.line, l.more), { disabled: !l.on, tabIndex: -1 }); b.setAttribute('role', 'menuitem'); items.push(b); parent.append(b); return b }
    for (const l of m.lines.filter(l => l.more < 0)) {
      const under = m.lines.filter(u => u.line === l.line && u.more >= 0)
      if (!under.length) { line(l, box); continue }
      const sub = make('div', { hidden: true, className: 'sub' }), b = line({ ...l, on: true }, box)
      sub.setAttribute('role', 'group'); sub.setAttribute('aria-label', l.name)
      b.setAttribute('aria-haspopup', 'menu'); b.setAttribute('aria-expanded', 'false')
      b.onclick = () => { sub.hidden = !sub.hidden; b.setAttribute('aria-expanded', String(!sub.hidden)); box.scrollTop = box.scrollHeight; if (!sub.hidden) sub.querySelector('button:enabled')?.focus({ preventScroll: true }) }
      for (const u of under) line(u, sub)
      box.append(sub)
    }
    box.onkeydown = e => {
      const at = items.filter(b => !b.disabled && b.offsetParent), i = at.indexOf(document.activeElement)
      if (e.key === 'Escape' || e.key === 'Tab') gone(-1, -1); else if (e.key === 'ArrowDown') at[(i + 1) % at.length]?.focus(); else if (e.key === 'ArrowUp') at[(i - 1 + at.length) % at.length]?.focus(); else return
      e.preventDefault(); e.stopPropagation()
    }
    box.onpointerdown = e => e.stopPropagation()
    d.screen.append(box)
    const k = z(d)
    box.style.left = Math.max(4, Math.min(m.menu.x * k, d.screen.clientWidth - box.offsetWidth - 4)) + 'px'
    box.style.top = Math.max(4, Math.min(m.menu.y * k, d.screen.clientHeight - box.offsetHeight - 4)) + 'px'
    items.find(b => !b.disabled)?.focus({ preventScroll: true })
    tell('Menu: ' + m.lines.filter(l => l.more < 0).map(l => l.name).join(', '))
  }

  // ---- a date: the browser's own field, where the Mac's stands
  function day(d, m) {
    let e = d.screen.querySelector('input.day')
    if (!m.day) { e?.remove(); return }
    if (!e) {
      e = make('input', { type: 'date', className: 'day' }); e.setAttribute('aria-label', 'Date, ' + d.key)
      for (const n of ['onpointerdown', 'onkeydown', 'onwheel', 'onpointerup']) e[n] = v => v.stopPropagation()
      e.onchange = () => { const [y, mo, da] = e.value.split('-').map(Number); if (y && mo && da) d.sys(8, y, mo, da) }
      d.screen.append(e)
    }
    put(d, e, m.day)
    if (e.value !== m.day.day && document.activeElement !== e) e.value = m.day.day
  }

  // ---- the camera: what is held before it here, or the visitor's own, if they say so
  function camera(d, m) {
    let e = d.screen.querySelector('.camera')
    if (!m.camera) { if (e) { e.stop?.(); e.remove() }; return }
    if (!e || e.dataset.of !== m.camera.of) {
      e?.stop?.(); e?.remove()
      e = make('div', { className: 'camera' }); e.dataset.of = m.camera.of
      e.onpointerdown = e.onpointerup = v => v.stopPropagation()
      const say = make('p', { textContent: m.camera.of === 'way' ? 'The camera, a stand-in. Hold the device that shows a code up to it, by the button under this one.' : 'The camera, a stand-in.' })
      e.append(say)
      const shown = SHOWN[m.camera.of]
      if (shown) e.append(button('Show it: ' + shown[0], async () => { if (!await d.seen(0, 0, shown[1])) say.textContent = 'No code there' }))
      e.append(button('Use this computer\'s camera', () => own(d, e, say)))
      d.screen.append(e)
    }
    put(d, e, m.camera)
  }
  async function own(d, e, say) {
    let stream
    try { stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: 'environment' } }) } catch { say.textContent = 'The browser gave no camera.'; return }
    if (!e.isConnected) { for (const t of stream.getTracks()) t.stop(); return }
    const v = make('video', { muted: true, playsInline: true, srcObject: stream }), c = document.createElement('canvas')
    e.stop = () => { for (const t of stream.getTracks()) t.stop(); v.srcObject = null; e.stop = null }
    e.replaceChildren(v)
    await v.play().catch(() => {})
    const reader = 'BarcodeDetector' in window && (await BarcodeDetector.getSupportedFormats()).includes('qr_code') ? new BarcodeDetector({ formats: ['qr_code'] }) : null
    // Four times a second. Nothing of the picture is kept, and none leaves the page.
    while (e.stop && e.isConnected) {
      if (v.videoWidth) {
        if (reader) { const t = (await reader.detect(v).catch(() => []))[0]?.rawValue; if (t) await d.seen(0, 0, t) }
        else { const k = Math.min(1, 640 / v.videoWidth); c.width = Math.round(v.videoWidth * k); c.height = Math.round(v.videoHeight * k); const g = c.getContext('2d', { willReadFrequently: true }); g.drawImage(v, 0, 0, c.width, c.height); await d.seen(c.width, c.height, g.getImageData(0, 0, c.width, c.height).data.buffer) }
      }
      await new Promise(r => setTimeout(r, 250))
    }
  }

  // ---- the window is closed, or the app was quit
  function cover(d, m) {
    const why = m.quit ? 'quit' : m.closed ? 'closed' : '', had = d.screen.querySelector('.cover')
    if ((had?.dataset.why || '') === why) return
    had?.remove()
    if (!why) return
    const e = make('div', { className: 'cover' }, make('p', { textContent: why === 'quit' ? 'Vulti is not running. What it saved is still there.' : 'The window is closed. Vulti goes on for SSH.' }), button('Open Vulti', () => d.sys(6)))
    e.dataset.why = why
    e.onpointerdown = e.onpointerup = v => v.stopPropagation()
    d.screen.append(e)
    tell(e.firstChild.textContent)
  }

  // ---- Quick Look
  async function look(d) {
    const had = d.screen.querySelector('.look')
    if (d.wants !== 6) { had?.remove(); return }
    if (had?.dataset.ticket === String(d.ticket)) return
    had?.remove()
    const { ticket } = d, e = make('div', { className: 'look' })
    e.dataset.ticket = ticket; e.setAttribute('role', 'dialog')
    e.onpointerdown = e.onpointerup = e.onwheel = v => v.stopPropagation()
    d.screen.append(e)
    const got = await d.look(ticket)
    if (!got || !e.isConnected) { e.remove(); return }
    const type = x.typed(got.name), url = URL.createObjectURL(new Blob([got.bytes], { type }))
    const close = () => { URL.revokeObjectURL(url); e.remove(); d.wants = 0; d.chose(ticket, got.name, new ArrayBuffer(0)); back(d) }
    e.setAttribute('aria-label', 'Quick Look: ' + got.name)
    const body = type.startsWith('image/') ? make('img', { src: url, alt: got.name }) : /^text\/|json/.test(type) ? make('pre', { textContent: new TextDecoder().decode(got.bytes) }) : make('p', { textContent: 'A page can show pictures and texts. This one it can only give you.' })
    e.append(make('header', {}, make('b', { textContent: got.name }), make('a', { href: url, download: got.name, textContent: 'Download' }), button('Close', close)), body)
    e.onkeydown = v => { if (v.key === 'Escape') { v.stopPropagation(); close() } }
    e.querySelector('button').focus({ preventScroll: true })
    tell('Quick Look: ' + got.name)
  }

  // ---- what the app told the system
  const TOLD = {
    Site: t => 'Would open ' + t.replace(/^https?:\/\//, '').slice(0, 60), Mail: () => 'Would open a mail', Finder: t => 'Would show in Finder: ' + t.split('/').pop(), Camera: () => 'Camera allowed: open it again', Safari: () => 'Would open Safari\'s settings',
    AutoFill: () => 'Would open System Settings, AutoFill', Remind: t => 'A reminder is set: ' + t, Login: t => t === 'on' ? 'Opens at login' : 'No longer opens at login',
  }
  const told = (d, what, text) => note(d, TOLD[what]?.(text) || what, 3000)

  // ---- the section under the devices
  const bar = document.getElementById('around'), who = bar.querySelector('select')
  const here = () => x.all()[who.value] || x.all().laptop
  const SYS = [
    ['Sleep', d => d.sys(1), 'The computer sleeps: the vault locks'], ['Lock screen', d => d.sys(2), 'The screen locks: the vault locks'], ['Other account', d => d.sys(3), 'Another account is switched to: the vault locks'],
    ['15 minutes pass', d => d.sys(9, 910), 'Nobody touches it for 15 minutes: the vault locks'], ['Close window', d => d.sys(5), 'The app\'s window closes'], ['Quit', d => d.sys(7), 'The app ends'],
    ['Vulti Help', d => d.sys(10, 1), 'Help\'s own window, Command-?', 'laptop'], ['Open a 2FA link', d => d.sys(11, 0, 0, 0, SHOWN.setup[1]), 'As a website\'s otpauth: link does'],
    ['Refuse the camera', d => d.sys(13, 1), 'As in System Settings; the app\'s own button allows it again'], ['Second account', () => x.second(!x.all().phone2, true), 'Another account of this Mac, with its own Vulti; again: it goes', 'laptop'], ['Photo from iPhone', d => photo(d), 'File, Import from iPhone: with the vault open'],
  ]
  function photo(d) {
    const pick = make('input', { type: 'file', accept: 'image/*' })
    pick.onchange = async () => { if (pick.files[0]) await d.photo(await pick.files[0].arrayBuffer()) }
    pick.click()
  }
  const list = bar.querySelector('ul')
  list.replaceChildren(...SYS.map(([name, go, what, only]) => { const b = button(name, async () => { const d = here(); if (d) { await go(d); tell(`${name}: ${x.name(d)}`); x.look() } }, { title: what, className: 'quiet' }); b.dataset.only = only || ''; return make('li', {}, b, make('small', { textContent: what })) }))
  const devices = () => {
    const all = Object.keys(x.all()).filter(k => ['laptop', 'phone', 'phone2'].includes(k)), key = all.join()
    if (who.dataset.key !== key) { const was = who.value; who.dataset.key = key; who.replaceChildren(...all.map(k => make('option', { value: k, textContent: x.name(x.all()[k]) }))); if (all.includes(was)) who.value = was }
    for (const b of list.querySelectorAll('button')) b.disabled = !!b.dataset.only && b.dataset.only !== who.value
  }
  who.onchange = devices

  return {
    told,
    /// After each change of a device: what is to lie over it now.
    draw() {
      devices()
      for (const k in x.all()) {
        const d = x.all()[k]
        if (!d.pen || k === 'watch' || k === 'help' || k === 'fill') continue
        if (d.moreText !== d.more) { d.moreText = d.more; d.has = parse(d.more) }
        const m = d.has || { lines: [] }
        menu(d, m); day(d, m); camera(d, m); cover(d, m); look(d)
        d.screen.classList.toggle('carries', !!m.carry)
        if (k === 'laptop') x.help(!!m.help)
      }
    },
  }
}
