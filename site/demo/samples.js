// Example files for the panels of the devices: drawn here, made up, and nobody's.
const CARD = ['HARBOUR BANK', '4111 1111 1111 1111', 'VALID THRU 09/31', 'ADA EXAMPLE'], PASSPORT = ['PASSPORT', 'P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<', 'L898902C36UTO7408122F1204159ZE184226B<<<<<10']
const bytesOf = async c => new Uint8Array(await (await new Promise(r => c.toBlob(r, 'image/png'))).arrayBuffer())
function drawn(w, h, f) { const c = Object.assign(document.createElement('canvas'), { width: w, height: h }); f(c.getContext('2d')); return c }
const card = () => drawn(860, 540, g => { g.fillStyle = '#22406b'; g.fillRect(0, 0, 860, 540); g.fillStyle = '#d9b36a'; g.fillRect(70, 200, 110, 80); g.fillStyle = '#fff'; g.font = '600 38px sans-serif'; g.fillText(CARD[0], 60, 90); g.font = '56px monospace'; g.fillText(CARD[1], 60, 360); g.font = '30px monospace'; g.fillText(CARD[2], 60, 425); g.fillText(CARD[3], 60, 485) })
const passport = () => drawn(1100, 700, g => { g.fillStyle = '#efe6d6'; g.fillRect(0, 0, 1100, 700); g.fillStyle = '#bba'; g.fillRect(60, 120, 260, 340); g.fillStyle = '#222'; g.font = '600 40px sans-serif'; g.fillText('PASSPORT, A SPECIMEN', 60, 80); g.font = '34px monospace'; g.fillText(PASSPORT[1], 60, 580); g.fillText(PASSPORT[2], 60, 640) })
const photo = () => drawn(1200, 800, g => { const s = g.createLinearGradient(0, 0, 0, 800); s.addColorStop(0, '#79b4e0'); s.addColorStop(1, '#f7e3bd'); g.fillStyle = s; g.fillRect(0, 0, 1200, 800); g.fillStyle = '#fff3c4'; g.beginPath(); g.arc(880, 230, 80, 0, 7); g.fill(); g.fillStyle = '#4d7358'; g.beginPath(); g.moveTo(0, 800); g.lineTo(0, 560); g.lineTo(380, 380); g.lineTo(700, 600); g.lineTo(1000, 470); g.lineTo(1200, 580); g.lineTo(1200, 800); g.fill() })
const CSV = 'name,url,username,password\nHarbour Bank,https://harbour.example/login,ada,Made-up 2!\nPaper Shop,https://paper.example/,ada@mail.example,Made-up 3!\n'
/// `Asked.kind` (blood/web/stand_ins.blood): the examples that fit it. `lines`: what a Mac would read in the picture (Vision); a page has no reader of texts.
const FOR = {
  1: [['photo.png', photo], ['note.txt', 'A made-up note in a file.\n']], 2: [['card.png', card, CARD], ['passport.png', passport, PASSPORT], ['photo.png', photo]], 3: [['passwords.csv', CSV]], 5: [['photo.png', photo]],
}
export const samples = (kind, type) => (FOR[kind] || []).map(([name, what, lines]) => ({ name, async make() { const bytes = typeof what === 'string' ? new TextEncoder().encode(what) : await bytesOf(what()); return { x: { name, type: type(name), bytes: bytes.buffer }, lines } } }))
