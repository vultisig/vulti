# Store submission kit

Everything App Store Connect and Google Play Console ask for at the
store launch, and where each piece is. Copy is in
[store-listing.md](store-listing.md); legal text is in
[privacy-policy.md](privacy-policy.md) (live at vulti.org/privacy.html) and
[third-party-notices.md](third-party-notices.md).

## Launch to-do

Published by Vulti Holdings Limited. Order: Google Play, the Apple App
Store, then the Chrome Web Store. Every app is `org.vulti.app`. Android
26.8 (8) is public on [Google Play](https://play.google.com/store/apps/details?id=org.vulti.app)
since 2026-12-26, the day 26.7 (7) came out there first. iPhone 26.7 (7) is public
on the [App Store](https://apps.apple.com/app/id6851315119) since 2026-12-27.
26.9 (9) was sent for review on both stores the same day (on Apple's it takes
the place of 26.8), and waits for approval, then for the owner to release it. Chrome is a draft. Versions go by
year and build (26.N is always build N, on every app): the stores launch on
26.7 (7). A build number is spent once a file is uploaded to a store, even in
a draft.

### Apple App Store (iPhone)

You (Vulti Holdings):
1. App record: created 2026-12-23 (Apple ID 6851315119, bundle ID and SKU
   `org.vulti.app`, "Vulti Password Manager"). Saved as a draft: text,
   links, categories, age rating (4+), review notes, manual release.
   Price free; every country but France (encryption declaration,
   see store-listing.md) and China mainland, which asks for a security
   assessment report. Content rights saved 2026-12-24. App Privacy
   ("Data Not Collected") published the same day. Build 26.1 (1) was
   uploaded 2026-12-24 and is not used; 26.6 (6) was submitted for review
   the same day and taken out 2026-12-25 for 26.7 (7), public since 2026-12-27. The review notes need no Mac: one or two iPhones.
2. Review video: done, attached to the review information 2026-12-24
   (assets/app-store/review-video.mp4). Recorded in the iOS Simulator, so
   the camera scan is not shown. A new version does not carry it over:
   attach it again each time (26.9: done).
3. App Privacy answers, export compliance (exempt, without France; ask counsel
   whether the yearly US self-classification report is due), EU trader status under the DSA
   (the address, phone and email shown on EU listings).
4. Approve the copy in store-listing.md.

App review (release owner): archive the tagged release and upload it. It is
submitted only on the owner's word.

### Chrome Web Store (browser extension)

The extension needs the Vulti app on the same computer (Mac, Windows or
Linux), so the Mac app's notarized download must be live first.

You (Vulti Holdings):
5. Chrome Web Store developer account for Vulti Holdings (one-off $5,
   2-step verification on the Google account; a group publisher lets more
   than one person manage it), with trader status for the EU.
6. The extension's ID: `lpoabbcehnneneflmhfkmfahdhieedgm`. Done 2026-12-22: the
   store item (a draft, not published) has it, extension/manifest.json's
   `key` is the item's public key, and the apps allow it. The private key
   is the owner's, never in this repo.
   - Publish only once apps that allow this ID are out.
   - The real upload is build-extension.sh's zip, with no `key.pem`.
7. Privacy practices tab: single purpose, permission reasons and data
   use are drafted in store-listing.md; confirm them.
8. Approve the screenshot captions (assets/chrome-web-store).

Ready: icon 128, four 1280 × 800 screenshots, the 440 × 280 promo tile
(assets/chrome-web-store, made by scripts/shots/chrome/chrome-shots.sh
from the real popup with demo data), listing text and permission
justifications (store-listing.md), privacy policy URL.

App review: `sh scripts/build-extension.sh` at the release tag, upload
the `vulti-chromium-<version>.zip` it makes. extension/manifest.json
carries the same version as the apps.

### Google Play

An app's ID is fixed on Play, so `org.vulti.app` is a new Play app. The
first one, `com.vulti.app`, only ever had an internal test (0.1.25, one
tester). That test was paused 2026-12-24; don't upload to it again.

Done 2026-12-24: the app is created, its listing and setup forms are filled
in. 0.1.25 (version code 3) is live in internal testing, for the owner
only: https://play.google.com/apps/internaltest/4699785822352708338
Version code 5 (26.1) was discarded unsent; it stays in Play's library, so
the number is spent. 26.6 (6) was sent for review 2026-12-24 with managed
publishing on, and approved but not published; 26.7 (7) followed 2026-12-25
and came out 2026-12-26, then 26.8 (8) the same day. 26.9 (9) was sent for review 2026-12-27. Uploaded builds are in `releases/` in the
main checkout.

Google signs with three certificates (the first key, its upgraded key and a
post-quantum one). All three SHA-256s are in
`site/.well-known/assetlinks.json`, or vulti.org/c links open the site.
Raise `versionCode` for every later upload. A phone with a build signed by
another key cannot update to Play's: it joins the vault again.

### For every store

- Public contact email: info@vultisig.com (as on the site) or a vulti.org
  address.
- iroh relays: the apps use n0's free public relays; your own or paid ones
  before launch (SPEC limit 33).

Status: ✅ ready · ✏️ drafted, owner to confirm · ❌ missing

## Both stores

| Item | Status | Where / value |
|---|---|---|
| Publisher | ✅ | Vulti Holdings Limited, Intershore Chambers, Road Town, Tortola, BVI (from site/privacy.html) |
| Copyright line | ✅ | `2026 Vulti Holdings Limited` |
| Privacy policy URL | ✅ | https://vulti.org/privacy.html |
| Terms URL | ✅ | https://vulti.org/terms.html |
| Marketing / website URL | ✅ | https://vulti.org/ |
| Support URL | ✅ | https://vulti.org/docs.html |
| Contact email (public on Play) | ✏️ | info@vultisig.com, as on the site; a vulti.org address may be wanted |
| Review demo video (two-device flow) | ✅ | assets/app-store/review-video.mp4 (1920 × 1080, 1 min 51 s, 4.5 MB, no sound): setup, joining, emergency key, a login, AutoFill, unlock. iOS Simulator, demo vault. Attached at Apple |
| Version | ✏️ | 26.7 (build 7) at launch, the same on every store; Apple's version page says so |

## Apple App Store (iPhone app only)

The iPhone app is iPhone-only (`TARGETED_DEVICE_FAMILY 1`), so no iPad
screenshots are needed. The Mac app has no sandbox and ships as a
notarized download, not on the Mac App Store.

| Item | Status | Where |
|---|---|---|
| App icon 1024 | ✅ | apple/Phone/Assets.xcassets/AppIcon.appiconset/icon-1024.png (in the build) |
| iPhone screenshots | ✅ | assets/app-store/6.3/light (1206 × 2622, the size Apple requires) and 6.9/light (1320 × 2868, optional), 8 each in listing order; dark the same. Retaken 2026-12-24 for 26.7 with `zsh scripts/shots/take.sh`, and uploaded 2026-12-25; retaken again for 26.9. The listing uses the designed panels made from them, assets/app-store/panels/6.3 and 6.9, 8 each, uploaded 2026-12-27 with 26.9. Apple locks the pictures while a version waits for review: changing them means removing it from review and submitting it again |
| Apple Watch screenshots | ✅ | assets/app-store/watch (416 × 496, Series 12 46 mm), 4 in listing order, retaken for 26.9 and uploaded 2026-12-27. They show the version, so retake them for every release, which `pictures.py` does not ask for: `zsh scripts/shots/watch.sh` |
| Name, subtitle, promo text, description, keywords | ✏️ | store-listing.md |
| Category, age rating answers | ✏️ | store-listing.md |
| App Privacy answers | ✅ | store-listing.md ("Data Not Collected", published 2026-12-24) |
| Export compliance | ✅ | store-listing.md; exempt (`ITSAppUsesNonExemptEncryption` false), so not offered in France |
| App Review notes | ✏️ | store-listing.md; saved in App Store Connect; they need no Mac download |
| Bundle ID / team | ✅ | org.vulti.app, team 5BP27CHH4Y |

## Google Play (Android)

| Item | Status | Where |
|---|---|---|
| Package name | ✏️ | `org.vulti.app` (android/vault), as on Apple. Permanent after the first upload; a new Play app, since `com.vulti.app` was the internal test's. (`com.vulti.devicetest` is the test module, android/app, never uploaded) |
| App icon 512 × 512 | ✅ | assets/play/icon-512.png (from the iOS 1024 icon) |
| Feature graphic 1024 × 500 | ✅ | assets/play/feature-graphic.png, in the panels' look; uploaded 2026-12-27 with 26.9 |
| Phone screenshots (2–8, 9:16) | ✅ | assets/play/panels (6, 1080 × 1920), uploaded 2026-12-27 with 26.9. Captures retaken 2026-12-27 for 26.9. Raw emulator captures in assets/play/raw (1080 × 2424: over Play's 2:1 limit, not for upload) |
| Title, short and full description | ✏️ | store-listing.md |
| Category, content rating (IARC) answers | ✏️ | store-listing.md |
| Data safety answers | ✏️ | store-listing.md (Device ID, processed ephemerally) |
| App access instructions | ✏️ | store-listing.md (same as Apple review notes) |
| Release AAB signed with the upload key | ✅ | `:vault:bundleRelease` with android/keystore.properties (App review builds it) |
| Developer account type | ✏️ | An organization account (Vulti Holdings) skips the 12-tester / 14-day closed test that new personal accounts need |

## Screenshots

All are of a demo vault (alex@morgan.example), never a real one; the
recipe and scripts are in [scripts/shots](../../scripts/shots/README.md).
The site's own images (site/img) come from the same iPhone and Mac run.

The listing pictures are the panels, made from those captures by
`node scripts/shots/panels/render.mjs`:

| App Store | Play |
|---|---|
| 01 No master password (locked home) | 01 No master password (the vault) |
| 02 Each device holds part of the key (setup) | 02 Hide your key in a picture |
| 03 Everything in one vault | 03 Look up a login while locked |
| 04 The password and its 2FA code, together | 04 The password and its 2FA code, together |
| 05 Get a 2FA code while locked | 05 Find reused and weak passwords |
| 06 Hide a spare key in a picture | 06 Files, locked up too |
| 07 Find reused and weak passwords | |
| 08 Files and cards, locked up too | |
