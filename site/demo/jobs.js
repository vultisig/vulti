// What the app asks of its system and a browser can do by itself: pictures read, made smaller, and written; and three stand-ins that need no network.
const KEYS = ['27', '20', '21', '22', '23', '24', '25', '26']
/// The help's file of vulti.org, as it came with the page.
let help = null
export const keepHelp = b => { help = b }

const context = (w, h) => new OffscreenCanvas(w, h).getContext('2d', { willReadFrequently: true })
/// The picture upright, on white, its longest side at most `side`: how the app's Mac shell gives one.
async function decoded(bytes, side) {
  const bmp = await createImageBitmap(new Blob([bytes]), { imageOrientation: 'from-image' })
  try {
    const k = Math.min(1, side / Math.max(bmp.width, bmp.height)), w = Math.max(1, Math.round(bmp.width * k)), h = Math.max(1, Math.round(bmp.height * k)), c = context(w, h)
    c.fillStyle = '#fff'; c.fillRect(0, 0, w, h)
    c.imageSmoothingQuality = 'high'; c.drawImage(bmp, 0, 0, w, h)
    return { w, h, c }
  } finally { bmp.close() }
}
const pixels = ({ w, h, c }) => ({ ok: true, w, h, bytes: c.getImageData(0, 0, w, h).data.buffer })
async function written(c, type, quality) { return (await c.canvas.convertToBlob({ type, quality })).arrayBuffer() }
function drawn(w, h, bytes) { const c = context(w, h); c.putImageData(new ImageData(new Uint8ClampedArray(bytes), w, h), 0, 0); return c }

/// STAND-IN for a list of known breaches: the passwords that head every such list. Nothing is asked of anybody.
const BAD = ['password', '123456', '12345678', '123456789', '1234567890', 'qwerty', 'qwerty123', 'letmein', 'admin', 'welcome', 'iloveyou', 'monkey', 'dragon', 'football', 'abc123', '111111', 'password1', 'Password1', 'sunshine', 'princess']
async function range(prefix) {
  const lines = []
  for (const [i, p] of BAD.entries()) {
    const h = [...new Uint8Array(await crypto.subtle.digest('SHA-1', new TextEncoder().encode(p)))].map(b => b.toString(16).padStart(2, '0')).join('').toUpperCase()
    if (h.startsWith(prefix.toUpperCase())) lines.push(`${h.slice(5)}:${100000 - i * 1000}`)
  }
  return new TextEncoder().encode(lines.join('\r\n')).buffer
}

/// A QR code in a picture: by the browser where it has a reader for them, else its pixels, for the app's own.
let reader = null
export async function code(source) {
  reader ??= 'BarcodeDetector' in self && (await self.BarcodeDetector.getSupportedFormats()).includes('qr_code') ? new self.BarcodeDetector({ formats: ['qr_code'] }) : false
  if (!reader) return null
  try { return (await reader.detect(source))[0]?.rawValue || null } catch { return null }
}

/// The text in a picture. STAND-IN: no browser reads one, so only the page's own example pictures have theirs (samples.js); of any other picture the app says
/// that it could not be read. A driver's licence's bar code is read where the browser can.
const texts = []
export const keepText = (bytes, lines) => { texts.push([new Uint8Array(bytes), lines]) }
async function textIn(bytes, bars) {
  const b = new Uint8Array(bytes), known = texts.find(([x]) => x.length === b.length && x.every((v, i) => v === b[i]))
  if (known) return known[1].join('\n')
  if (!bars || !('BarcodeDetector' in self) || !(await self.BarcodeDetector.getSupportedFormats()).includes('pdf417')) return null
  const found = (await new self.BarcodeDetector({ formats: ['pdf417'] }).detect((await decoded(bytes, 4096)).c.canvas))[0]?.rawValue
  return found ? '\t' + found.replaceAll('\n', '\u0001') : null
}

/// `kind`: see `Asked.kind` in blood/web/stand_ins.blood.
export async function work({ kind, name, w, h, most, bytes }) {
  const no = { ok: false, w: 0, h: 0, bytes: null }
  if (!KEYS.includes(String(kind))) return no
  try {
    if (kind === 20) return pixels(await decoded(bytes, most))
    if (kind === 21) {
      // Smaller by a quarter until it fits, as the app's shell does it.
      for (let side = 4096; side >= 256; side = side * 3 >> 2) { const b = await written((await decoded(bytes, side)).c, 'image/jpeg', .85); if (b.byteLength <= most) return { ok: true, w: 0, h: 0, bytes: b } }
      return { ok: true, w: 0, h: 0, bytes: null }
    }
    if (kind === 22) return { ok: true, w: 0, h: 0, bytes: await written(drawn(w, h, bytes), 'image/png') }
    if (kind === 23) return { ok: true, w: 0, h: 0, bytes: await written(drawn(w, h, bytes), 'image/jpeg', .9) }
    if (kind === 24) return name.endsWith('/help.json') && help ? { ok: true, w: 0, h: 0, bytes: help.slice(0) } : no
    if (kind === 25) return { ok: true, w: 0, h: 0, bytes: await range(name) }
    if (kind === 27) { const t = await textIn(bytes, most === 1); return t ? { ok: true, w: 0, h: 0, bytes: new TextEncoder().encode(t).buffer } : no }
    const p = await decoded(bytes, most), t = await code(p.c.canvas)
    return t ? { ok: true, w: 0, h: 0, bytes: new TextEncoder().encode(t).buffer } : pixels(p)
  } catch (e) { console.info('picture:', e.message); return no }
}
