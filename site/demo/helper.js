// One of several workers that hide a key in a picture together (hiding.js), each with a small module of its own, hide.wasm. The
// module begins anew with each picture and is let go of after it, with the key and the pictures in its memory.
import { given } from './machine.js?v=b10de1d3'

let module = null, x = null, key = 0
const bytes = (p, n) => new Uint8Array(x.memory.buffer, p, n)
const room = n => { const p = x.blood_alloc(n, 16) >>> 0; if (!p) throw Error('out of memory'); return p }
/// `f` with the bytes in the module's memory, and room for `n` more; both are let go of after it. What `f` left there, or null.
function within(rgba, n, f) {
  const p = room(rgba.byteLength || 1), q = room(n || 1)
  bytes(p, rgba.byteLength).set(new Uint8Array(rgba))
  try { return f(p, rgba.byteLength, q, n) >= 0 ? bytes(q, n).slice().buffer : null } finally { bytes(p, rgba.byteLength).fill(0); bytes(q, n).fill(0); x.blood_free(p, rgba.byteLength || 1); x.blood_free(q, n || 1) }
}
const DO = {
  begin({ secret }) {
    x = new WebAssembly.Instance(module, given(module, () => x)).exports
    x.__wasm_call_ctors?.()
    key = room(16); bytes(key, 16).set(secret); secret.fill(0)
    const rungs = []
    for (let n = 0, r; (r = x.hd_rung(n)) >= 0; n++) rungs.push(r)
    return { rungs, damages: x.hd_damages() }
  },
  /// The picture as a key is hidden in it; null: it cannot hold one.
  picture({ gallery, w, h, rgba }) {
    if (rgba) {
      const size = room(8), out = within(rgba, 2048 * 2048 * 4, (p, n, q, m) => x.hd_side(p, n, w, h, size, 2, q, m)), [a, b] = new Uint32Array(x.memory.buffer, size, 2)
      return out && { w: a, h: b, rgba: out.slice(0, a * b * 4) }
    }
    const n = w * h * 4, out = within(new ArrayBuffer(0), n, (p, m, q, k) => x.hd_gallery(gallery, w, h, q, k))
    return out && { w, h, rgba: out }
  },
  embed: ({ rung, w, h, rgba }) => within(rgba, w * h * 4, (p, n, q, m) => x.hd_embed(p, n, w, h, key, 16, rung, q, m)),
  try({ damage, w, h, rgba }) { let ok = 0; within(rgba, 0, (p, n) => ok = x.hd_try(p, n, w, h, key, 16, damage)); if (ok < 0) throw Error('no such try'); return ok === 1 },
  /// For test.cjs: the port's own `hide`, all of it on this thread.
  whole({ w, h, rgba }) { let step = 0; const out = within(rgba, w * h * 4, (p, n, q, m) => { step = x.hd_whole(p, n, w, h, key, 16, q, m) - 1; return step }); return { step, rgba: out } },
  end() { if (x) bytes(key, 16).fill(0); x = null },
}
onmessage = ({ data: { n, call, args } }) => {
  if (call === 'module') { module = args; postMessage({ n }); return }
  try { const value = DO[call](args || {}), buffer = value?.rgba || value; postMessage({ n, value }, buffer instanceof ArrayBuffer ? [buffer] : []) } catch (e) { postMessage({ n, why: String(e?.message || e) }) }
}
