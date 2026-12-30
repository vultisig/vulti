// A key hidden in a picture, by as many workers as the machine has room for (helper.js). The port's `hide_with` climbs a ladder of
// rungs, each a stronger mark, and takes the first whose picture still reads after every damage: a print, a JPEG, a screenshot. Here
// the tries are made at once, also of rungs further up, and the lowest rung that passed them all is taken.
// One thing is not as in the port: a try that fails may search six times as long as one that passes. When a rung has passed all
// its tries, a lower one that is still at its FIRST is not waited for. Should that one have passed after all, the mark is a step
// stronger than the port would have made it; the picture has passed every damage either way.
const team = []
let asks = 0

function ask(t, call, args, move = []) {
  return new Promise((done, not) => { const n = ++asks; t.waits.set(n, [done, not]); t.worker.postMessage({ n, call, args }, move) })
}
/// The workers, there from the start: later nothing is asked of the network. One core is left to the page and the app. A worker takes up to 280 MiB while it works.
export async function gather(module, few) {
  const cores = navigator.hardwareConcurrency || 2, gigabytes = navigator.deviceMemory || 8
  const many = Math.max(1, Math.min(few ? 2 : 6, cores > 2 ? cores - 1 : cores, Math.floor(gigabytes * .8)))
  while (team.length < many) {
    const t = { worker: new Worker('helper.js?v=b10de1d3', { type: 'module' }), waits: new Map() }
    const over = why => { for (const [, not] of t.waits.values()) not(Error(why)); t.waits.clear() }
    t.worker.onmessage = ({ data: m }) => { const [done, not] = t.waits.get(m.n); t.waits.delete(m.n); m.why ? not(Error(m.why)) : done(m.value) }
    t.worker.onerror = e => { e.preventDefault?.(); over(e.message || 'a helper stopped') }
    team.push(t)
  }
  await Promise.all(team.map(t => ask(t, 'module', module)))
  return team.length
}

/// `job`: a gallery's picture by its number, or `rgba`; `secret`: the key. The picture with the key in it; null: none can hold it.
/// `wanted`: whether anybody still waits for it.
let line = Promise.resolve()
export function hide(job, wanted) { const mine = line.then(() => climb(job, wanted)); line = mine.catch(() => {}); return mine }

async function climb({ gallery, w, h, rgba, secret }, wanted) {
  try {
    if (!wanted()) return null
    const [{ rungs, damages }] = await Promise.all(team.map(t => { const s = secret.slice(); return ask(t, 'begin', { secret: s }, [s.buffer]) }))
    secret.fill(0)
    const src = await ask(team[0], 'picture', { gallery, w, h, rgba }, rgba ? [rgba] : [])
    if (!src) return null
    const all = rungs.map(rung => ({ rung, px: null, next: damages - 1, left: damages, first: false, bad: false }))
    /// What to do next: the lowest rung that may still be the one comes first. Its hardest damage is tried before the others, for that
    /// one refuses most rungs; until it has passed, a free worker looks at the rungs above, and only then at the rest of this one.
    function task() {
      const live = all.filter(r => !r.bad), top = live.findIndex(r => !r.left)
      const open = (top < 0 ? live : live.slice(0, top)).filter(r => r.next >= 0)
      return open.find(r => r.first || r.next === damages - 1) || open.find(r => r.px)
    }
    const send = px => px.slice(0)
    async function work(t) {
      for (let r; wanted() && taken() === undefined && (r = task());) {
        const damage = r.next--
        if (damage === damages - 1) { const px = send(src.rgba); r.px = await ask(t, 'embed', { rung: r.rung, w: src.w, h: src.h, rgba: px }, [px]); if (!r.px) throw Error('no picture') }
        const px = send(r.px)
        if (await ask(t, 'try', { damage, w: src.w, h: src.h, rgba: px }, [px])) { r.left--; if (damage === damages - 1) r.first = true }
        else { r.bad = true; if (r.px) new Uint8Array(r.px).fill(0); r.px = null }
        look(); wake()
      }
    }
    // One that found nothing to do looks again when a try has ended.
    let ring = () => {}, bell = new Promise(r => { ring = r })
    const wake = () => { ring(); bell = new Promise(r => { ring = r }) }
    /// The rung to take; undefined: not known yet; null: none is left.
    const taken = () => { let some = false; for (const r of all) { if (r.bad) continue; some = true; if (!r.left) return r; if (r.first) return undefined }; return some ? undefined : null }
    let over
    const end = new Promise(r => { over = r })
    const look = () => { if (!wanted() || taken() !== undefined) over() }
    // Whoever is still at a try that no longer matters ends it by itself; it is not waited for.
    await Promise.race([end, Promise.all(team.map(async t => { while (wanted() && taken() === undefined) { await work(t); look(); if (taken() === undefined) await bell } }))])
    const won = taken()
    if (!wanted() || !won) return null
    return { w: src.w, h: src.h, rgba: won.px, rung: won.rung }
  } finally { for (const t of team) ask(t, 'end').catch(() => {}) }
}
