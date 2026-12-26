# Vulti for Mac and iPhone

One SwiftUI codebase for the Mac app (macOS 14+) and the iPhone app
(iOS 17+). Both are full Vulti devices: either can host or join setup, an
unlock and Add device (docs/APP-PROTOCOL.md, protocol v3). The screens are
docs/APP-UI.md; the design is docs/SPEC.md.

## Targets

| Target | Platform | Bundle id | What |
|---|---|---|---|
| `Vulti` | macOS 14+ | `org.vulti.app` | The Mac app. Bundles `vulti-native-host` and `VultiMacAutoFill`. |
| `VultiNativeHost` | macOS tool | `org.vulti.native-host` | The browser native-messaging helper, in `Vulti.app/Contents/MacOS`. |
| `VultiMCP` | macOS tool | `org.vulti.mcp` | `vulti-mcp`, the MCP server for AI agents (password rotation, docs/SPEC.md 6.22), in `Vulti.app/Contents/MacOS`: relays stdio JSON-RPC to the app. |
| `VultiMacAutoFill` | macOS 14+ | `org.vulti.app.autofill` | AutoFill credential provider for Safari and apps: passwords, passkeys, one-time codes; also Passwords > Export to app (macOS 26+). |
| `VultiPhone` | iOS 17+ | `org.vulti.app` | The iPhone app. Embeds `VultiAutoFill` and `VultiShare`. |
| `VultiAutoFill` | iOS 17+ | `org.vulti.app.autofill` | AutoFill credential provider: passwords, passkeys, one-time codes (password Save on iOS 26.2+). |
| `VultiShare` | iOS 17+ | `org.vulti.app.share` | The share sheet's Vulti action for one web address: Get, or New login. |
| `VultiWatch` | watchOS 10+ | `org.vulti.app.watch` | The watch app, embedded in `VultiPhone`: a co-signer for the iPhone's vault, never a vault (docs/SPEC.md 6.35). `../scripts/build-ios.sh` builds the core for Series 9, Ultra 2, SE 3 and later (arm64) and, with `rust-src` installed, for older watches too (arm64_32). |
| `VultiHarness` | macOS tool | `org.vulti.harness` | Loopback test of every engine. |

The Rust core is linked from `../bindings/ios/VultiFFI.xcframework`, and
`../bindings/swift/vulti_ffi.swift` is compiled in place. Rebuild both
together whenever the core changes (`sh ../scripts/build-ios.sh` after
`../scripts/build-bindings.sh`); a mismatch crashes at startup with a
UniFFI checksum error.

tailcat (docs/APP-PROTOCOL.md "Over tailcat") is linked into `Vulti`,
`VultiPhone` and `VultiHarness` from `../bindings/ios/CTailcat.xcframework`
(`sh ../scripts/build-tailcat.sh apple`), by library and include paths per
SDK in `project.yml` rather than as a framework dependency: both
xcframeworks ship a `module.modulemap`, and Xcode would copy the two to the
same place. The extensions build without it (`canImport(CTailcat)`), as an
app without the library: no address, everything over the local network.

iroh, on trial beside tailcat (docs/APP-PROTOCOL.md "Over iroh"), is linked
into the same three the same way, from `../bindings/ios/CVultiNet`
(`sh ../scripts/build-vulti-net.sh apple`): a static library per SDK with
its header and module map (`canImport(CVultiNet)`).

## Layout

- `Shared/Core/`: the engines, with no UI (also built into the harness and
  the extensions): framing and the secure channel, Bonjour hosting and
  browsing, Tailscale addresses, tailcat (`Tailcat.swift`: the C API's
  wrapper, the device's node, dials); setup, unlock and the live link (with file
  blobs), rename, Add device and the emergency key in every role;
  automatic sync and the daily reminder; the blind vault slots, the main
  vault's files and the blob store; the quick tier and the Get rate limit;
  sharing (phones and other accounts on the Mac); password health and the
  breach check; backup, CSV export and import, credential exchange; photo
  cleaning; the browser bridge for the native-messaging helper; the
  agent's password rotation and its MCP server (`AgentRotation.swift`,
  `AgentMCP.swift`); the SSH agent, its keys and its socket
  (`SshAgent.swift`) and the asks between two devices that sign together
  (`SshAsks.swift`; docs/SPEC.md 6.31). `VultiHarness --ssh` runs that
  section alone, against the real `ssh-add`, `ssh-keygen` and `sshd`.
- `Shared/UI/`: the app model and every view, shared by Mac and iPhone,
  including the (?) help sheets drawn in code.
- `Shared/Extension/`: what the iPhone's AutoFill and share extensions share
  (the App Group files and the quick key, the Get list, the locked Add
  form).
- `Mac/`, `Phone/`: app entry points and platform glue, each with its QR
  scanner (the Mac's uses its camera with Vision). The Mac app also locks
  when the screen locks, the Mac sleeps or another account is switched to.
- `Watch/`: the watch app's screen and state. It compiles only the files of
  `Shared/Core` listed in `project.yml` (the co-signer's side, the session,
  the identity). `PhoneWatch/`: WatchConnectivity and the radios of the
  nearby check, in both the iPhone app and the watch app.
- `AutoFill/`, `MacAutoFill/`, `ShareAction/`, `NativeHost/`, `MCP/`: the
  extensions and the helpers.
- `Harness/`: the loopback tests, one file per feature; `main.swift` runs
  them in order and `Support.swift` holds the shared setup.

## Agent MCP

`vulti-mcp` lets an AI agent change passwords for logins the user picks
(docs/SPEC.md 6.22). It is a local (stdio) MCP server, so it works with
any agent tool that runs those, whatever model is behind it: Claude Code,
Codex, Cursor, Cline, Cherry Studio and others, with Claude, GPT, Grok,
Kimi, DeepSeek or other models. Chat websites cannot run it. Register it:

```sh
claude mcp add --scope user vulti -- /Applications/Vulti.app/Contents/MacOS/vulti-mcp   # Claude Code
```

```toml
# Codex: ~/.codex/config.toml
[mcp_servers.vulti]
command = "/Applications/Vulti.app/Contents/MacOS/vulti-mcp"
```

```json
{ "mcpServers": { "vulti": { "command": "/Applications/Vulti.app/Contents/MacOS/vulti-mcp" } } }
```

The last one is also what Grok bot takes, as a local (stdio) MCP server on
the Mac. A bot on its own server cannot use `vulti-mcp`; it joins as a
sharing member instead (docs/REMOTE-AGENT.md).

The last form is what most other tools take. The Mac's Password health
page shows all three with this copy's own path.

The agent needs a Chrome with the Vulti extension in it: Claude in Chrome,
or a browser MCP server that attaches to the user's Chrome (a fresh
browser profile has no extension). The vault must be unlocked;
the agent's first call shows the access sheet (docs/APP-UI.md "Agent
access"). The app serves `agent.sock` in its Application Support directory
to that helper only; Debug builds of the helper read `VULTI_AGENT_SOCKET`.

## Build

```sh
cd apple
cp Local.xcconfig.example Local.xcconfig   # once: set your Apple team id (the file is not in git)
xcodegen generate     # from project.yml
xcodebuild -project Vulti.xcodeproj -scheme Vulti -configuration Debug -derivedDataPath build -allowProvisioningUpdates build
xcodebuild -project Vulti.xcodeproj -scheme VultiHarness -configuration Debug -derivedDataPath build -allowProvisioningUpdates build
xcodebuild -project Vulti.xcodeproj -scheme VultiPhone -destination 'id=<iPhone udid>' -configuration Debug -derivedDataPath build -allowProvisioningUpdates build
# no iPhone attached: compile for the Simulator (the xcframework's simulator slice is arm64 only)
# signed ad hoc: with signing off the Keychain refuses writes (-34018) and no vault can be created
xcodebuild -project Vulti.xcodeproj -scheme VultiPhone -destination 'generic/platform=iOS Simulator' -configuration Debug -derivedDataPath build CODE_SIGN_IDENTITY=- ARCHS=arm64 build
```

`VultiMacAutoFill` needs a Mac provisioning profile. The first time, build
the Vulti scheme once from inside Xcode (signed in under Settings > Apple
Accounts): that creates and caches the profile, which `xcodebuild
-allowProvisioningUpdates` then uses. If Xcode's own build copy registers
its extension instead of `build/…/Vulti.app`, re-register ours:
`pluginkit -a apple/build/Build/Products/Debug/Vulti.app/Contents/PlugIns/VultiMacAutoFill.appex`.

## Release

The version and build number of every target come from `MARKETING_VERSION`
and `CURRENT_PROJECT_VERSION` in `project.yml`; raise the build number for
every upload, then `xcodegen generate`.

- **iPhone**: archive the `VultiPhone` scheme and upload it to App Store
  Connect. The app and both extensions carry `Privacy/PrivacyInfo.xcprivacy`
  (required-reason APIs; nothing collected).
- **Mac**: not the Mac App Store. The app is not sandboxed: it writes the
  browsers' native-messaging manifests, its helper is started by the browser,
  and it shares logins between Mac accounts through `/Users/Shared/Vulti`.
  Archive the `Vulti` scheme, export with Developer ID, then notarize and
  staple (`xcrun notarytool submit`, `xcrun stapler staple`). The Release
  build is universal (Apple silicon and Intel).

## Test

```sh
build/Build/Products/Debug/VultiHarness                       # most engines over loopback; -v for a frame log
sh ../scripts/test-apple.sh build/Build/Products/Debug/VultiHarness   # every test, one section after another
build/Build/Products/Debug/VultiHarness --helper "$PWD/build/Build/Products/Debug/Vulti.app/Contents/MacOS/vulti-native-host"
build/Build/Products/Debug/VultiHarness --agent --mcp-helper "$PWD/build/Build/Products/Debug/Vulti.app/Contents/MacOS/vulti-mcp"   # agent rotation, through the real helper
build/Build/Products/Debug/VultiHarness --probe               # list hosts advertising on this network
build/Build/Products/Debug/VultiHarness --tailcat             # tailcat alone: two devices over the real relay (needs the internet)
../scripts/interop-inbox.sh                                   # the inbox with the Kotlin engine in another process (--interop <dir>)
```

`--cosigner` and `--watch` run co-signers alone: the watch's and the phone's
engines over a link in memory, with made-up radios.

`--two-device`, `--long-list`, `--list`, `--import`, `--share`, `--auto`,
`--locked-drop`, `--files`, `--agent` and `--tailcat` run those sections alone. The full run ends
with the tailcat tests, so it needs the internet.

Run it with the Mac's screen unlocked: a locked screen makes the quick
store unreadable and the first Get fails. The harness drives the real
engines with software keys: setup (two and
three devices), unlock, the link and files, Add device, the decoy vault,
several vaults on a device, the quick tier and AutoFill hand-off, sharing
(phones over loopback, Mac accounts through a temporary shared folder with
simulated owners), automatic sync, the emergency key, items, password
health and history, photo metadata stripping, backup, import and the CSV,
activity, tailcat (setup, unlock and automatic sync with no local host at
all, the address in the QR and the addresses kept), and (with `--helper`)
the browser relay against the built helper.

## Platform notes

**Browsers (Mac).** Load `../extension` unpacked in Chrome (its manifest
`key` fixes the id `lpoabbcehnneneflmhfkmfahdhieedgm`), or the Firefox
build from `../scripts/build-extension.sh` (`target/extension/firefox`,
add-on id `vulti@vulti.app`) from `about:debugging`. On every launch the Mac
app writes the `com.vulti.host` native-messaging manifest for Chrome and,
when Firefox has a profile, for Firefox, pointing at its bundled
`vulti-native-host`, which relays to the app over
`~/Library/Application Support/Vulti/browser.sock` and starts the app if
needed. This replaces the development host of
`scripts/install-dev-host.sh`.

**iPhone AutoFill.** Settings > General > AutoFill & Passwords: turn on
Vulti. In a login form choose Vulti: Face ID, then the login for that site.
The extension shares the quick store (App Group `group.org.vulti.app.shared`)
and the quick device key (keychain group `<team>.org.vulti.app.shared`) with
the app; the key share stays in the app's own storage, so the extension
cannot take part in an unlock.

**iPhone share sheet.** In Safari (or any app sharing one web address) tap
Share and choose Vulti (More > Edit Actions adds it to the row). **Get**:
Face ID, then the login with Copy for the username, password and one-time
code. **New login**: the locked Add form with the site and the shared
address as its login page; Save queues it for the app like an AutoFill
Save.

**Export to app (iOS / macOS 26+).** Turn Vulti on in AutoFill & Passwords
(Mac: System Settings > General; iPhone: Settings > General). Passwords >
Export to app then lists Vulti (docs/APP-UI.md "Importing passwords").

## Storage

| What | Where |
|---|---|
| tailcat identity | Keychain item `tailcat.identity` (this device only, never in a vault): private key, pre-shared key and the relay region its address names, so the address is the same every run. |
| Identity key | Secure Enclave P-256 signing key, handle in the Keychain; software fallback (Settings shows "Software"). |
| Quick device key | Secure Enclave P-256 key-agreement key, access control `privateKeyUsage + userPresence`; handle in the Keychain (iPhone: the shared group). Software fallback. |
| Vaults | `slots/` under `~/Library/Application Support/Vulti/` (iOS: the app container): one encrypted file per vault, named by a tag that only the quick device key and the vault's name give, among filler files. Each holds the key share, roster, vault, log and device names. No list of vaults or names exists. The other devices' Tailscale (`addrs`) and tailcat (`tcs`) addresses are in it too. |
| File blobs | `blobs/` next to `slots/` (iOS: the app container, never the App Group): one file per blob id, shared by all vaults on the device. Decrypted copies for Quick Look only under the app's temporary directory, removed on preview close, lock and app start. |
| Main vault (the one Get and Add use) | `vault.bin`, `quick.bin`, `inbox/`, `activity.bin` next to `slots/` (iPhone: in the App Group container, for the extensions); `roster.json` beside them: its roster (public keys) and the other devices' tailcat addresses, for automatic sync while locked. |
| Membership (a device others share with) | `member/` beside the main vault's files. |
| Sharing with other Mac accounts | `/Users/Shared/Vulti/` (`people/`, `shares/`, `inbox/`): public or sealed only, folders 0777, files 0644. |

The signed Mac build keeps its Keychain items in the data-protection
keychain. An ad hoc (unsigned) build falls back to the login keychain,
where the accessibility class is not enforced (docs/SPEC.md issue 8).
