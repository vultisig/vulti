// Draws one frame of Blood's ui toolkit on a 2D canvas. The records are the toolkit's own (pkg/ui/gpu/abi.blood); how they
// are read follows pkg/ui/web/js/render.js of github.com/vultisig/blood (MIT, Copyright (c) 2026 Anomaly).
const UI = "system-ui,-apple-system,'Segoe UI',Roboto,sans-serif", MONO = "ui-monospace,SFMono-Regular,Menlo,Consolas,monospace"
const FACES = [[400, UI], [500, UI], [600, UI], [700, UI], [400, MONO], [300, UI], [400, MONO]]
export const fontOf = (face, size) => { const f = FACES[face] || FACES[0]; return `${f[0]} ${size}px ${f[1]}` }

const half = new Float32Array(65536)
for (let i = 0; i < 65536; i++) {
  const s = i & 0x8000 ? -1 : 1, e = (i >> 10) & 31, m = i & 1023
  half[i] = e === 31 ? 0 : e ? s * (1024 + m) * 2 ** (e - 25) : s * m * 2 ** -24
}
const srgb = c => c <= 0 ? 0 : c >= 1 ? 255 : Math.round(255 * (c < 0.0031308 ? 12.92 * c : 1.055 * c ** (1 / 2.4) - 0.055))
const colours = new Map()
/// Four halves, linear and premultiplied, as CSS; null: nothing to see.
function colour(d, p) {
  const lo = d.getUint32(p, true), hi = d.getUint32(p + 4, true)
  const key = lo * 4294967296 + hi
  let c = colours.get(key)
  if (c === undefined) {
    const a = half[hi >>> 16]
    c = a > 0.001 ? `rgba(${srgb(half[lo & 65535] / a)},${srgb(half[lo >>> 16] / a)},${srgb(half[hi & 65535] / a)},${Math.min(1, a)})` : null
    if (colours.size > 4000) colours.clear()
    colours.set(key, c)
  }
  return c
}

// The pictures of the names the app uses, on a grid of 24: drawn for this demo. "f": filled.
const LOCK = 'M6 11h12v9H6zM8.5 11V8a3.5 3.5 0 0 1 7 0v3', KEY = 'M9 15a4 4 0 1 1 0-6 4 4 0 0 1 1.2 2H21v3h-2v2h-3v-2h-5.800A4 4 0 0 1 9 15zM6 12h.01'
const ROUND = 'M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18z', SHIELD = 'M12 3l8 3v5c0 5-3.500 8.500-8 10-4.500-1.500-8-5-8-10V6z', PERSON = 'M12 4a4 4 0 1 1 0 8 4 4 0 0 1 0-8zM4 20c0-4 3.500-6 8-6s8 2 8 6z'
const DOC = 'M6 3h8l4 4v14H6zM14 3v4h4', DISK = 'M4 6h16v12H4zM7 15h.01M11 15h6'
const SHAPES = {
  'chevron.right': 'M9 5l7 7-7 7', 'chevron.left': 'M15 5l-7 7 7 7', 'chevron.down': 'M5 9l7 7 7-7', 'chevron.up': 'M5 15l7-7 7 7', 'chevron.up.chevron.down': 'M8 9l4-4 4 4M8 15l4 4 4-4',
  'plus': 'M12 5v14M5 12h14', 'minus': 'M5 12h14', 'xmark': 'M6 6l12 12M18 6L6 18', 'checkmark': 'M5 13l4.500 4.500L19 7', 'arrow.down': 'M12 4v16M6 14l6 6 6-6', 'arrow.up.arrow.down': 'M8 20V4M4 8l4-4 4 4M16 4v16M12 16l4 4 4-4',
  'xmark.circle.fill': ['f' + ROUND, 'wM8.500 8.500l7 7M15.500 8.500l-7 7'], 'checkmark.circle.fill': ['f' + ROUND, 'wM7.500 12.500l3 3 6-6.500'], 'exclamationmark.circle.fill': ['f' + ROUND, 'wM12 7v6M12 16.500v.01'], 'questionmark.circle.fill': ['f' + ROUND, 'wM9.500 9.500a2.500 2.500 0 1 1 3.500 2.300c-.7.400-1 .8-1 1.700M12 16.800v.01'],
  'questionmark.circle': [ROUND, 'M9.500 9.500a2.500 2.500 0 1 1 3.500 2.300c-.7.400-1 .8-1 1.700M12 16.800v.01'], 'ellipsis.circle': [ROUND, 'M8 12h.01M12 12h.01M16 12h.01'], 'number.circle': [ROUND, 'M10.500 8l-1 8M14.500 8l-1 8M8.500 10.500h7.500M8 13.500h7.500'], 'circle.fill': 'f' + ROUND, 'info.circle': [ROUND, 'M12 11v6M12 7.500v.01'],
  'exclamationmark.triangle.fill': ['fM12 3l10 18H2z', 'wM12 9v6M12 18v.01'], 'exclamationmark.octagon.fill': ['fM8 3h8l5 5v8l-5 5H8l-5-5V8z', 'wM12 7v6M12 16.500v.01'],
  'bold': 'M7 5h6a3.500 3.500 0 0 1 0 7H7zM7 12h7a3.500 3.500 0 0 1 0 7H7z', 'italic': 'M10 5h8M6 19h8M14 5l-4 14', 'strikethrough': 'M4 12h16M16.500 8c-.5-2-2.300-3-4.500-3-2.600 0-4.500 1.300-4.500 3.500 0 1.500 1 2.700 2.500 3.500M7 15.500c.5 2.200 2.500 3.500 5 3.500 2.700 0 4.800-1.400 4.800-3.700 0-1.500-.7-2.500-1.800-3.300', 'checklist': 'M4 6l1.500 1.500L8 5M4 13l1.500 1.500L8 12M4 20l1.500 1.500L8 19M11 6.500h9M11 13.500h9M11 20.500h9', 'link': 'M10 14a4 4 0 0 0 6 0l3-3a4 4 0 0 0-6-6l-1 1M14 10a4 4 0 0 0-6 0l-3 3a4 4 0 0 0 6 6l1-1', 'tablecells': 'M4 5h16v14H4zM4 10h16M4 14.500h16M10 5v14',
  'creditcard': 'M3 6h18v12H3zM3 10h18M6 15h4', 'pencil': 'M4 20l1-4L16 5l3 3L8 19zM14 7l3 3', 'clock': ['M12 3a9 9 0 1 1 0 18 9 9 0 0 1 0-18z', 'M12 7v5l3 2'], 'wifi': 'M3 9.500a13 13 0 0 1 18 0M6 13a8.500 8.500 0 0 1 12 0M9 16.300a4 4 0 0 1 6 0M12 19.500h.01',
  'touchid': ['M6 11a6 6 0 0 1 12 0v2', 'M9 20c1-2.500 1-5 1-8a2 2 0 0 1 4 0c0 3.500 0 6-1.500 9', 'M6 17c.6-1.700.700-3.500.700-5M17.300 17c-.200 1-.500 2-.9 3'], 'terminal': ['M3 5h18v14H3z', 'M7 9l3 3-3 3M12 15h5'],
  'camera': ['M4 7h4l2-3h4l2 3h4v12H4z', 'M12 9.500a3.500 3.500 0 1 1 0 7 3.500 3.500 0 0 1 0-7z'], '1.circle': ['M12 3a9 9 0 1 1 0 18 9 9 0 0 1 0-18z', 'M10.500 9.500L12.500 8v8'], '2.circle': ['M12 3a9 9 0 1 1 0 18 9 9 0 0 1 0-18z', 'M9.800 10c0-3 4.400-2.600 4.400 0 0 2-4.400 3.500-4.400 6h4.600'],
  'photo': 'M4 5h16v14H4zM4 16l5-5 4 4 3-2.500 4 3.500M15.500 9h.01', 'keyboard': ['M3 6h18v12H3z', 'M7 10h.01M11 10h.01M15 10h.01M8 14h8'], 'key': KEY, 'key.fill': KEY, 'key.horizontal.fill': KEY, 'key.horizontal': KEY, 'key.viewfinder': ['M4 8V4h4M16 4h4v4M20 16v4h-4M8 20H4v-4', 'M11 14a2.500 2.500 0 1 1 0-4l1 1.500h5v2h-5z'],
  'lock.fill': ['fM6 11h12v9H6z', 'M8.500 11V8a3.500 3.500 0 0 1 7 0v3'], 'lock': LOCK, 'lock.open.fill': ['fM6 11h12v9H6z', 'M8.500 11V7a3.500 3.500 0 0 1 6.800-1'], 'lock.open': 'M6 11h12v9H6zM8.500 11V7a3.500 3.500 0 0 1 6.800-1', 'lock.shield.fill': ['f' + SHIELD, 'wM9 12h6v4H9zM10.500 12v-1.500a1.500 1.500 0 0 1 3 0V12'],
  'shield.lefthalf.filled': [SHIELD, 'fM12 3v18c-4.500-1.500-8-5-8-10V6z'], 'checkmark.shield.fill': ['f' + SHIELD, 'wM8.500 12l2.500 2.500 4.500-5'], 'stop.fill': 'fM6 6h12v12H6z', 'ellipsis': 'M6 12h.01M12 12h.01M18 12h.01', 'tray': 'M4 13l3-8h10l3 8v6H4zM4 13h5l1 2h4l1-2h5', 'safari': [ROUND, 'M15.500 8.500l-2 5-5 2 2-5z'], 'checkmark.shield': [SHIELD, 'M8.500 12l2.500 2.500 4.500-5'], 'exclamationmark.shield': [SHIELD, 'M12 8v5M12 16v.01'],
  'doc.on.doc': 'M9 3h11v13H9zM9 7H4v14h11v-5', 'square.on.square': 'M9 4h11v11H9zM9 9H4v11h11v-5', 'doc.text': [DOC, 'M9 12h6M9 16h6'], 'note.text': 'M5 4h14v16H5zM8 9h8M8 13h8M8 17h5', 'text.quote': 'M5 5v14M9 7h10M9 12h10M9 17h7', 'square.text.square': 'M4 4h16v16H4zM8 9h8M8 12h8M8 15h5', 'textformat.size': 'M3 19l5-13 5 13M5 15h6M14 19l3.500-9 3.500 9M15.200 16h4.600',
  'eye': 'M2 12c3-5 6.500-7 10-7s7 2 10 7c-3 5-6.500 7-10 7s-7-2-10-7zM12 9a3 3 0 1 1 0 6 3 3 0 0 1 0-6z', 'eye.slash': 'M2 12c3-5 6.500-7 10-7s7 2 10 7c-3 5-6.500 7-10 7s-7-2-10-7zM4 3l16 18',
  'book': 'M12 6c-2-1.500-5-2-8-1.500V18c3-.500 6 0 8 1.500 2-1.500 5-2 8-1.500V4.500C17 4 14 4.500 12 6zM12 6v13.500', 'doc': 'M6 3h8l4 4v14H6zM14 3v4h4', 'externaldrive': 'M6 5h12l3 9v5H3v-5zM3 14h18M17 16.500h.01', 'folder.fill': 'fM3 6h7l2 2h9v12H3z', 'folder': 'M3 6h7l2 2h9v12H3z', 'tray.full': 'M4 13l3-8h10l3 8v6H4zM4 13h5l1 2h4l1-2h5M9 8h6', 'tray.and.arrow.down.fill': 'M4 13v6h16v-6h-5l-1 2h-4l-1-2zM12 4v7M9 8.500l3 3 3-3', 'square.and.arrow.up': 'M8 10H5v11h14V10h-3M12 15V3M8 7l4-4 4 4',
  'person.2.fill': ['f' + PERSON], 'person.2': PERSON, 'person.badge.key.fill': ['f' + PERSON], 'person.text.rectangle': 'M3 5h18v14H3zM8 9a2 2 0 1 1 0 4 2 2 0 0 1 0-4zM5 16.500c.5-1.500 1.500-2 3-2s2.500.500 3 2M14 10h4M14 14h4',
  'qrcode.viewfinder': ['M4 8V4h4M16 4h4v4M20 16v4h-4M8 20H4v-4', 'M8 8h3v3H8zM13.500 8h2.500v2.500h-2.500zM8 13.500h2.500V16H8zM14 14h.01M16 16h.01'], 'qrcode': 'M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h2v2h-2zM18 18h2v2h-2z',
  'laptopcomputer': 'M5 5h14v10H5zM2 19h20', 'iphone': 'M7 2h10v20H7zM11 19h2', 'laptopcomputer.and.iphone': 'M3 6h12v8H3zM1 18h13M17 8h5v12h-5z', 'applewatch': 'M7 7h10v10H7zM9 7l.500-4h5l.500 4M9 17l.500 4h5l.500-4',
  'clock.arrow.circlepath': 'M4 12a8 8 0 1 1 2.500 5.800M4 12l-1.500-2.500M4 12l2.500-1.500M12 8v4.500l3 2', 'moon.zzz': 'M20 14a8 8 0 1 1-9-10 6.500 6.500 0 0 0 9 10z', 'hand.raised': 'M7 13V7a1.300 1.300 0 0 1 2.600 0V5a1.300 1.300 0 0 1 2.600 0v1a1.300 1.300 0 0 1 2.600 0v2a1.300 1.300 0 0 1 2.600 0v6c0 4-2 7-5.500 7S7 18.500 5 14.500c-.8-1.600 1-2.500 2-1.500z',
  'list.bullet': 'M9 6h11M9 12h11M9 18h11M4.500 6h.01M4.500 12h.01M4.500 18h.01', 'list.number': 'M9 6h11M9 12h11M9 18h11M4.500 4.500v3M4 12h1.500M4 18h1.500', 'line.3.horizontal.decrease.circle': [ROUND, 'M7 9.500h10M9 12.500h6M11 15.500h2'],
  'photo.on.rectangle.angled': 'M4 5h16v14H4zM4 16l5-5 4 4 3-2.500 4 3.500M15.500 9h.01', 'wand.and.stars': 'M4 20L15 9M17 7l1-1M18 12h2M12 4v2M19 4l-1 1', 'puzzlepiece.extension': 'M4 8h5a2 2 0 1 1 4 0h5v5a2 2 0 1 1 0 4v3H4z', 'gearshape': 'M12 8.500a3.500 3.500 0 1 1 0 7 3.500 3.500 0 0 1 0-7zM12 3v3M12 18v3M3 12h3M18 12h3M5.600 5.600l2.200 2.200M16.200 16.200l2.200 2.200M5.600 18.400l2.200-2.200M16.200 7.800l2.200-2.200', 'magnifyingglass': 'M10.500 4a6.500 6.500 0 1 1 0 13 6.500 6.500 0 0 1 0-13zM15.500 15.500L21 21', 'globe': [ROUND, 'M3 12h18M12 3c3 3 3 15 0 18M12 3c-3 3-3 15 0 18'],
  'wifi.exclamationmark': 'M3 9.500c5-5 13-5 18 0M6.500 13c3-3 8-3 11 0M12 17v.01', 'chevron.left.forwardslash.chevron.right': 'M8 7l-5 5 5 5M16 7l5 5-5 5M14 5l-4 14', 'externaldrive.badge.checkmark': [DISK, 'M14 9l1.500 1.500L19 7'], 'externaldrive.badge.timemachine': DISK, 'externaldrive.badge.exclamationmark': DISK, 'exclamationmark.arrow.triangle.2.circlepath': 'M5 9a8 8 0 0 1 14 0M19 5v4h-4M19 15a8 8 0 0 1-14 0M5 19v-4h4M12 9.500v3M12 15v.01', 'bell': 'M6 17V11a6 6 0 0 1 12 0v6zM4 17h16M10.500 20h3', 'trash': 'M5 7h14M9 7V4h6v3M7 7l1 13h8l1-13', 'gear': ROUND,
}
const paths = new Map()
export const missing = new Set()
function shapes(name) {
  let s = paths.get(name)
  if (!s) {
    let raw = SHAPES[name]
    if (!raw) { (name && missing.add(name)); raw = 'M12 8a4 4 0 1 1 0 8 4 4 0 0 1 0-8z' }
    s = [].concat(raw).map(t => ({ how: t[0] === 'f' || t[0] === 'w' ? t[0] : 's', path: new Path2D(t[0] === 'f' || t[0] === 'w' ? t.slice(1) : t) }))
    paths.set(name, s)
  }
  return s
}

const utf8 = new TextDecoder()
const adv = new OffscreenCanvas(8, 8).getContext('2d')
adv.fontKerning = 'none'
/// How wide a character is, of a text one point high. The module lays its text out by this.
export function advance(face, scalar) {
  if (scalar < 32) return 0
  adv.font = fontOf(face, 100)
  return adv.measureText(String.fromCodePoint(scalar)).width / 100
}
const natural = new Map()
function widthOf(font, text) {
  const key = font + '\n' + text
  let w = natural.get(key)
  if (w === undefined) {
    if (natural.size > 6000) natural.clear()
    adv.font = font
    w = adv.measureText(text).width
    natural.set(key, w)
  }
  return w
}
/// Lines as `wrapped` in text.blood breaks them.
function wrapLines(font, text, width) {
  const out = []
  for (const para of text.split('\n')) {
    let cur = ''
    for (let word of para.split(' ')) {
      if (!word) continue
      const next = cur ? cur + ' ' + word : word
      if (widthOf(font, next) <= width + 0.5) { cur = next; continue }
      if (cur) out.push(cur)
      while (widthOf(font, word) > width + 0.5 && word.length > 1) {
        let n = word.length - 1
        while (n > 1 && widthOf(font, word.slice(0, n)) > width) n--
        out.push(word.slice(0, n))
        word = word.slice(n)
      }
      cur = word
    }
    out.push(cur)
  }
  return out
}

/// `f`: the planes as bytes and their counts; `pictures`: canvases by number.
export function drawFrame(c, f, width, height, scale, pictures, shift = 0) {
  c.setTransform(scale, 0, 0, scale, shift, 0)
  c.clearRect(0, 0, width, height)
  const view = b => new DataView(b.buffer, b.byteOffset, b.byteLength)
  const Q = view(f.quads), R = view(f.runs), I = view(f.icons), S = view(f.strokes), M = view(f.images), C = view(f.clips)
  const F = (d, p) => d.getFloat32(p, true), U = (d, p) => d.getUint32(p, true)
  // A clip out of the table, or in the record: false when nothing can be seen through it.
  const box = (x, y, w, h, r) => {
    if (x === 0 && y === 0 && w === 0 && h === 0) return true
    if (!(w > 0 && h > 0)) return false
    c.beginPath()
    if (r) c.roundRect(x, y, w, h, r); else c.rect(x, y, w, h)
    c.clip()
    return true
  }
  const slot = i => {
    if (i === 0xffffffff || i === 0xffff) return true
    if (i >= f.nClips) return false
    const p = i * 32, r = [F(C, p + 16), F(C, p + 20), F(C, p + 24), F(C, p + 28)]
    return box(F(C, p), F(C, p + 4), F(C, p + 8), F(C, p + 12), r.some(x => x > 0) ? r : null)
  }
  // Everything in the order it lies: the page, then what is over it, each in its bands.
  const layers = new Map()
  const put = (over, band, kind, p) => { const k = (over ? 256 : 0) + band; let l = layers.get(k); if (!l) layers.set(k, l = [[], [], [], [], []]); l[kind].push(p) }
  for (let i = 0; i < f.nQuads; i++) { const p = i * 80, g = U(Q, p + 36); put(g & 4, (g >>> 8) & 255, 0, p) }
  for (let i = 0; i < f.nStrokes; i++) { const p = i * 64, g = U(S, p + 56); put(g & 4, (g >>> 8) & 255, 1, p) }
  for (let i = 0; i < f.nImages; i++) { const p = i * 64, g = U(M, p + 60); put(g & 4, (g >>> 8) & 255, 2, p) }
  for (let i = 0; i < f.nIcons; i++) { const p = i * 48, k = I.getUint8(p + 42), w = I.getUint8(p + 43); if ((k & 3) !== 3) put(k & 128, (w & 0xf0) | ((k & 0x3c) >> 2), 3, p) }
  for (let i = 0; i < f.nRuns; i++) { const p = i * 64, a = R.getUint8(p + 43); put(a & 128, (a & 0x48) === 0x48 ? U(R, p + 20) & 255 : 0, 4, p) }
  const each = [quad, stroke, image, icon, run]
  for (const k of [...layers.keys()].sort((a, b) => a - b)) layers.get(k).forEach((l, kind) => { for (const p of l) { c.save(); each[kind](p); c.restore() } })

  function quad(p) {
    const x = F(Q, p), y = F(Q, p + 4), w = F(Q, p + 8), h = F(Q, p + 12), kind = U(Q, p + 32), g = U(Q, p + 36)
    if (!(w > 0 && h > 0)) return
    if (!(g & 32 ? slot(g >>> 16) : box(F(Q, p + 16), F(Q, p + 20), F(Q, p + 24), F(Q, p + 28)))) return
    const H = o => half[Q.getUint16(p + o, true)], radii = [H(40), H(42), H(44), H(46)].map(r => Math.max(0, r)), border = H(48)
    let fill = colour(Q, p + 56), edge = null
    if (kind === 5) {
      const down = H(72) > 0.5, l = down ? c.createLinearGradient(x, y, x, y + h) : c.createLinearGradient(x, y, x + w, y)
      l.addColorStop(0, fill || 'transparent'); l.addColorStop(1, colour(Q, p + 64) || 'transparent')
      fill = l
    } else if (border > 0 && kind !== 4 && kind !== 1) edge = colour(Q, p + 64)
    c.beginPath(); c.roundRect(x, y, w, h, radii)
    if (fill) {
      const blur = kind === 0 ? H(72) : 0, dark = kind === 0 ? H(78) : 0
      if (blur > 0.01 && dark > 0.001) { c.shadowColor = `rgba(0,0,0,${dark})`; c.shadowBlur = blur * scale; c.shadowOffsetY = H(74) * scale }
      c.fillStyle = fill; c.fill()
      c.shadowColor = 'transparent'
    }
    if (edge) { c.clip(); c.lineWidth = 2 * border; c.strokeStyle = edge; c.stroke() }
  }
  function stroke(p) {
    if (!slot(U(S, p + 48))) return
    const kind = U(S, p + 60), caps = U(S, p + 56), ink = colour(S, p + 40), H = o => half[S.getUint16(p + o, true)]
    const x0 = F(S, p), y0 = F(S, p + 4), cx = F(S, p + 8), cy = F(S, p + 12), x1 = F(S, p + 16), y1 = F(S, p + 20), lo = Math.max(0, H(32)), hi = Math.min(1, H(34))
    if (!ink || !(hi > lo)) return
    c.strokeStyle = ink; c.lineWidth = 2 * F(S, p + 24); c.lineCap = caps & 1 ? 'round' : 'butt'
    if (caps & 16 && H(38) > 0.01) { const duty = Math.min(255, U(S, p + 52)) / 255; c.setLineDash([H(38) * duty, H(38) * (1 - duty)]) }
    c.beginPath()
    if (kind === 2) c.arc(x0, y0, x1, cx + (cy - cx) * lo, cx + (cy - cx) * hi, cy < cx)
    else if (kind === 1) { c.moveTo(x0, y0); c.quadraticCurveTo(cx, cy, x1, y1) }
    else { c.moveTo(x0 + (x1 - x0) * lo, y0 + (y1 - y0) * lo); c.lineTo(x0 + (x1 - x0) * hi, y0 + (y1 - y0) * hi) }
    c.stroke()
  }
  function image(p) {
    const pic = pictures.get(U(M, p + 56)), g = U(M, p + 60)
    if (!pic || !(g & 32 ? slot(g >>> 16) : box(F(M, p + 16), F(M, p + 20), F(M, p + 24), F(M, p + 28)))) return
    const u0 = F(M, p + 32) * pic.width, v0 = F(M, p + 36) * pic.height, u1 = F(M, p + 40) * pic.width, v1 = F(M, p + 44) * pic.height
    c.globalAlpha = Math.min(1, half[M.getUint16(p + 54, true)])
    c.drawImage(pic, u0, v0, u1 - u0, v1 - v0, F(M, p), F(M, p + 4), F(M, p + 8), F(M, p + 12))
  }
  function icon(p) {
    const kind = I.getUint8(p + 42), at = U(I, p + 32), n = U(I, p + 36)
    if (!(kind & 64 ? slot(U(I, p + 16)) : box(F(I, p + 16), F(I, p + 20), F(I, p + 24), F(I, p + 28)))) return
    const name = utf8.decode(f.text.subarray(at, at + n)), x = F(I, p), y = F(I, p + 4), w = F(I, p + 8), h = F(I, p + 12)
    const pt = I.getUint16(p + 40, true) / 16 || Math.min(w, h), z = pt * 1.15 / 24
    const ink = `rgba(${I.getUint8(p + 44)},${I.getUint8(p + 45)},${I.getUint8(p + 46)},${I.getUint8(p + 47) / 255})`
    if ((kind & 3) === 2) { c.font = fontOf(0, pt); c.textAlign = 'center'; c.textBaseline = 'middle'; c.fillText(name, x + w / 2, y + h / 2); return }
    c.translate(x + w / 2 - 12 * z, y + h / 2 - 12 * z); c.scale(z, z)
    c.lineWidth = 1.8; c.lineCap = c.lineJoin = 'round'; c.fillStyle = c.strokeStyle = ink
    for (const s of shapes(name)) {
      // What lies on a filled shape is cut out of the page's colour, near enough: a light line on it.
      if (s.how === 'w') { c.strokeStyle = f.back; c.stroke(s.path); c.strokeStyle = ink } else if (s.how === 'f') { c.fill(s.path); c.stroke(s.path) } else c.stroke(s.path)
    }
  }
  function run(p) {
    const at = U(R, p + 32), n = U(R, p + 36)
    if (!n) return
    const a = R.getUint8(p + 43), indexed = a & 64, banded = (a & 0x48) === 0x48
    if (!(indexed ? slot(U(R, p + 16)) : box(F(R, p + 16), F(R, p + 20), F(R, p + 24), F(R, p + 28)))) return
    const zoom = banded && F(R, p + 24) > 0 ? F(R, p + 24) : 1
    const size = R.getUint16(p + 40, true) / 16 * zoom, face = R.getUint8(p + 42), align = a & 3
    const x = F(R, p) + F(R, p + 48), y = F(R, p + 4) + F(R, p + 52), w = F(R, p + 8), h = F(R, p + 12)
    const font = fontOf(face, size), line = 16 * size / 13
    c.font = font; c.fontKerning = 'none'; c.textBaseline = 'alphabetic'; c.textAlign = align === 1 ? 'center' : align === 2 ? 'right' : 'left'
    c.fillStyle = `rgba(${R.getUint8(p + 44)},${R.getUint8(p + 45)},${R.getUint8(p + 46)},${R.getUint8(p + 47) / 255})`
    const text = utf8.decode(f.text.subarray(at, at + n)), tx = align === 1 ? x + w / 2 : align === 2 ? x + w : x
    // One line where one fits; else as many as the box is high for.
    const lines = h > line * 1.5 || text.includes('\n') ? wrapLines(font, text, w) : [text]
    const from = lines.length > 1 ? y + Math.max(0, (h - lines.length * line) / 2) : y + (h - line) / 2
    lines.forEach((t, i) => c.fillText(t, tx, Math.round((from + i * line + 0.77 * line) * scale) / scale))
  }
}
