// The other programs of a computer that speak to Vulti: a website with the browser's extension, AutoFill over it, an AI agent, and ssh. Each is a small one of
// this page; what it asks goes to the app by the app's own door (`app.doors`), and what comes back is the app's own answer. The websites are made up, and here.
const make = (tag, props = {}, ...kids) => { const e = Object.assign(document.createElement(tag), props); e.append(...kids); return e }
const button = (textContent, onclick, more = {}) => make('button', { type: 'button', textContent, onclick, ...more })
const sleep = ms => new Promise(r => setTimeout(r, ms))
const field = (label, props = {}) => { const input = make('input', { type: 'text', autocomplete: 'off', spellcheck: false, ...props }); return { input, row: make('label', { className: 'line' }, make('span', { textContent: label }), input) } }
const hex = b => [...new Uint8Array(b)].map(x => x.toString(16).padStart(2, '0')).join('')
const unhex = s => Uint8Array.from(s.match(/../g) || [], x => parseInt(x, 16))
const SITES = ['amber.example', 'bridge.example', 'shop.example', 'bridges.example', 'code.example']

/// `x`: what the page gives this file (demo.js).
export function programs(x) {
  const root = document.getElementById('programs'), body = root.querySelector('.pane'), laptop = () => x.all().laptop
  let turn = 0
  /// One message and its answer; null when the app has none within `most` (a person has to say yes first, and did not) or the demo began anew.
  async function door(from, program, message, most = 180000) {
    const mine = turn, d = laptop(), n = await d.lay(from, program, message)
    for (const end = performance.now() + most; performance.now() < end; await sleep(120)) {
      if (mine !== turn || laptop() !== d) return null
      const r = await d.reply(n, typeof message === 'string')
      // ssh's answers come with their length before them, as on its socket.
      if (r !== null && r !== undefined) return from === 3 ? r.slice(4) : r
    }
    return null
  }
  const ask = async m => { const r = await door(0, '', JSON.stringify(m)); try { return JSON.parse(r) || { ok: false, error: 'No answer' } } catch { return { ok: false, error: 'No answer' } } }

  // ---------------------------------------------------------------- a website, and the extension beside it

  function browser() {
    const site = make('select', { ariaLabel: 'Website' }, ...SITES.map(s => make('option', { textContent: s })))
    const user = field('Username'), pass = field('Password', { type: 'password' }), code = field('One-time code', { inputMode: 'numeric' }), fresh = field('New password', { type: 'password' }), card = field('Card number')
    const said = make('p', { className: 'said', role: 'status' }), popup = make('div', { className: 'popup' })
    const host = () => site.value
    let known = null, rotation = null
    const say = t => { said.textContent = t }
    const fill = (l, what = 'Filled') => { user.input.value = l.username || ''; pass.input.value = l.password || ''; if (l.totp) code.input.value = l.totp.code; known = { username: l.username, password: l.password }; say(`${what} by Vulti`) }
    /// A login of the list, with what the popup can do with it.
    const row = (l, at) => {
      const t = make('li', {}, make('b', { textContent: l.username || 'no username' }), make('small', { textContent: [l.site || at, l.recent && 'recent', l.shared && 'shared', l.totp && `code ${l.totp.code}, ${l.totp.remaining} s`, l.codeElsewhere && 'code on another device', l.ownerCode && 'code with the owner'].filter(Boolean).join(' · ') }))
      t.append(button('Fill', async () => {
        fill(l)
        // The app learns that it was used, and on which site; a code of which this device has one half comes back from the other device.
        const r = await ask({ type: 'used', host: l.site || at, username: l.username, on: host() })
        if (r.codeId) wait(r.codeId)
      }), button('Copy', () => x.copy(l.password)), button('Edit', () => edit(l, l.site || at)))
      if (l.ownerCode) t.append(button('Ask for its code', async () => { const r = await ask({ type: 'code-ask', host: l.site || at, username: l.username }); r.ok ? wait(r.id) : say(r.error) }))
      return t
    }
    async function wait(id) {
      say('Asked your other device for the code')
      for (let i = 0; i < 120; i++) {
        const r = await ask({ type: 'code-ask-status', id })
        if (!r.ok || r.state === 'ended') { say(r.error || 'The ask has ended'); return }
        if (r.state === 'declined') { say('Declined on the other device'); return }
        if (r.state === 'given') { code.input.value = r.code; say('The code came from your other device'); return }
        await sleep(1000)
      }
    }
    const list = (rows, none) => { out.replaceChildren(rows.length ? make('ul', {}, ...rows) : make('p', { textContent: none })) }
    const out = make('div', { className: 'out' })
    function edit(l, at) {
      const u = field('Username', { value: l?.username || user.input.value }), p = field('Password', { value: l?.password || pass.input.value })
      out.replaceChildren(u.row, p.row, button('Generate', async () => { const r = await ask({ type: 'generate', style: {} }); if (r.ok) p.input.value = r.password; else say(r.error) }), button('Save', async () => {
        const r = await ask(l ? { type: 'edit', host: at, username: l.username, new_username: u.input.value, password: p.input.value } : { type: 'save', host: at, username: u.input.value, password: p.input.value, url: `https://${at}/` })
        say(r.ok ? r.locked ? 'Saved. Joins the vault at next unlock' : 'Saved in Vulti' : r.error); if (r.ok) { known = { username: u.input.value, password: p.input.value }; out.replaceChildren() }
      }))
    }
    async function logins() {
      out.replaceChildren(make('p', { textContent: 'Vulti asks you first' }))
      const at = host(), r = await ask({ type: 'query', host: at })
      if (!r.ok) { list([], r.error); return [] }
      list(r.credentials.map(l => row(l, at)), 'No login for this site')
      return r.credentials
    }
    const find = field('Search all logins')
    find.input.onkeydown = async e => { if (e.key !== 'Enter') return; const r = await ask({ type: 'find', query: find.input.value }); list((r.logins || []).map(l => row(l, l.site)), r.error || 'None found') }
    popup.append(make('header', {}, make('b', { textContent: 'Vulti, the extension' }), make('span', { className: 'state' })), make('div', { className: 'acts' },
      button('Logins for this site', logins), button('Add a login', () => edit(null, host())), button('Cards', async () => { const r = await ask({ type: 'cards', host: host() }); list((r.cards || []).map(c => make('li', {}, make('b', { textContent: c.title || 'Card' }), make('small', { textContent: '…' + c.number.slice(-4) }), button('Fill', () => { card.input.value = c.number; say('Filled by Vulti') }))), r.error || 'No cards') }),
      button('Save a 2FA code', () => { const k = field('Setup key or otpauth link'); out.replaceChildren(k.row, button('Save', async () => { const r = await ask({ type: 'add-code', host: host(), username: user.input.value || known?.username || '', text: k.input.value }); r.ok ? (code.input.value = r.totp?.code || '', say('Code saved in Vulti'), out.replaceChildren()) : r.error === 'pick' ? say('For which login? Type its username on the page: ' + r.usernames.join(', ')) : say(r.error) })) })), find.row, out)
    /// What the extension does by itself when a page of a site is there: it asks whether an agent's fill waits for it.
    async function arrive() {
      known = null; rotation = null
      for (const f of [user, pass, code, fresh, card]) f.input.value = ''
      say(''); out.replaceChildren()
      const s = await ask({ type: 'status' }); popup.querySelector('.state').textContent = s.ok ? s.locked ? 'Vulti is locked' : 'Vulti is open' : s.error
      const r = await ask({ type: 'agent-fill', host: host() })
      if (!r.fill) return
      const f = r.fill
      rotation = f.rotation
      if (f.form === 'change') { pass.input.value = f.current; fresh.input.value = f.new || '' } else { user.input.value = f.username; pass.input.value = f.current; if (f.code) code.input.value = f.code }
      say(`Filled for an agent: the ${f.form === 'change' ? 'change-password' : 'sign-in'} form`)
      await ask({ type: 'agent-filled', rotation, filled: { username: f.form !== 'change', current_password: true, new_password_fields: f.form === 'change' ? 1 : 0, code: !!f.code, after_submit: { left_form: true, error_shown: false, asks_code: false } } })
    }
    site.onchange = arrive
    const bar = make('div', { className: 'bar' })
    const page = make('form', { className: 'website' }, make('p', {}, make('b', { textContent: 'An example website' })), user.row, pass.row, code.row, fresh.row, card.row, make('div', { className: 'acts' },
      button('Sign in', () => {
        const u = user.input.value, p = fresh.input.value || pass.input.value
        if (!p) { say('Type a password'); return }
        say('Signed in')
        // As the extension does after a new password.
        if (known && known.username === u && known.password === p) return
        bar.replaceChildren(make('span', { textContent: `Save ${u || 'this login'} to Vulti?` }), button('Save', async () => { bar.replaceChildren(); const r = await ask({ type: 'save', host: host(), username: u, password: p, url: `https://${host()}/` }); say(r.ok ? r.locked ? 'Saved. Joins the vault at next unlock' : 'Saved in Vulti' : r.error); if (r.ok) known = { username: u, password: p } }), button('Not now', () => bar.replaceChildren(), { className: 'quiet' }))
      }), button('Reload', arrive, { className: 'quiet' }), button('Generate a password', async () => { const r = await ask({ type: 'generate', style: {} }); if (r.ok) { fresh.input.value = r.password; say('A new password, made by Vulti') } else say(r.error) }, { className: 'quiet' })), bar, said)
    page.onsubmit = e => e.preventDefault()
    // Shift-Command-L, as in the extension.
    page.onkeydown = async e => { if ((e.metaKey || e.ctrlKey) && e.shiftKey && e.key.toLowerCase() === 'l') { e.preventDefault(); const l = await logins(); if (l[0]) fill(l[0]) } }
    body.replaceChildren(make('div', { className: 'address' }, make('span', { textContent: 'https://' }), site), make('div', { className: 'both' }, page, popup))
    arrive()
  }

  // ---------------------------------------------------------------- AutoFill, over a website in Safari or an app

  const keys = {}
  /// The P-256 key in what a new passkey says of itself: its x and y stand after these two headers (COSE).
  function keyOf(a) { const s = hex(a), i = s.lastIndexOf('215820'), j = s.lastIndexOf('225820'); return i < 0 || j < 0 ? null : unhex('04' + s.slice(i + 6, i + 70) + s.slice(j + 6, j + 70)) }
  /// ASN.1's two numbers as 64 bytes.
  function plain(der) { const out = new Uint8Array(64); let p = 2; for (const at of [0, 32]) { let n = der[p + 1], v = der.slice(p + 2, p + 2 + n); p += 2 + n; while (v.length > 32) v = v.slice(1); out.set(v, at + 32 - v.length) } return out }
  function autofill() {
    const site = make('select', { ariaLabel: 'Website' }, ...SITES.map(s => make('option', { textContent: s }))), user = field('Username'), pass = field('Password', { type: 'password' }), code = field('One-time code')
    const said = make('p', { className: 'said', role: 'status' }), say = t => { said.textContent = t }
    async function panel(kind, data) {
      say('')
      const at = site.value, r = await x.fill({ kind, site: at, user: user.input.value || 'ada', data })
      if (!r) { say('AutoFill could not open'); return }
      const [what, ...p] = r.split('\t')
      if (what === 'password') { user.input.value = p[0]; pass.input.value = p[1]; say('Filled by AutoFill') }
      else if (what === 'code') { code.input.value = p[0]; say('The code, filled by AutoFill') }
      else if (what === 'saved') { keys[at] = { id: p[0], key: keyOf(unhex(p[1])) }; say(keys[at].key ? 'A passkey was made for this site' : 'That was no passkey') }
      else if (what === 'signed') {
        // The website checks it as any would: the signature over the data and the hash of what it sent.
        const k = keys[at], good = k?.key && await crypto.subtle.verify({ name: 'ECDSA', hash: 'SHA-256' }, await crypto.subtle.importKey('raw', k.key, { name: 'ECDSA', namedCurve: 'P-256' }, false, ['verify']), plain(unhex(p[3])), new Uint8Array([...unhex(p[2]), ...data]))
        say(good ? 'Signed in with the passkey: the site checked the signature' : k ? 'The site does not take that signature' : 'Signed with a passkey this site does not know: make one first')
      } else say({ cancel: 'Closed', exists: 'This device has a passkey for the site already', nologin: 'No code there', failed: 'That did not work' }[what] || what)
      // The app looks at what AutoFill left for it when it comes to the front.
      laptop()?.sys(4)
    }
    body.replaceChildren(make('div', { className: 'address' }, make('span', { textContent: 'https://' }), site), make('div', { className: 'both' }, make('form', { className: 'website', onsubmit: e => e.preventDefault() }, make('p', {}, make('b', { textContent: 'An example website, in Safari' })), user.row, pass.row, code.row, make('div', { className: 'acts' },
      button('Password from Vulti', () => panel(0, new Uint8Array(0))), button('Code from Vulti', () => panel(1, new Uint8Array(0))), button('Make a passkey', () => panel(3, crypto.getRandomValues(new Uint8Array(32)))), button('Sign in with a passkey', () => panel(2, crypto.getRandomValues(new Uint8Array(32))))), said), x.fillBox()))
  }

  // ---------------------------------------------------------------- an AI agent, by the helper's own tools

  let calls = 0
  function agent() {
    const log = make('div', { className: 'log', role: 'log' }), pick = make('select', { ariaLabel: 'Tool' }), form = make('div', { className: 'args' }), about = make('small')
    let tools = []
    const line = (who, t) => { const p = make('p', { className: who }, make('b', { textContent: who === 'me' ? 'agent ' : 'Vulti ' }), t.length > 1500 ? t.slice(0, 1500) + '…' : t); log.append(p); log.scrollTop = log.scrollHeight }
    async function call(method, params) { const r = await door(2, '', JSON.stringify({ jsonrpc: '2.0', id: ++calls, method, params })); try { return JSON.parse(r) } catch { return null } }
    async function tool(name, args) {
      line('me', `${name} ${JSON.stringify(args)}`)
      const r = await call('tools/call', { name, arguments: args }), t = r?.result?.content?.map(c => c.text).join('\n') ?? r?.error?.message ?? 'No answer'
      line('it', t)
      const id = /"rotation_id":"([^"]+)"/.exec(t); if (id) agent.rotation = id[1]
      return t
    }
    function args() {
      const t = tools.find(t => t.name === pick.value); if (!t) return
      about.textContent = t.description
      form.replaceChildren(...Object.entries(t.inputSchema?.properties || {}).map(([k, p]) => { const f = field(k + ((t.inputSchema.required || []).includes(k) ? ' *' : ''), { placeholder: p.enum?.join(', ') || p.type, title: p.description || '' }); f.input.dataset.key = k; f.input.dataset.type = p.type; if (k === 'rotation_id' && agent.rotation) f.input.value = agent.rotation; if (k === 'reason') f.input.value = 'Tidy up weak passwords'; return f.row }))
    }
    pick.onchange = args
    const send = button('Call', async () => {
      const a = {}
      for (const i of form.querySelectorAll('input')) if (i.value !== '') { const t = i.dataset.type; try { a[i.dataset.key] = t === 'string' ? i.value : JSON.parse(i.value) } catch { a[i.dataset.key] = i.value } }
      send.disabled = true; await tool(pick.value, a); send.disabled = false
      // What a person is filling in meanwhile stays.
      for (const i of form.querySelectorAll('input[data-key=rotation_id]')) i.value ||= agent.rotation || ''
    })
    body.replaceChildren(make('div', { className: 'both' }, make('div', {}, make('label', { className: 'line' }, make('span', { textContent: 'Tool' }), pick), about, form, send), log))
    ;(async () => {
      const hello = await call('initialize', { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'demo', version: '1' } })
      line('it', hello?.result?.serverInfo ? `connected: ${hello.result.serverInfo.name}` : 'no answer')
      tools = (await call('tools/list'))?.result?.tools || []
      pick.replaceChildren(...tools.map(t => make('option', { value: t.name, textContent: t.name.replace('vulti_', '') }))); args()
    })()
  }

  // ---------------------------------------------------------------- a bot: a member of the vault that asks before it gets a password

  let asks = 0
  function bot() {
    const why = field('Reason', { value: 'Pay the invoices' }), change = make('input', { type: 'checkbox' }), said = make('p', { className: 'said', role: 'status' })
    const go = async () => { const d = x.all().phone2; return d ? x.bot({ name: x.name(d), change: change.checked, reason: why.input.value, id: 'demo-' + ++asks }) : -1 }
    body.replaceChildren(make('p', { textContent: 'A bot has a computer and a Vulti program of its own; here Phone 2 stands for it. Add a phone, then share with it: on the laptop "shared", "Show share code".' }), why.row, make('label', { className: 'line' }, make('span', { textContent: 'To change them' }), change),
      make('div', { className: 'acts' }, button('Make Phone 2 a bot', async () => { const r = await go(); said.textContent = r === 1 ? 'Phone 2 is a bot now: on the laptop its page has "Logins"' : r === 2 ? 'It is one already, and has asked' : 'Share with Phone 2 first, and keep the laptop open' }), button('It asks for logins', async () => { let r = await go(); if (r === 1) { await sleep(1500); r = await go() } said.textContent = r === 2 ? 'Asked: the laptop shows it' : 'Share with Phone 2 first, and keep the laptop open' })), said)
  }

  // ---------------------------------------------------------------- ssh

  const enc = new TextEncoder(), dec = new TextDecoder()
  const u32 = n => [n >>> 24, n >>> 16 & 255, n >>> 8 & 255, n & 255], str = b => { const v = typeof b === 'string' ? enc.encode(b) : b; return [...u32(v.length), ...v] }
  const reader = b => { let p = 0; const v = new DataView(b.buffer, b.byteOffset, b.byteLength); return { u8: () => b[p++], u32: () => { p += 4; return v.getUint32(p - 4) }, str() { const n = this.u32(); p += n; return b.slice(p - n, p) } } }
  /// The signature by the server's side: with the public key alone.
  async function verify(blob, sig, data) {
    const k = reader(blob), kind = dec.decode(k.str()), s = reader(sig); s.str()
    if (kind === 'ssh-ed25519') return crypto.subtle.verify('Ed25519', await crypto.subtle.importKey('raw', k.str(), 'Ed25519', false, ['verify']), s.str(), data)
    k.str(); const q = k.str(), r = reader(s.str()), raw = new Uint8Array(64)
    for (const at of [0, 32]) { let v = r.str(); while (v.length > 32) v = v.slice(1); raw.set(v, at + 32 - v.length) }
    return crypto.subtle.verify({ name: 'ECDSA', hash: 'SHA-256' }, await crypto.subtle.importKey('raw', q, { name: 'ECDSA', namedCurve: 'P-256' }, false, ['verify']), raw, data)
  }
  function ssh() {
    const log = make('div', { className: 'log', role: 'log' }), line = t => { log.append(make('p', { textContent: t })); log.scrollTop = log.scrollHeight }
    const on = () => { if (laptop()?.has?.agent) return true; line('The agent is off. In Vulti: Settings, SSH agent.'); return false }
    async function identities() {
      const b = await door(3, 'ssh', new Uint8Array([11])); if (!b) return null
      const r = reader(new Uint8Array(b)); if (r.u8() !== 12) return []
      return Array.from({ length: r.u32() }, () => ({ blob: r.str(), name: dec.decode(r.str()) }))
    }
    const run = (user, host, program) => async () => {
      if (!on()) return
      line(`$ ${program === 'git' ? 'git push' : `ssh ${user}@${host}`}`)
      const all = await identities()
      if (!all?.length) { line('No identities. In Vulti: +, SSH key.'); return }
      // git has the key that two devices sign with in its settings, when there is one.
      if (program === 'git') all.sort((a, b) => (dec.decode(reader(b.blob).str()) === 'ssh-ed25519') - (dec.decode(reader(a.blob).str()) === 'ssh-ed25519'))
      for (const k of all) {
        line(`offering ${k.name}`)
        const alg = reader(k.blob).str(), data = new Uint8Array([...str(crypto.getRandomValues(new Uint8Array(32))), 50, ...str(user), ...str('ssh-connection'), ...str('publickey'), 1, ...str(alg), ...str(k.blob)])
        const b = await door(3, program === 'git' ? 'ssh (git)' : 'ssh', new Uint8Array([13, ...str(k.blob), ...str(data), 0, 0, 0, 0])), r = b && reader(new Uint8Array(b))
        if (!r || r.u8() !== 14) { line('the agent refused'); continue }
        let good = false
        try { good = await verify(k.blob, r.str(), data) } catch (e) { line('this browser cannot check that key: ' + e.message); continue }
        line(good ? `Welcome to ${host}, ${user}. The server checked the signature.` : 'the server does not take that signature')
        return
      }
    }
    body.replaceChildren(make('div', { className: 'acts' }, button('ssh-add -l', async () => { if (!on()) return; line('$ ssh-add -l'); for (const k of await identities() || []) line(`${dec.decode(reader(k.blob).str())} ${k.name}`) }), button('ssh ada@server.example', run('ada', 'server.example', 'ssh')), button('git push', run('git', 'git.example', 'git'))), log)
  }

  const TABS = { browser: ['Browser extension', browser], autofill: ['AutoFill', autofill], agent: ['AI agent', agent], bot: ['Bot', bot], ssh: ['ssh', ssh] }
  const nav = root.querySelector('nav')
  nav.replaceChildren(...Object.entries(TABS).map(([k, [name, go]]) => { const b = button(name, () => { for (const o of nav.children) { o.classList.toggle('on', o === b); o.setAttribute('aria-pressed', String(o === b)) } turn++; x.fillEnd(); x.fillHome(); go() }, { className: 'quiet' }); b.dataset.tab = k; return b }))
  root.ontoggle = () => { if (root.open && !body.childNodes.length) nav.children[0].click() }
  return { reset() { turn++; x.fillHome(); body.replaceChildren(); for (const k in keys) delete keys[k]; for (const o of nav.children) { o.classList.remove('on'); o.setAttribute('aria-pressed', 'false') } root.open = false } }
}
