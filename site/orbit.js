const motion = matchMedia('(prefers-reduced-motion: reduce)')
const orbit = document.querySelector('.orbit')
const tour = document.querySelector('#look')
const visible = new Set()
const animations = []
let app

// Blood supplies geometry and timing. Let the compositor interpolate transforms.
function launch() {
  orbit.querySelectorAll('.planet').forEach((planet, i) => {
    const period = app.period(i)
    function pose(t, scale) {
      const angle = app.angle(i, t)
      const distance = app.radius(i) / .3192 * scale
      return {transform:`rotate(${angle}rad) translateX(${distance}%) rotate(${-angle}rad)`}
    }
    const spin = planet.animate([pose(0,1),pose(period,1)], {delay:1200,duration:period*1000,iterations:Infinity})
    const enter = planet.animate(Array.from({length:31}, (_,j) =>
      pose(0,.83+.17*app.reveal(i,j/25))), {duration:1200})
    animations.push(spin, enter)
  })
}

function update() {
  for (const animation of animations) {
    if (animation.playState === 'finished') continue
    if (visible.has(orbit) && !document.hidden && !motion.matches) animation.play()
    else animation.pause()
  }
}
document.addEventListener('visibilitychange', update)
motion.addEventListener('change', () => {
  if (motion.matches) animations.splice(0).forEach(animation => animation.cancel())
  else if (app) launch()
  update()
})

const observer = new IntersectionObserver(entries => {
  for (const {target,isIntersecting} of entries) {
    if (isIntersecting) visible.add(target)
    else visible.delete(target)
    target.classList.toggle('active',isIntersecting)
  }
  update()
})
observer.observe(orbit)
const reveal = new IntersectionObserver(entries => {
  for (const entry of entries) {
    if (!entry.isIntersecting) continue
    entry.target.classList.add('arrive')
    reveal.unobserve(entry.target)
  }
})
document.querySelectorAll('section h2, .card, .benefits a, .choose').forEach(el => reveal.observe(el))

async function start() {
  const response = await fetch('landing.wasm')
  const {instance} = await WebAssembly.instantiate(await response.arrayBuffer())
  app = instance.exports
  if (!motion.matches) launch()
  update()
}
start().catch(error => console.warn('Static orbit', error))

// The tour owns one real app session. Scroll selects a destination. Only the
// guide can replay a session, and touching the app requires explicit takeover.
const devices = tour.querySelector('.devices')
const chapters = [...tour.querySelectorAll('article')]
const statusLine = tour.querySelector('[role=status]')
const take = tour.querySelector('.take')
const swap = tour.querySelector('.swap')
const replay = tour.querySelector('.replay')
const labels = ['Scan to pair','Devices paired','Login synced','Code on phone','Enter a vault name']
const stage = tour.querySelector('.stage')
const mobile = matchMedia('(max-width: 960px)')
let frame, active = false, manual = false, current = -1, target = 0
let position = 0, tick, unload, timeout, preparing = false, taking = false

function failed() {
  clearTimeout(timeout)
  statusLine.textContent = 'Demo unavailable'
  devices.querySelector('.loading').textContent = 'Retry or open the full demo.'
  replay.disabled = false
  take.disabled = true
}

function mount() {
  clearTimeout(timeout)
  frame?.remove()
  current = -1
  preparing = taking = manual = false
  take.disabled = replay.disabled = true
  take.hidden = false
  swap.hidden = true
  replay.textContent = 'Restart'
  devices.classList.remove('ready')
  devices.querySelector('.loading').textContent = 'Loading Vulti…'
  statusLine.textContent = 'Starting devices…'
  const next = frame = document.createElement('iframe')
  next.title = 'Live Vulti computer and phone'
  next.inert = true
  next.onload = () => {
    const win = next.contentWindow
    function ready() {
      if (frame !== next) return
      clearTimeout(timeout)
      devices.classList.add('ready')
      replay.disabled = take.disabled = false
      scrollTour()
    }
    if (win.demo?.ready) ready()
    else {
      win.addEventListener('devices-ready',ready,{once:true})
      win.addEventListener('devices-failed',() => { if (frame === next) failed() },{once:true})
    }
  }
  timeout = setTimeout(failed,30000)
  next.src = 'demo/?inline'
  devices.append(next)
}

function caption() {
  if (manual || taking) return
  statusLine.textContent = motion.matches ? 'Manual demo' : current < target ? 'Preparing devices…' : labels[target]
}

// Prepare the next action while its preceding screen is still readable.
// Scrolling only seeks the worker's display lists, never restarts a session.
async function prepare() {
  if (preparing || manual || taking || motion.matches || !active || document.hidden) return
  const session = frame, demo = session?.contentWindow?.demo
  if (!demo?.ready) return
  preparing = true
  try {
    while (active && !document.hidden && !motion.matches && !taking &&
           current < (position > 3.05 ? 4 : 3)) {
      await demo.advance(current + 1)
      if (frame !== session) return
      current++
      caption()
    }
  } catch (error) {
    if (frame !== session) return
    console.warn('Vulti walkthrough',error)
    statusLine.textContent = 'Restart to replay'
    await release(session)
  } finally {
    if (session === frame) {
      preparing = false
      if (taking && !manual) takeControl()
    }
  }
}
async function release(session) {
  if (session !== frame) return
  manual = true
  await session.contentWindow.demo.release()
  if (session !== frame) return
  session.inert = false
  take.hidden = true
  swap.hidden = false
  replay.textContent = 'Restart tour'
  devices.style.transform = ''
  session.focus({preventScroll:true})
}

// When taking control of a past stop, reconstruct only the disposable sample
// session. No user-edited state participates in the scroll cache.
async function takeControl() {
  taking = take.disabled = true
  statusLine.textContent = 'Opening app…'
  if (preparing) return
  const session = frame, demo = session.contentWindow.demo
  const goal = motion.matches ? current : target
  try {
    if (current > goal) {
      await new Promise(resolve => {
        session.contentWindow.addEventListener('devices-ready', resolve, {once:true})
        demo.restart()
      })
      current = -1
    }
    while (current < goal && session === frame) {
      await demo.advance(current + 1)
      if (session !== frame) return
      current++
    }
    if (session !== frame) return
    statusLine.textContent = 'You have control'
    if (!motion.matches) await demo.seek(goal,goal === 0 ? 0 : 1)
    await release(session)
  } catch (error) {
    if (session === frame) failed()
  }
}
take.onclick = takeControl
swap.onclick = () => frame.contentWindow.demo.swap()
replay.onclick = mount

function scrollTour() {
  tick = 0
  if (!active) return
  if (!frame && (scrollY > 0 || location.hash)) mount()
  const narrow = mobile.matches
  const focus = narrow ? (stage.offsetHeight + innerHeight)/2 : innerHeight/2
  const mid = chapters.map(node => {
    const box = node.getBoundingClientRect()
    return box.top + box.height/2
  })
  let i = 0
  while (i < mid.length-2 && mid[i+1] < focus) i++
  const u = Math.min(1, Math.max(0, (focus-mid[i])/(mid[i+1]-mid[i])))
  const cursor = i+u
  position = i + (app ? app.scrub(u) : u)
  if (!taking && !manual) target = Math.round(cursor)
  const still = motion.matches
  for (const [j,node] of chapters.entries()) {
    node.style.setProperty('--emphasis',still ? 1 : Math.max(.52,1-.65*Math.abs(j-cursor)))
  }
  stage.style.setProperty('--progress', (cursor+1)*20+'%')
  const demo = frame?.contentWindow?.demo
  if (!demo?.ready || manual || taking) return
  if (!still) {
    const phone = i === 0 ? u : i === 3 ? 1 : 1-Math.sin(Math.PI*u)
    demo.seek(position,phone)
    const wave = Math.sin(2*Math.PI*u)
    devices.style.transform = 'translateY('+(-7*(app ? app.travel(wave) : wave))+'px)'
  } else devices.style.transform = ''
  caption()
  prepare()
}
addEventListener('scroll',() => { if (active && !tick) tick = requestAnimationFrame(scrollTour) }, {passive:true})
addEventListener('resize',scrollTour)
motion.addEventListener('change',() => { if (frame && !manual && !taking) mount() })
document.addEventListener('visibilitychange',scrollTour)
new IntersectionObserver(([entry]) => {
  active = entry.isIntersecting
  clearTimeout(unload)
  if (active) scrollTour()
  else if (!manual && !taking) {
    unload = setTimeout(() => {
      clearTimeout(timeout)
      frame?.remove()
      frame = null
    },20000)
  }
}).observe(tour)
