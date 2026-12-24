# Bugs found by hand, and whether the harness would catch them

Built 2026-12-21 from the 40 Claude Code sessions in this project: your own messages only, bugs you reported. 259 bugs; 238 found on a real device.
Verdict is whether a test on main today would fail if the bug came back: **caught**, **partly** (the engine side is asserted, not what you saw), **missed**, or **n/a** (landing site, tailcat, build machine). Judged by reading the tests, not by running them.

| Layer | Bugs | Caught | Partly | Missed |
|---|---|---|---|---|
| view-ui | 56 | 0 | 12 | 44 |
| engine | 54 | 22 | 28 | 4 |
| visual-layout | 38 | 0 | 0 | 38 |
| platform-integration | 23 | 2 | 2 | 19 |
| multi-device-network | 19 | 2 | 10 | 7 |
| build-install-packaging | 18 | 0 | 3 | 15 |
| performance | 15 | 0 | 5 | 10 |
| copy-text | 12 | 0 | 0 | 12 |
| other | 7 | 0 | 1 | 6 |
| core | 4 | 1 | 2 | 1 |
| **all** | 246 | 27 | 63 | 156 |

Bugs you saw come back ("still", "again"): 29, of which caught today: 3.


## build-install-packaging

| Id | Date | Platform | Bug | Back again | Verdict | Why, or the test that would catch it |
|---|---|---|---|---|---|---|
| b4-40 | 2026-11-28 | mac | Logo in System Settings AutoFill row not updated |  | missed | Build check that autofill appex contains AppIcon.icns |
| b1-06 | 2026-11-28 | multiple | App icons still blue, not Vulti gold |  | missed | Script asserting icon asset colour across apple/android/desktop |
| b1-09 | 2026-11-28 | android | Android app keeps quitting at Unlock |  | missed | Build check that packed Rust lib exports every symbol the app calls |
| b5-08 | 2026-11-28 | android | Android app keeps quitting at Unlock |  | missed | Build check lib version matches bindings |
| b7-11 | 2026-11-28 | iphone | Passkey support and Vulti in 'Set up codes in' not showing on iPhone |  | missed | none |
| b7-02 | 2026-12-02 | other | Remote bots can't use Mac-local setup; needed GitHub release to install |  | missed | CI step installing vulti-agent from the release tarball on a clean machine |
| b1-32 | 2026-12-04 | iphone | Phones say 'not a vulti code' scanning Mac unlock code |  | missed | Version-skew check at install/pairing |
| b6-29 | 2026-12-04 | mac | Mac missing Get and Add after upgrade |  | missed | none |
| b6-30 | 2026-12-04 | multiple | Builds were made from a worktree instead of the main checkout |  | missed | Build script check |
| b3-27 | 2026-12-05 | android | Scan card/ID not visible on Android |  | missed | none |
| b3-28 | 2026-12-05 | android | Android says 'couldn't read id' on licence |  | missed | Install-time version check |
| b3-31 | 2026-12-06 | iphone | Entry3 error still appears after fix (twice) | yes | missed | none |
| b3-36 | 2026-12-11 | mac | Many Vulti results on the Mac |  | missed | Deploy script check for single app copy |
| b2-23 | 2026-12-17 | multiple | After org.vulti team switch Mac add stuck; shares invalid |  | missed | none (release checklist) |
| b2-24 | 2026-12-17 | iphone | iPhone stuck: 'not one of your devices' / 'already set up' |  | missed | none practical; install check |
| b4-05 | 2026-11-28 | android | Android app keeps quitting on Unlock |  | partly | Install check that the packed lib exports every FFI symbol Kotlin calls |
| b3-22 | 2026-12-02 | android | Southbank card not found by Get on Android, then 'not approved' |  | partly | Run LockedItemTests against the packed native lib |
| b6-20 | 2026-12-05 | android | Android could not connect to Mac on airplane Wi-Fi | yes | partly | Build check that every installed Android build contains libtailcat |

## copy-text

| Id | Date | Platform | Bug | Back again | Verdict | Why, or the test that would catch it |
|---|---|---|---|---|---|---|
| b4-02 | 2026-11-27 | multiple | 3-device setup flow is confusing: Mac jumped to the PIN step before the second phone scanned |  | missed | Flow-graph step wording check |
| b1-11 | 2026-11-28 | multiple | Edit on locked Get card seemed not editable |  | missed | UI test asserting locked edit button label and editable fields |
| b5-10 | 2026-11-28 | multiple | Locked Edit: user could only change password, thought Edit was broken |  | missed | UI test that locked card exposes Edit with username/notes |
| b4-10 | 2026-11-28 | multiple | Locked Edit button opens but user can't edit site/username; label misleading |  | missed | Copy check in flows |
| b1-12 | 2026-11-28 | mac | Notes not visible in main list detail view |  | missed | none practical; view snapshot |
| b5-11 | 2026-11-28 | mac | Notes not visible in main list detail view |  | missed | Screenshot check of detail view |
| b4-11 | 2026-11-28 | mac | Notes not visible in main list detail view |  | missed | Mac screenshot of detail view |
| b7-01 | 2026-12-02 | mac | Password Health agent instructions for Grok bot did not make sense (not a copyable prompt) |  | missed | Test that each agent prompt is a single string starting with install step |
| b5-28 | 2026-12-03 | multiple | Screens say 'QR key' mixing key/code wording |  | missed | Grep lint of strings for mixed wording |
| b8-03 | 2026-12-04 | multiple | One-device vault unlock offered the Code as the everyday way in instead of the Key |  | missed | Flow-graph check one-device unlock |
| b2-19 | 2026-12-06 | multiple | Unlocking shows raw error StaleShare; devices fail to unlock together |  | missed | Engine test: mixed-generation pieces give friendly error |
| b5-31 | 2026-12-07 | multiple | Restarting picture key on iPhone confused; no warning to compare keys |  | missed | Copy assertion on picture-key restart screen |
| b6-03 | 2026-11-28 | site | Landing page copy full of AI-sounding phrases |  | n/a | none |
| b6-04 | 2026-11-28 | site | Caption 'The Mac app, with sample logins' still sounds AI | yes | n/a | none |
| b6-06 | 2026-12-02 | site | Docs page text too wordy with AI ticks |  | n/a | n/a |
| b6-07 | 2026-12-03 | site | Site and docs described a migration that does not exist |  | n/a | none |
| b6-08 | 2026-12-03 | site | Site said the vault upgrades in one step although it is fully post-quantum |  | n/a | none |
| b6-10 | 2026-12-05 | site | Docs and site still mention plans, unshipped things and fixed caveats |  | n/a | n/a |

## core

| Id | Date | Platform | Bug | Back again | Verdict | Why, or the test that would catch it |
|---|---|---|---|---|---|---|
| b2-09 | 2026-12-02 | multiple | Searching 'harbour' does not find 'Harbour Farm' entry |  | missed | crates/vulti-core/tests/quick.rs: search 'harbour' finds 'Harbour Farm' |
| b4-42 | 2026-11-30 | multiple | Imported logins keep 'www.' so many are listed under W |  | partly | ListTest group letter for www host |
| b3-30 | 2026-12-06 | iphone | Add device fails: malformed, missing field entry3 |  | partly | Core test: load old-format decoy record and assert repair at unlock |
| b1-04 | 2026-11-28 | multiple | Name search 'kiln' does not find kiln.com |  | caught | quick.rs:find_matches_a_bare_site_name_across_domains; name slots written on save |

## engine

| Id | Date | Platform | Bug | Back again | Verdict | Why, or the test that would catch it |
|---|---|---|---|---|---|---|
| b3-01 | 2026-11-28 | mac | Mac locked home hides Get and Add |  | missed | Harness: after vault lookup marker is refreshed and locked home flags Get/Add |
| b1-05 | 2026-11-28 | multiple | Two southbank entries but Get shows only one result |  | missed | Engine test: add 2nd entry after quick build, locked Get returns both |
| b4-04 | 2026-11-28 | multiple | Two 'southbank' logins exist but Get shows only one |  | missed | ListTest/quick.rs: two logins for a site both returned after unlock rebuild |
| b1-34 | 2026-12-04 | multiple | Agent saves show 'Notes removed' and would wipe notes on Update; label edit still does |  | missed | AgentTest: agent save/label edit has no notes change in review diff |
| b1-03 | 2026-11-27 | multiple | 3-device setup has too many steps / matching numbers |  | partly | Assert in SetupTest that 3-device setup needs only two scans and no matching-number step |
| b5-03 | 2026-11-28 | multiple | Bare-name search (kiln) doesn't find kiln.com |  | partly | Test: store from old build lacks name index, find works after upgrade |
| b8-04 | 2026-11-28 | multiple | iPhone and Android could not start Add device, only the Mac could |  | partly | UI test: phone starts Add device |
| b5-17 | 2026-11-28 | android | Android edit caused notes to be removed |  | partly | Engine test: locked edit changing only notes persists |
| b2-05 | 2026-11-30 | multiple | Import into empty vault shows 'already in Vulti: 23' |  | partly | ImportTest: plan on empty existing yields zero duplicates |
| b6-26 | 2026-11-30 | multiple | Imported logins kept www. and sorted under W |  | partly | Engine test: list sort ignores www. |
| b5-25 | 2026-12-01 | android | Shared vault on Android: Get finds nothing after scanning share |  | partly | Android engine test: Get finds shared login after scan |
| b3-10 | 2026-12-01 | share | Share scanned on Android still shows nothing, same not-shared error | yes | partly | Android ShareTests: after share scan, shared logins listed |
| b3-12 | 2026-12-01 | multiple | Unsynced change visible on originating device only |  | partly | Cross-platform engine test: unsynced note visible on peers |
| b1-26 | 2026-12-02 | android | Searching google on Pixel finds nothing though vault has many google accounts |  | partly | Android engine test: stale quick store after sync then Get offers rebuild |
| b4-30 | 2026-12-02 | android | Searching 'google' on Pixel finds nothing though vault has many google accounts |  | partly | Android test that dirty store prompts update |
| b3-17 | 2026-12-02 | android | Android shows no recents under locked Get and crashes |  | partly | DeviceTests: locked Get lists Recent first (exists) plus soak test |
| b3-18 | 2026-12-02 | android | Search then re-search shows no recents after viewing | yes | partly | Android engine test: use after search appears in Recent on re-search |
| b3-19 | 2026-12-02 | android | Google search lacks recents; 2FA card does not say code ready on other device | yes | partly | Android engine test of persisted recents |
| b1-30 | 2026-12-03 | multiple | Update review says 'New password' for every edit |  | partly | Engine test: edit username only, Update leaves password unchanged, diff lists only username |
| b2-11 | 2026-12-04 | mac | Label sort list garbled with repeated groups |  | partly | ListTest asserting one section per label with recent reshuffle |
| b3-25 | 2026-12-04 | android | Android keeps asking to Update quick access with fingerprint | yes | partly | Android engine test: sync then Lock raises no new auth prompt without new sites |
| b7-04 | 2026-12-04 | other | Agent blocked: notes not shared, no per-save status, no version string, join aborts (pasted bot feedback) |  | partly | Agent test asserting notes shared and version string |
| b3-29 | 2026-12-05 | iphone | Scan misses date of birth (and expiry needed date picker) |  | partly | Pdf417Test: DBB parsed to birth on Android |
| b7-14 | 2026-12-05 | android | Tapping changes list on locked Pixel asks full QR unlock instead of quick unlock |  | partly | android/engine-test LockedInboxTests plus UI test of tap on changes line |
| b2-13 | 2026-12-05 | multiple | Synced-changes count on home has no list behind it |  | partly | Engine test: count>0 implies list rows on each platform |
| b7-17 | 2026-12-05 | iphone | iPhone shows old count, tap does nothing | yes | partly | Engine test: every shown count has non-empty list on iPhone |
| b7-20 | 2026-12-05 | android | Pixel kept showing pending changes already approved on Mac/iPhone until re-login |  | partly | Android engine test: approved-elsewhere change gone after unlock |
| b3-34 | 2026-12-06 | mac | Progress bar stuck at 0 during sync |  | partly | FetchTest: progress advances during download, not only at the end |
| b7-22 | 2026-12-06 | multiple | iPhone says 135 changes, Android 68; sync slow/unreliable |  | partly | Test: change before join not counted, change on two lines counted once |
| b7-05 | 2026-12-07 | sync | Agent share code only syncs with the one vault device it first joined |  | partly | ShareTest: member after share holds all vault device addresses |
| b2-26 | 2026-12-21 | mac | Mac build says 'not one of my devices' |  | partly | RefreshTest with device key replaced at locked-keychain launch |
| b2-27 | 2026-12-21 | multiple | Code red: no device unlocks any other |  | partly | Engine test: unavailable keychain at launch must not mint key |
| b4-03 | 2026-11-28 | multiple | Searching a bare name ('kiln') did not find 'kiln.com' |  | caught | apple/Harness/FillTest.swift: a typed bare name finds the site. |
| b4-41 | 2026-11-28 | iphone | Safari AutoFill failed to find banking.northbank.com.au |  | caught | FillTest.swift:15-31 asserts banking.northbank.com.au finds northbank.com.au, and bare name finds it |
| b6-25 | 2026-11-28 | iphone | Safari AutoFill did not find banking.northbank.com.au |  | caught | quick.rs find similar sites/bare name; FillTest.swift |
| b3-02 | 2026-11-28 | android | Android edit removed notes |  | caught | Fix added a notes test for the quick-store change check (quick-notes); engine tests cover notes on edit |
| b4-15 | 2026-11-29 | multiple | After deleting vault, devices should show only 'Add vault' on home but did not detect no vault |  | caught | apple/Harness/SetupTest.swift and VaultsTest assert no-vault state. |
| b4-43 | 2026-11-30 | android | Sharing Mac to Android needs 'Get shared logins' repeated multiple times |  | caught | android/engine-test/ShareTests.kt slow key: share asks again and each approval carries on. |
| b6-27 | 2026-11-30 | share | Sharing Mac to Android needs Get shared logins several times |  | caught | Android Harness.kt staleApprovals simulates lapsed approvals; share tests cover repeat Get continuing |
| b3-09 | 2026-12-01 | share | Shared vault on Android shows nothing on Get |  | caught | ShareTests.kt/ShareTest.swift/share.rs cover a member scanning a share and rescan |
| b5-26 | 2026-12-01 | android | Share scanned on Android shows nothing, and same code gives 'not shared' error | yes | caught | Share scan then Get with repeat scan covered in ShareTests.kt/ShareTest.swift |
| b2-07 | 2026-12-01 | mac | Dropped file not shown as unsynced |  | caught | LockedDropTest.swift / LockedDropTests.kt: dropped file listed as unsynced |
| b6-11 | 2026-12-01 | sync | Tailcat address was not in the QR code |  | caught | TailcatTests.kt: pair QR is qrWithTailcat with host's address; splitQr and readScan give it back |
| b3-14 | 2026-12-02 | share | Share to re-added Pixel errors 'this is your own vault' |  | caught | ShareTest.swift:536-546: a member with a new device key is kept and its new key recorded |
| b3-20 | 2026-12-02 | multiple | 2FA code not retried or acknowledged |  | caught | apple/Harness/AutoSyncTest.swift code piece unacked stays 1 until shown, resent. |
| b3-21 | 2026-12-02 | android | Recents not stored in the list | yes | caught | DeviceTests.kt asserts locked Get marks what was opened and rebuild keeps recent flag |
| b3-23 | 2026-12-03 | android | Bot edits to shared vault not shown as unsynced changes on Android |  | caught | LockedInboxTests.kt carry: locked phones show unsynced changes |
| b3-24 | 2026-12-03 | multiple | Recently edited entries do not show in Recents |  | caught | apple/Harness/RecordsTest.swift 'every change is a use: Recent lists it'. |
| b7-03 | 2026-12-04 | sync | Agent changed passwords on sites but user saw no changes in Vulti |  | caught | AgentTest.swift / AgentRotationTest.kt pending until commit |
| b7-18 | 2026-12-05 | multiple | 'Updates from your other devices' line with no details | yes | caught | LockedInboxTest.swift/LockedInboxTests.kt assert changes via a locked device yield a readable list |
| b3-32 | 2026-12-06 | iphone | New iPhone shows empty list while downloading vault |  | caught | apple/Harness/FetchTest.swift asserts progress steps have/total during vault download. |
| b3-33 | 2026-12-06 | multiple | Mac stuck on old key after failed key export (Android slept) |  | caught | EmergencyTest 'key change: previous share' covers export cut off and shares kept until ack; PrevShareTests.kt on Android |
| b1-41 | 2026-12-07 | multiple | Scanned card photo not saved from locked home |  | caught | apple/Harness/LockedDropTest.swift locked scan keeps photos (lockedAddItem with photos); android LockedItemTests. |
| b7-07 | 2026-12-17 | multiple | Settings On trial showed huge failed attempts counts (57) that were just nobody home |  | caught | IrohTest/IrohTests: counted failed or too slow split |

## multi-device-network

| Id | Date | Platform | Bug | Back again | Verdict | Why, or the test that would catch it |
|---|---|---|---|---|---|---|
| b5-04 | 2026-11-28 | multiple | Two southbank entries but Get shows only one |  | missed | Two-device Get test after locked device missed an unlock |
| b6-14 | 2026-12-02 | sync | Three-device setup failed with two on Wi-Fi and one on 5G |  | missed | Network-condition test of 3-device setup |
| b3-26 | 2026-12-04 | android | Android cannot find Mac |  | missed | Unit test of discovery fallback timeouts |
| b6-21 | 2026-12-06 | sync | Android could not find Mac when two Mac user accounts run Vulti | yes | missed | Device name format test |
| b2-21 | 2026-12-07 | sync | 2FA fix for member requests not seen |  | missed | LoginAsksTest for the specific failing member case |
| b5-33 | 2026-12-19 | iphone | Unlocked-but-unlinked iPhone didn't auto-open camera; locked Pixel didn't show |  | missed | Network-fault test of relay fallback |
| b5-35 | 2026-12-19 | multiple | Race: after unlock on Mac then Pixel, Pixel re-locked and opened camera | yes | missed | Multi-device UI test: unlock Mac then Pixel, Pixel stays unlocked and no camera |
| b3-06 | 2026-11-29 | multiple | iPhone kicked out of 2-device vault; 1500-item import not syncing |  | partly | TwoDeviceTest: import 1500 items on one device and assert the other receives all |
| b5-22 | 2026-11-29 | iphone | iPhone kicked out weirdly after 2-device setup; 1500 imported passwords not syncing |  | partly | TwoDeviceTest: import 1500 on one device syncs to the other |
| b3-13 | 2026-12-02 | sync | Reviewed-and-saved change did not sync to other devices |  | partly | LockedInboxTest: reviewed save propagates to all linked devices |
| b6-13 | 2026-12-02 | sync | Pixel on 5G could not connect to the Mac on Wi-Fi |  | partly | Tailcat test with share code address across networks |
| b6-16 | 2026-12-03 | sync | Android on 5G could not find Mac on AirPort Wi-Fi | yes | partly | TailcatTest with blocked direct path asserting relay connects in time |
| b2-10 | 2026-12-03 | sync | Bot's changes (passwords) made as shared member not synced |  | partly | Share test where a bot member joins and its saves reach owner devices |
| b1-31 | 2026-12-04 | mac | No details shown for Helper agent saves |  | partly | AgentTest assertion that an agent save shows site and username in owner review |
| b5-29 | 2026-12-04 | multiple | Finished picture not gossiped to all devices |  | partly | Engine test: picture reaches all peers |
| b7-06 | 2026-12-07 | sync | Member 2FA code request flow not reaching all devices as expected |  | partly | AutoSyncTest: locked phone gets code without second approval |
| b7-10 | 2026-12-19 | sync | Whole vault going across on sync; slow |  | partly | sync.rs: sync of two near-identical vaults transfers under a byte budget |
| b4-45 | 2026-12-01 | multiple | User doubts unsynced-changes inbox works across apps |  | caught | InteropTest.swift and android/engine-test/InteropTest.kt cover unsynced inbox across apps both ways |
| b7-19 | 2026-12-05 | sync | GET on a locked device doesn't show in recents on other devices |  | caught | AutoSyncTest.swift: recent opened locked reaches peer |

## other

| Id | Date | Platform | Bug | Back again | Verdict | Why, or the test that would catch it |
|---|---|---|---|---|---|---|
| b3-15 | 2026-12-02 | other | Docs claim app-enforced one-site-per-approval, user expected hardware |  | missed | none |
| b4-36 | 2026-12-02 | extension-chrome | Brave extension popup fails when tapping a login (stale background script) |  | missed | extension.mjs: newer popup version triggers background reload |
| b7-13 | 2026-12-02 | extension-chrome | Save 2FA code in extension didn't save like an edit |  | missed | sites.mjs: Save 2FA code with several logins shows picker and saves onto chosen one |
| b6-18 | 2026-12-04 | android | Android app keeps crashing |  | missed | none |
| b1-35 | 2026-12-04 | mac | Two logins created where one expected |  | missed | Needs repro first; then a dedupe test in OneDeviceTest |
| b7-29 | 2026-12-19 | extension-chrome | Edit of site failed again: rest saved but site stayed 'github' | yes | missed | extension.mjs: edit with new site sends site in native message |
| b1-43 | 2026-12-17 | multiple | Two entries after adding login in Brave while locked then 2FA then unlock | yes | partly | extension.mjs scenario: add login while locked, add 2FA, unlock; assert one entry |
| b6-01 | 2026-11-28 | site | Landing page copy was out of date or wrong |  | n/a | none |
| b6-02 | 2026-11-28 | site | Screenshots shown bare, not inside a device frame |  | n/a | n/a |
| b6-05 | 2026-11-29 | site | Page margins off and iPhone frame in header has black letterboxing |  | n/a | none |
| b6-09 | 2026-12-04 | site | Hero grid lines did not line up with the page fold line |  | n/a | none |
| b5-30 | 2026-12-05 | other | Claude merged to GitHub main, not local main |  | n/a | none |
| b2-12 | 2026-12-05 | other | Claude deleted another agent's worktree without asking |  | n/a | n/a |

## performance

| Id | Date | Platform | Bug | Back again | Verdict | Why, or the test that would catch it |
|---|---|---|---|---|---|---|
| b2-04 | 2026-11-29 | multiple | Unlocking big vault still slow and nothing synced to iPhone | yes | missed | Engine test counting key ops on unlock of 3000-site vault |
| b1-19 | 2026-11-30 | mac | Warm unlock slow to load list, no spinner, janky scroll |  | missed | Timed warm-unlock + scroll test in UI harness on a large vault |
| b4-21 | 2026-11-30 | mac | Mac warm unlock slow to load list with no spinner; scrolling janky |  | missed | Timed unlock+list render on large vault |
| b3-11 | 2026-12-01 | multiple | Locked Get is slow with no spinner |  | missed | Timed locked Get / UI test for spinner |
| b5-27 | 2026-12-01 | multiple | Get takes a long time with no feedback |  | missed | Get timing test and spinner UI test |
| b6-15 | 2026-12-02 | sync | Device pairing and unlock slow |  | missed | Engine test with slow local path asserting tailcat dial starts in parallel and unlock within N s |
| b6-17 | 2026-12-04 | android | Android pairing with the Mac much slower than iOS |  | missed | Timed Android pair/save test |
| b8-01 | 2026-12-06 | android | Android UI lags and locking a vault takes a long time |  | missed | Android engine test timing Lock with a big vault |
| b8-02 | 2026-12-06 | sync | Android syncing 30 changes from iPhone over direct Wi-Fi took about 2 minutes |  | missed | Timed iPhone-to-Android sync of 30 changes over loopback with a deadline |
| b1-44 | 2026-12-19 | multiple | Retire review list slow |  | missed | Timed retire-review test on big vault |
| b2-03 | 2026-11-29 | multiple | Importing 1502 passwords makes the app slow |  | partly | Harness import 1500 logins asserting rebuild count/time |
| b6-28 | 2026-12-01 | mac | Search slow in a large vault |  | partly | Timed search on large vault asserting <=50 rows and time |
| b4-44 | 2026-12-01 | mac | Search is slow in a large vault |  | partly | LongListTest on large vault through the Mac search model |
| b6-19 | 2026-12-04 | android | Android unlock to seeing the list takes far longer than reported |  | partly | Android engine test timing unlock-to-list on 3000 logins |
| b5-34 | 2026-12-19 | multiple | Picture key sync very slow |  | partly | Test that picture key payload sent to other devices is JPEG under N KB |
| b8-05 | 2026-12-11 | multiple | Drop file transfer extremely slow after Get |  | n/a | none |

## platform-integration

| Id | Date | Platform | Bug | Back again | Verdict | Why, or the test that would catch it |
|---|---|---|---|---|---|---|
| b5-01 | 2026-11-27 | android | Android pairing failed silently when phone was on mobile data not Wi-Fi |  | missed | Android test of failure reason without LAN |
| b1-01 | 2026-11-27 | android | Android fails 3-device setup silently when not on same Wi-Fi |  | missed | Android UI/engine test asserting a setup-failure reason is surfaced when no LAN route |
| b4-39 | 2026-11-28 | mac | Passwords 'Export to app' does nothing |  | missed | none |
| b6-23 | 2026-11-28 | mac | Passwords app Export to app does nothing |  | missed | Manual device check for Passwords Export to app |
| b6-24 | 2026-11-28 | mac | App logo in Settings AutoFill row not updated |  | missed | Packaging check that AutoFill extension has its own icon asset |
| b5-20 | 2026-11-29 | android | Vulti not offered in Android share sheet for website link from Vanadium |  | missed | Manifest lint test |
| b3-03 | 2026-11-29 | iphone | Scanning an emergency key on iPhone does nothing |  | missed | UI test feeding picture key to scan screen |
| b1-18 | 2026-11-30 | mac | Home page says 'software key' |  | missed | Device-only manual check that home shows hardware key |
| b4-20 | 2026-11-30 | multiple | Home page says 'software key' |  | missed | Device-only manual check of hardware key label |
| b1-27 | 2026-12-02 | mac | Mac camera did not scan iPhone unlock code |  | missed | Render the unlock code image and decode with the Mac Vision scanner at camera resolution |
| b4-32 | 2026-12-02 | mac | Mac camera did not scan an iPhone unlock code |  | missed | Decode test of rendered QR (square modules) at camera resolution via Vision in harness |
| b7-12 | 2026-12-02 | iphone | iPhone not showing 2FA code shortcut after GET of login in extension |  | missed | extension.mjs worker test of code-ready state |
| b3-35 | 2026-12-06 | android | Android quit halfway during sync (screen sleep) |  | missed | Instrumented test holding screen during sync |
| b7-23 | 2026-12-17 | extension-safari | Multiple stray Vulti Safari extensions registered (blank icon, unticked) |  | missed | none |
| b2-25 | 2026-12-19 | iphone | 2FA AutoFill sheet blank with only Cancel | yes | missed | Manual device check; AutoFill provider unit test that code identities are returned |
| b7-30 | 2026-12-20 | extension-safari | Safari extension frozen | yes | missed | Scripted Safari run loading the built extension |
| b7-31 | 2026-12-20 | extension-safari | Safari autofill logs in with passkey account instead of showing list |  | missed | none |
| b1-45 | 2026-12-21 | multiple | Link should go straight to settings |  | missed | Manual/UI test of link target |
| b2-28 | 2026-12-21 | mac | Mac does not show Open Camera Settings button |  | missed | Mac UI test of denied-camera state |
| b7-26 | 2026-12-19 | extension-chrome | + icon disappeared after page refresh and 'Nothing to save' on Save |  | partly | extension.mjs: reload while captured login waiting, Save one press |
| b7-32 | 2026-12-20 | iphone | iPhone Safari 2FA: approved on Mac but no Send option and code not auto-filled | yes | partly | iPhone Safari UI test of Send/Deny |
| b7-24 | 2026-12-17 | extension-chrome | Generate on sign-up in Brave didn't fill password and confirm fields |  | caught | flows/drivers/sites.mjs Generate: new password in New and Confirm. |
| b7-28 | 2026-12-19 | extension-chrome | Cannot edit a login's domain in extension Edit |  | caught | desktop BrowserBridgeTest bridge tests for site change on edit. |

## view-ui

| Id | Date | Platform | Bug | Back again | Verdict | Why, or the test that would catch it |
|---|---|---|---|---|---|---|
| b4-01 | 2026-11-27 | android | Android failed to show the sync code during 3-device setup, with no explanation |  | missed | Android UI test: not-on-Wi-Fi hint shown when code fetch fails offline |
| b4-38 | 2026-11-28 | mac | Import Passwords menu item does nothing |  | missed | UI test that Import opens picker |
| b6-22 | 2026-11-28 | mac | Import Passwords on Mac does nothing |  | missed | Mac UI test of Import menu |
| b2-01 | 2026-11-28 | multiple | Sharing tab missing help, show-code shortcut, status and red share pill |  | missed | UI test/screenshot parity that Sharing tab has help, show-code, status, pill |
| b5-18 | 2026-11-29 | iphone | Scanning an emergency key picture does nothing on iPhone |  | missed | UI test that scan page shows Choose image hint |
| b3-04 | 2026-11-29 | mac | Mac scan page has no file/photo upload or drag and drop |  | missed | Mac UI test of drop on Scan page |
| b5-19 | 2026-11-29 | mac | Mac scan page has no file/photo upload or drag and drop |  | missed | Mac UI test of scan page drop target |
| b5-21 | 2026-11-29 | iphone | No unsynced count on home after offline edit |  | missed | iPhone UI test of home unsynced count |
| b4-16 | 2026-11-29 | android | No obvious way to leave a shared vault on Android |  | missed | Compose UI test that Leave shared vault is reachable from Get results |
| b4-17 | 2026-11-29 | multiple | Delete vault form field should be a modal |  | missed | UI test that delete vault asks in a modal |
| b3-07 | 2026-11-30 | iphone | 2-device key screen: differing image, redundant buttons, wrong return page |  | missed | Flow-graph check of two-device key screen |
| b5-23 | 2026-11-30 | iphone | After checking key on iPhone it went to home instead of unlocked list (plus different image, Not now, View key) |  | missed | UI flow test: key check leads to unlocked list |
| b1-20 | 2026-11-30 | mac | 'Not linked' shown when opened with emergency key |  | missed | Screenshot test of unlocked list with emergency key |
| b4-22 | 2026-11-30 | mac | 'Opened with your emergency key' placed wrong; two switch rows cluttered |  | missed | Screenshot test of unlocked list with emergency key |
| b4-23 | 2026-11-30 | mac | 'Not linked' shown when opened with emergency key |  | missed | Mac UI test of status text with emergency-key open |
| b1-22 | 2026-11-30 | multiple | 'Needs one of your other devices' / (?) not hidden after Got it |  | missed | UI test: tap Got it, assert hint gone |
| b4-25 | 2026-11-30 | multiple | 'Needs one of your other devices' stays after Got it |  | missed | UI test dismissing the hint hides it |
| b5-24 | 2026-12-01 | android | Android shared-vault home shows both Add Vault and Unlock |  | missed | Unit test of home button predicate |
| b3-08 | 2026-12-01 | android | Android shared-vault home shows both Add Vault and Unlock |  | missed | Android UI/pure-function test of home buttons per vault state |
| b1-24 | 2026-12-01 | multiple | After creating vault it goes back to home instead of list |  | missed | Flow-graph assertion that setup ends on vault list |
| b4-27 | 2026-12-01 | multiple | After creating a vault, app goes back home instead of to list view |  | missed | UI flow test: setup ends on list view |
| b4-46 | 2026-12-01 | multiple | Drag and drop of a file skips the Add form for name/details |  | missed | UI test for drop form |
| b2-06 | 2026-12-01 | multiple | Unsynced changes line not visible on home screen |  | missed | UI test that unsynced line shows exactly when changes exist |
| b4-33 | 2026-12-02 | android | Got it on help sheet does not always dismiss; Android sheet stuck | yes | missed | Compose UI test: Got it closes sheet |
| b1-28 | 2026-12-02 | android | Android home shows Scan, Unlock, Add vault nonsensically |  | missed | Compose/unit test of home button predicate |
| b4-35 | 2026-12-02 | android | Home screen buttons Scan, Unlock, Add vault make no sense |  | missed | Pure-function test of home buttons per state |
| b3-16 | 2026-12-02 | multiple | Unacceptable feature gaps between platforms (e.g. rename) |  | missed | Parity check that each platform exposes rename |
| b1-29 | 2026-12-02 | android | Wi-Fi added on iPhone/Mac not shown as change on locked Android |  | missed | Android UI test: locked home shows N changes note after remote edit |
| b2-08 | 2026-12-02 | multiple | Get shows no Wi-Fi code/Join and no icons in result list |  | missed | UI test of Get row for a Wi-Fi item showing Show QR/Join |
| b1-33 | 2026-12-04 | mac | Dragging picture key gives picture.png.png |  | missed | Unit test of export filename helper |
| b1-37 | 2026-12-04 | multiple | Buttons give no tap feedback |  | missed | Screenshot/UI test of pressed state |
| b7-15 | 2026-12-05 | iphone | iPhone tap on changes line still tries full QR unlock | yes | missed | UI test of changes-line tap |
| b7-16 | 2026-12-05 | multiple | Interstitial screen on changes tap was unwanted; wants quick unlock to see all changes | yes | missed | UI flow test of locked inbox tap |
| b2-15 | 2026-12-06 | mac | Mac does not show file previews |  | missed | Mac UI test that file detail renders preview |
| b2-16 | 2026-12-06 | mac | Still no preview on Mac | yes | missed | Mac UI test: file preview renders |
| b2-18 | 2026-12-06 | multiple | Clicking the Updates line does not open the list |  | missed | UI test tapping the updates line opens the list |
| b1-40 | 2026-12-06 | multiple | After add device it exits to home instead of unlocked vault | yes | missed | Flow-graph check of add-device end state |
| b2-20 | 2026-12-06 | multiple | After generating emergency key device went back to lock |  | missed | UI test of export completion state |
| b8-06 | 2026-12-17 | multiple | Inbox lost after drop removal; it does not show what arrived, what is unsaved, or connection status |  | missed | UI test of inbox tray showing arrivals, unsaved and link status |
| b7-08 | 2026-12-17 | multiple | Inbox gave no reason why Pixel was not connected |  | missed | Engine test of connection reason strings |
| b7-09 | 2026-12-17 | multiple | Inbox screen did not refresh when a connection happened |  | missed | UI test: inbox list updates on connection event |
| b7-25 | 2026-12-19 | iphone | Safari iPhone extension wouldn't let user edit the domain it was GET for |  | missed | UI test for share sheet Site row edit then Get again |
| b3-37 | 2026-12-19 | iphone | Vault locks to open camera |  | missed | iPhone lifecycle test: present camera sheet keeps session unlocked |
| b7-27 | 2026-12-19 | extension-chrome | Edit button not visible on searched login in popup |  | missed | Extension Chromium popup test for Edit |
| b1-02 | 2026-11-27 | multiple | Setup flow confusing: Mac jumped to the PIN code before second phone scanned |  | partly | UI test of setup screens asserting step text and that Mac waits on second scan |
| b5-02 | 2026-11-27 | multiple | 3-device setup flow confusing: Mac jumped to pin step before second phone scanned |  | partly | UI test of setup steps |
| b5-16 | 2026-11-28 | mac | Latest Mac build doesn't show Get or Add |  | partly | UI test locked home shows Get/Add |
| b3-05 | 2026-11-29 | iphone | No unsynced count on home after offline edit |  | partly | UI test that home shows unsynced label when count>0 |
| b1-16 | 2026-11-29 | multiple | After deleting vault, home should show only Add vault; leave-shared on Android unclear; delete-vault field not a modal |  | partly | Compose UI test for delete-vault modal and Android leave option |
| b1-17 | 2026-11-29 | multiple | 2-device add vault shows 3-node picture; iPhone exits flow before emergency key |  | partly | UI flow test: 2-device setup shows two dots and emergency key on both devices |
| b4-19 | 2026-11-29 | iphone | iPhone exited the flow right after vault creation; only Mac showed emergency key |  | partly | iPhone UI flow test of setup ending on emergency key |
| b6-12 | 2026-12-01 | mac | Mac showed no vault after unlock for a long time, with no spinner |  | partly | UI test: Syncing row shown right after unlock |
| b2-14 | 2026-12-06 | multiple | Decoy tab showed no retired logins with 'use retired as decoy' on |  | partly | Per-platform decoy test: retired login present in decoy list when setting on |
| b7-21 | 2026-12-06 | multiple | Regression: clicking 'Updates from your other devices' did nothing again | yes | partly | UI test: tapping Updates opens a non-empty list |
| b2-22 | 2026-12-17 | multiple | Step count mismatch: Pixel 'step 2 of 2', Mac 'step 2 of 3' |  | partly | Cross-platform check that join step totals match on the emergency-key path |
| b5-32 | 2026-12-19 | multiple | Done button shown before key received on device |  | partly | UI test that Done waits for all devices |

## visual-layout

| Id | Date | Platform | Bug | Back again | Verdict | Why, or the test that would catch it |
|---|---|---|---|---|---|---|
| b5-14 | 2026-11-28 | multiple | Buttons inconsistent width across apps |  | missed | Screenshot parity with width metric |
| b5-05 | 2026-11-28 | multiple | Icons on all apps still blue, not Vulti gold |  | missed | Asset colour check |
| b1-07 | 2026-11-28 | mac | Get result card layout ugly vs Android |  | missed | Screenshot parity of Get result card on Mac/iPhone vs Android |
| b4-07 | 2026-11-28 | multiple | App icons on all apps still blue, not Vulti gold | yes | missed | Asset hash/colour check on icon files |
| b5-06 | 2026-11-28 | mac | Get result card on Mac/iPhone looked messy |  | missed | Screenshot parity of Get result card |
| b4-08 | 2026-11-28 | mac | Get result card on Mac/iPhone looks bad compared with Android |  | missed | Screenshot parity of Get result card |
| b1-08 | 2026-11-28 | multiple | Unlocked vault list has no side margins |  | missed | Screenshot parity/ScreenshotTest margin check per platform |
| b5-07 | 2026-11-28 | mac | Unlocked vault list has no side margins |  | missed | Mac screenshot parity |
| b4-09 | 2026-11-28 | android | Unlocked vault list has no side margins |  | missed | Android screenshot parity of unlocked list |
| b1-10 | 2026-11-28 | mac | Bad margins on Mac unlock vault screen |  | missed | Mac screenshot parity test with margin metric on unlock screen |
| b4-06 | 2026-11-28 | mac | Mac unlock/vault name screen has bad margins |  | missed | Screenshot parity/layout test |
| b5-09 | 2026-11-28 | mac | Bad margins on Mac unlock vault screen |  | missed | Mac screenshot check |
| b1-13 | 2026-11-28 | mac | Review new edits screen has no margins |  | missed | Mac screenshot parity/margin check of review screen |
| b5-12 | 2026-11-28 | mac | Review new edits screen has no margins |  | missed | Screenshot parity/layout test |
| b4-12 | 2026-11-28 | mac | Review new edits screen on Mac has no margins |  | missed | Mac screenshot margin check |
| b1-14 | 2026-11-28 | multiple | Screen needs better margins |  | missed | Screenshot parity check in flows/parity.py |
| b5-13 | 2026-11-28 | multiple | Screen needing better margins |  | missed | Screenshot parity |
| b4-13 | 2026-11-28 | multiple | Screen needs cleanup: margins off | yes | missed | Screenshot parity of that screen |
| b2-02 | 2026-11-28 | multiple | 'shared with me' pill not right-justified |  | missed | Screenshot parity of shared-with-me row |
| b1-15 | 2026-11-29 | iphone | Emergency key page bad margins for device size |  | missed | iPhone screenshot at small device size of key screens |
| b4-14 | 2026-11-29 | iphone | Emergency key page on iPhone has bad margins for device size | yes | missed | Screenshot parity/layout test |
| b5-15 | 2026-11-29 | iphone | Emergency key page bad margins for device size |  | missed | iPhone small-device screenshot |
| b4-18 | 2026-11-29 | multiple | Two-device add vault shows 3-node picture instead of 2 |  | missed | Screenshot parity/layout test |
| b1-21 | 2026-11-30 | mac | Lattice background wrong and not edge to edge |  | missed | Screenshot parity of Mac home grid |
| b4-24 | 2026-11-30 | mac | Grid lattice drawn as lines, not edge to edge, too strong and small | yes | missed | Mac screenshot of home asserting grid spans full width |
| b4-26 | 2026-12-01 | multiple | List of accounts under one domain has bad styling |  | missed | Screenshot parity/layout test |
| b1-23 | 2026-12-01 | multiple | List of accounts under one domain badly styled |  | missed | Screenshot parity of site accounts page |
| b4-28 | 2026-12-01 | multiple | (+) button on grid background looks weird / not same size as Get |  | missed | Screenshot parity of home button sizes |
| b1-25 | 2026-12-01 | android | Buttons jump around when switching Passwords/Files |  | missed | Android screenshot test comparing toggle position in both modes |
| b4-29 | 2026-12-01 | android | Buttons jump around when switching Passwords/Files |  | missed | Android screenshot test toggling Passwords/Files comparing positions |
| b4-31 | 2026-12-02 | multiple | Unsynced/Synced labels in inconsistent positions |  | missed | Screenshot parity of home |
| b4-34 | 2026-12-02 | android | Android home subtitle shifts and Leave wrongly inside info panel |  | missed | Screenshot parity/layout test |
| b4-37 | 2026-12-02 | extension-chrome | Shortcut label spacing/margins in extension popup poor |  | missed | Screenshot of extension popup in Chromium driver |
| b1-36 | 2026-12-04 | multiple | 2FA code panel on other device cramped |  | missed | Screenshot parity |
| b1-38 | 2026-12-05 | extension-chrome | Extension search/password field styling poor |  | missed | Extension popup screenshot compare in sites.mjs |
| b1-39 | 2026-12-06 | multiple | Inbox line grey and jumps with unsynced line |  | missed | Screenshot test of home with and without unsynced line |
| b2-17 | 2026-12-06 | multiple | Updates line not styled gold |  | missed | Screenshot parity of home updates line colour |
| b1-42 | 2026-12-17 | mac | Safari and apps link not gold so unclear clickable |  | missed | Mac screenshot test of Settings link colour |
