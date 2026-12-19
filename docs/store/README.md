# Store submission kit

Everything App Store Connect and Google Play Console ask for at the
v1.0.0 launch, and where each piece is. Copy is in
[store-listing.md](store-listing.md); legal text is in
[privacy-policy.md](privacy-policy.md) (live at vulti.org/privacy.html) and
[third-party-notices.md](third-party-notices.md).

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
| Review demo video (two-device unlock) | ❌ | Needed by both reviewers: no account exists to give them. Record on two real devices, upload unlisted, put the URL in the review notes |
| Version | ✏️ | v1.0.0 at launch (Apple MARKETING_VERSION and Android versionName are already 1.0) |

## Apple App Store (iPhone app only)

The iPhone app is iPhone-only (`TARGETED_DEVICE_FAMILY 1`), so no iPad
screenshots are needed. The Mac app has no sandbox and ships as a
notarized download, not on the Mac App Store.

| Item | Status | Where |
|---|---|---|
| App icon 1024 | ✅ | apple/Phone/Assets.xcassets/AppIcon.appiconset/icon-1024.png (in the build) |
| Screenshots 6.9" (1320 × 2868) | ✅ | assets/app-store/6.9/light (8, in listing order), dark the same. Plain captures from current main (45b6b2a9); App Store Connect scales them for smaller iPhones |
| Name, subtitle, promo text, description, keywords | ✏️ | store-listing.md |
| Category, age rating answers | ✏️ | store-listing.md |
| App Privacy answers | ✏️ | store-listing.md (draft "Data Not Collected") |
| Export compliance | ✏️ | store-listing.md; Info.plist has `ITSAppUsesNonExemptEncryption` true |
| App Review notes | ✏️ | store-listing.md (needs the video URL and the Mac download URL) |
| Bundle ID / team | ✅ | org.vulti.*, team 5BP27CHH4Y |

## Google Play (Android)

| Item | Status | Where |
|---|---|---|
| Package name | ✏️ | `com.vulti.app` (android/vault, versionName 1.0). Permanent after the first upload; Apple's ids are `org.vulti.*`, so confirm before uploading. (`com.vulti.devicetest` is the test module, android/app, never uploaded) |
| App icon 512 × 512 | ✅ | assets/play/icon-512.png (from the iOS 1024 icon) |
| Feature graphic 1024 × 500 | ✅ | assets/play/feature-graphic.png (headline is draft copy) |
| Phone screenshots (2–8, 9:16) | ✅ | assets/play/phone/light (6, 1080 × 1920, captioned; captions are draft copy), dark the same. Raw emulator captures in assets/play/raw (1080 × 2424: over Play's 2:1 limit, not for upload) |
| Title, short and full description | ✏️ | store-listing.md |
| Category, content rating (IARC) answers | ✏️ | store-listing.md |
| Data safety answers | ✏️ | store-listing.md |
| App access instructions | ✏️ | store-listing.md (same as Apple review notes) |
| Release AAB signed with an upload key, Play App Signing | ❌ | Owner to create the upload key and enrol |
| Developer account type | ✏️ | An organization account (Vulti Holdings) skips the 12-tester / 14-day closed test that new personal accounts need |

## Screenshots

All are of a demo vault (alex@morgan.example), never a real one; the
recipe and scripts are in [scripts/shots](../../scripts/shots/README.md).
The site's own images (site/img) come from the same iPhone and Mac run.

| App Store (6.9") | Play |
|---|---|
| 01 locked home (Get) | 01 a lookup while locked |
| 02 the vault | 02 the vault |
| 03 a login with its 2FA code | 03 a login with its 2FA code |
| 04 a 2FA code asked from another device | 04 the picture key |
| 05 setup: scan with your other device | 05 password health |
| 06 password health | 06 files |
| 07 files | |
| 08 a card | |
