(() => {
  const reduced = matchMedia('(prefers-reduced-motion: reduce)')
  const all = (root, selector) => [...root.querySelectorAll(selector)]
  const pressed = b => b.getAttribute('aria-pressed') === 'true'
  const select = (buttons, index) => buttons.forEach((b,i) => b.setAttribute('aria-pressed', i === index))

  const trace = document.querySelector('.trace')
  const paths = all(trace,'.route')
  const modes = all(trace,'.segments button')
  const caption = trace.querySelector('figcaption')
  const [prev, next] = all(caption,'button')
  let route = 0, step = -1, guided = true

  function showStep(n, manual = false) {
    if (manual) {
      guided = false
      caption.querySelector('div').setAttribute('aria-live','polite')
    }
    const stops = all(paths[route],'.hop')
    n = (n + stops.length) % stops.length
    if (n === step) return
    select(stops,n)
    all(paths[route],'.wire').forEach((wire,i) => {
      wire.classList.toggle('lit',step >= 0 && i === Math.min(n,step) && Math.abs(step-n) === 1)
      wire.classList.toggle("back",n < step)
    })
    caption.querySelector('small').textContent = '0'+(n+1)+' / 04'
    caption.querySelector('p').textContent = stops[n].dataset.detail
    step = n
  }
  modes.forEach((button,i) => button.onclick = () => {
    route = i
    select(modes,i)
    paths.forEach((node,j) => node.hidden = j !== i)
    step = -1
    showStep(0,true)
  })
  for (const path of paths) all(path,'.hop').forEach((button,i) => button.onclick = () => showStep(i,true))
  prev.onclick = () => showStep(step-1,true)
  next.onclick = () => showStep(step+1,true)
  showStep(0)

  // Follow the reading line until a visitor picks a step themselves.
  let tick = 0
  function readStep() {
    tick = 0
    if (reduced.matches || !guided) return
    const box = trace.getBoundingClientRect()
    const through = (innerHeight*.5 - box.top) / box.height
    showStep(Math.max(0, Math.min(3,Math.floor(through*4))))
  }
  function onScroll() {
    if (guided && !tick) tick = requestAnimationFrame(readStep)
  }
  new IntersectionObserver(([entry]) => {
    if (entry.isIntersecting) { readStep(); addEventListener('scroll',onScroll,{passive:true}) }
    else removeEventListener('scroll',onScroll)
  }).observe(trace)

  // This comparison never touches the live vault or makes network requests.
  for (const net of all(document,'.network')) {
    const choices = all(net,'.segments button')
    const send = net.querySelector('.send')
    const replayLabel = send.textContent
    const [from,to] = all(net,'.terminal small')
    let version = 1, finish, tried = false
    function settle() {
      to.textContent = from.textContent
      send.disabled = false
      send.textContent = replayLabel
    }
    function sync() {
      tried = true
      clearTimeout(finish)
      from.textContent = 'Version '+(++version)
      if (reduced.matches) return settle()
      send.disabled = true
      send.textContent = choices.length ? 'Syncing…' : 'Playing…'
      net.classList.remove('sending')
      void net.offsetWidth
      net.classList.add('sending')
      finish = setTimeout(settle,1360)
    }
    function connection(i) {
      select(choices,i)
      const {route,note} = choices[i].dataset
      net.dataset.route = route
      const bend = route === 'nearby' ? 100 : 50
      for (const line of all(net,'.link-line polyline')) line.setAttribute('points', `0,50 50,${bend} 100,50`)
      for (const node of all(net,'.station')) node.hidden = node.dataset.mode !== route
      net.querySelector('figcaption p').textContent = note
    }
    from.textContent = 'Version 1'
    to.setAttribute('aria-live','polite')
    settle()
    if (choices.length) connection(0)
    choices.forEach((button,i) => button.onclick = () => { connection(i); sync() })
    send.onclick = sync
    new IntersectionObserver(([entry],observer) => {
      if (!entry.isIntersecting) return
      observer.disconnect()
      if (!tried && !reduced.matches) sync()
    }, {threshold:.5}).observe(net)
  }

  const picks = all(document,'.pick')
  const info = all(document,'.setinfo')
  const dial = document.querySelector('.unlock')
  const parts = all(dial,'.parts button')
  const options = {
    one: ['phone','photo','qr'],
    watch: ['phone','watch','qr'],
    two: ['phone','laptop','key'],
    three: ['phone','laptop','tablet']
  }
  const labels = {phone:'Phone',laptop:'Computer',watch:'Watch',tablet:'Tablet',photo:'Picture key',qr:'QR code',key:'Spare key'}
  let phoneRequired
  function updateLock() {
    const [phone, second, third] = parts.map(pressed)
    const count = Number(phone) + Number(second) + Number(third)
    const open = phoneRequired ? phone && (second || third) : count >= 2
    dial.classList.toggle('open',open)
    dial.querySelector('.gauge').style.strokeDashoffset = open ? 0 : count ? 50 : 100
    dial.querySelector('strong').textContent = open ? 'Vault open' : 'Vault locked'
    let hint = count ? 'Select one more part.' : 'Select two parts to open the sample vault.'
    if (phoneRequired) {
      const method = second ? parts[1].innerText : 'QR code'
      hint = !second && !third ? 'Use your phone with either unlock method.'
        : !phone ? 'Phone required. The vault lives on your phone.'
        : 'Unlocked with Phone + ' + method + '.'
    } else if (open) hint = 'Deselect a part to test what happens if you lose it.'
    dial.querySelector('p').textContent = hint
  }
  function choose(b) {
    const setup = b.dataset.s
    phoneRequired = setup === 'one' || setup === 'watch'
    dial.classList.toggle('single', phoneRequired)
    const steps = all(document,'#how .steps li')
    steps[1].textContent = {
      one: 'Save the picture key and QR code separately from your device.',
      watch: 'Pair your watch and save the QR code away from your phone.',
      two: 'Scan the pairing code with your second device.',
      three: 'Scan the pairing code with your other devices.'
    }[setup]
    steps[2].hidden = setup === 'three'
    steps[2].textContent = phoneRequired ? 'Back up your vault regularly.' : 'Save the emergency key separately from both devices.'
    for (const q of picks) {
      q.classList.toggle('on',b === q)
      q.setAttribute('aria-checked',b === q)
      q.tabIndex = b === q ? 0 : -1
    }
    for (const panel of info) panel.hidden = panel.dataset.s !== setup
    parts.forEach((part,i) => {
      const name = options[setup][i]
      part.querySelector('use').setAttribute('href','#ic-'+name)
      part.querySelector('span').textContent = labels[name]
      part.setAttribute('aria-pressed',false)
    })
    updateLock()
  }
  parts.forEach((b,i) => b.onclick = () => {
    // Watch or picture key and QR are alternate ways to unlock the same phone.
    if (phoneRequired && i > 0) parts[3-i].setAttribute('aria-pressed',false)
    b.setAttribute('aria-pressed', !pressed(b))
    updateLock()
  })
  picks.forEach((b,i) => {
    b.onclick = () => choose(b)
    b.onkeydown = e => {
      const delta = {ArrowLeft:-1,ArrowRight:1,ArrowUp:-1,ArrowDown:1}[e.key]
      if (!delta) return
      e.preventDefault()
      const other = picks[(i+delta+picks.length)%picks.length]
      choose(other)
      other.focus()
    }
  })
  choose(picks.find(b => b.classList.contains('on')))
})()

// Hover previews a feature. Click to keep it open.
for (const row of document.querySelectorAll('#features .list details')) {
  let timer, preview = false
  row.addEventListener('pointerenter', event => {
    if (event.pointerType !== 'mouse' || row.open) return
    timer = setTimeout(() => {
      if (!row.open && row.matches(':hover')) preview = row.open = true
    }, 120)
  })
  row.addEventListener('pointerleave', () => {
    clearTimeout(timer)
    if (preview && !row.querySelector('p:focus-within')) row.open = false
    preview = false
  })
  row.querySelector('summary').addEventListener('click', event => {
    clearTimeout(timer)
    if (preview && event.detail) event.preventDefault()
    preview = false
  })
}
