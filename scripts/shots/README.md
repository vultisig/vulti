# Screenshots for the site and the stores

`pictures.json` lists every picture, the code that draws its screen, and how
to retake it. `python3 scripts/pictures.py` names the ones whose screen has
changed. After retaking some: look at them, then
`python3 scripts/pictures.py taken NAME...`. If the code changed but the
picture still shows it: `python3 scripts/pictures.py same NAME "why"`.

## iPhone and Mac (automatic)

`zsh scripts/shots/take.sh` builds "VultiShot", a throwaway copy of the
Apple app patched by `patch.py`: software keys, a temporary store, no
sync, no help (?) buttons, no "On trial" section, and a driver that sets up
a two-device demo vault ("atlas", alex@morgan.example) over loopback, fills
it and steps through the screens. `loop.sh` takes each screen in light and
dark (`xcrun simctl io`); the Mac app grabs its own window. It writes
`site/img` (iPhone 690 × 1500, Mac 1040 × 1440) and
`docs/store/assets/app-store/6.9` (1320 × 2868, iPhone 18 Pro Max).

`project.yml` is the capture app's XcodeGen file. It mirrors the link
settings of `apple/project.yml` (VultiFFI, tailcat, vulti-net): update it
when those change. When app code moves, a `patch.py` anchor can stop
matching; its assert names the file and the text to re-anchor.

It also renders `site/og.png`, the link preview, from `scripts/og-image.html`
with the new pictures.

The home page shows WebP copies of `site/img`: after retaking a picture, run
`python3 scripts/site-webp.py`.

`sheet.swift` lays PNGs side by side to review a run:
`swift scripts/shots/sheet.swift out.jpg a.png b.png …`.

## Android (`android-shots.py`)

    python3 scripts/shots/android-shots.py && node scripts/shots/panels/render.mjs

The shots come from the real app, a debug build, on an emulator (AVD
`vulti-store`, Pixel 9, Android 16 `google_apis` arm64, 1080 × 2424, screen
lock 1234). The script starts it read-only on its own port, sets up the
one-device vault "atlas" by pressing the buttons, imports `patch.py`'s logins as
a CSV, adds the files, takes the captures and stops it. Only that emulator is
ever used: a phone may be plugged in. Build first with
`scripts/build-android.sh`, `scripts/build-vulti-net.sh android` and
`./gradlew :vault:assembleDebug`. When a button's words change, it stops with
what it looked for and what is on the screen.

## Store listing panels (`panels/`)

    node scripts/shots/panels/render.mjs

Makes every picture the listings show: `app-store/panels/6.9` and `6.3`,
`play/panels`, and Play's banner (`feature-graphic.html`), all opaque PNGs. It
needs Playwright with Chromium and runs on any system. `panels.html` holds the
headlines, layout and colours. Every screen, and every enlarged piece, is a crop
of a capture made above, so run it after retaking any. A crop is given in the
capture's pixels: if a screen's layout moves, look at the panels and set it
again. Headlines must be true of the app (docs/store/store-listing.md).

The font is Schibsted Grotesk (`panels/font`, SIL Open Font License); it is not
in any app.
