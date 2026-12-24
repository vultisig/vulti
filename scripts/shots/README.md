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

Not in the run: `site/img/ios-key-*` and `ios-keypick-*` (the picture-key
screens) were taken separately on 4 Dec.

`sheet.swift` lays PNGs side by side to review a run:
`swift scripts/shots/sheet.swift out.jpg a.png b.png …`.

## Android (by hand on an emulator)

No capture app: the shots come from the real app on an emulator (AVD
`vulti-store`, Pixel 9, Android 16 `google_apis` arm64, 1080 × 2424).

1. Build with `scripts/build-android.sh` and `scripts/build-vulti-net.sh
   android`, then `./gradlew :vault:assembleDebug`; install with
   `adb -s emulator-5554 install -r`. Always name the emulator: a phone may
   be plugged in.
2. `adb shell locksettings set-pin 1234` (the app asks for the device
   credential), and System UI demo mode for a 9:41 status bar:
   `settings put global sysui_demo_allowed 1`, then
   `am broadcast -a com.android.systemui.demo -e command clock -e hhmm 0941`
   (and `battery`, `network`, `notifications -e visible false`).
3. Create a one-device vault "atlas" (Unlock, type a new name, Create),
   with its QR code and picture key saved to Pictures and checked.
4. Push a demo CSV and files to /sdcard/Download; "+" > Import Passwords…
   (the CSV's OTPAuth column brings 2FA codes) and "+" > File.
5. `adb exec-out screencap -p`, with `cmd uimode night yes/no` for dark.

## Play feature graphic

`swift scripts/shots/render-html.swift scripts/shots/feature-graphic.html
docs/store/assets/play/feature-graphic.png 1024 500` renders the HTML with
WebKit to an opaque PNG (Play refuses alpha).
