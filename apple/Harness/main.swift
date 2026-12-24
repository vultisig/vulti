// Loopback protocol test (docs/APP-PROTOCOL.md v3): the Mac and two phones
// in one process, over real TCP on 127.0.0.1 with the apps' engines,
// framing and software keys. Exits non-zero on the first failed check.
//
//   VultiHarness            run everything
//   VultiHarness -v         with a frame log
//   VultiHarness --probe    find running hosts over Bonjour
//   VultiHarness --card-scan    the Scan card parser and the scan camera's crop only
//   VultiHarness --join-steps   the joining screens' steps only
//   VultiHarness --fitted       passwords for a site's length limit only
//   VultiHarness --sites        which site an address is on: the core's rule beside the Swift one, only
//   VultiHarness --sites-time   what one of those calls costs
//   VultiHarness --list-time    what a change of the vault and a key press in the list cost, core and Swift
//   VultiHarness --auto-lock    when an idle vault locks only
//   VultiHarness --cosigner     Co-signers: added with no key change, help unlock and give a 2FA code
//   VultiHarness --watch        a watch as a co-signer over its phone's link: joining, the number, unlock, codes, the nearby check
//   VultiHarness --behind       a device that falls behind: its watermark, the lost-device card and Replace device only
//   VultiHarness --refresh      Refresh device key: a device whose ML-DSA key changed, pinned again
//   VultiHarness --identity     this device's identity: never made or replaced while locked or with a vault, and the launch check
//   VultiHarness --fetch        setup, then a device far behind shows its records coming in
//   VultiHarness --wifi-scan    the Wi-Fi form's Scan only
//   VultiHarness --id-scan      Scan ID and the photos kept with a card or an ID only
//   VultiHarness --two-device   setup and the two-device tests only
//   VultiHarness --one-device   the one-device tests only
//   VultiHarness --emergency    the emergency-key tests only (three devices; QR and picture)
//   VultiHarness --rename       setup and the rename tests only
//   VultiHarness --add-device   setup and Add device ending unlocked only
//   VultiHarness --key-change   a key change cut short: the previous share, its unlocks, and rejoining with Add device
//   VultiHarness --signing-root a key change with an app from before the signing root: every device that would lose it asks
//   VultiHarness --backup       backup and export only
//   VultiHarness --long-list    the long-list tests only
//   VultiHarness --import       setup and the password-import tests only
//   VultiHarness --locked-drop  setup and the files-dropped-while-locked tests only
//   VultiHarness --locked-inbox setup and the two-locked-devices inbox tests only
//   VultiHarness --decoy-retired  setup and "Use retired logins as decoy" only
//   VultiHarness --records  setup and the records-while-locked and member-while-locked tests only
//   VultiHarness --relay    setup and the changes a locked device hears of through another locked one
//   VultiHarness --files        setup and the files tests only
//   VultiHarness --items        setup and the cards, IDs, Wi-Fi, notes and SSH keys tests only
//   VultiHarness --tailcat      the tailcat tests only (two devices of their own; needs the internet)
//   VultiHarness --iroh         the iroh tests only (on trial beside tailcat; needs the internet)
//   VultiHarness --net-lab      the engines over the network lab: mobile data, Wi-Fi that keeps devices apart, cut and silent links (offline)
//   VultiHarness --net-bench 10tailcat and iroh side by side: 10 rounds each of start, setup and unlock, timed
//   VultiHarness --interop <dir>  the inbox with the Kotlin engine (scripts/interop-inbox.sh)
//   VultiHarness --helper <path to vulti-native-host>   also test the
//                           browser relay end to end through the real helper
//   VultiHarness --agent    setup and the agent password-rotation tests only
//   VultiHarness --mcp-helper <path to vulti-mcp>   also test the agents'
//                           MCP relay end to end through the real helper
//   VultiHarness --helpers <vulti-mcp> <vulti-native-host>   the helpers'
//                           ids, size limits and update in a burst only
//
// The parts run in order on the shared devices below, each starting from
// the state the one before left; EmergencyTest and TwoDeviceTest make their
// own devices.
import Foundation
import Network

// Line-buffered, so a crash shows the last check.
setvbuf(stdout, nil, _IOLBF, 0)
// No provider extension here: leave the system's passkey list alone.
PasskeyList.enabled = false
UnsyncedReminder.enabled = false
if !CommandLine.arguments.contains("-v") { Log.enabled = false }
// The checks compare English text; `VULTI_LANG=de` shows what another language gives.
Words.use(ProcessInfo.processInfo.environment["VULTI_LANG"] ?? "en",
          from: URL(filePath: #filePath).deletingLastPathComponent().appending(path: "../../i18n"))

// `--identity`: the identity loader and the launch check alone (no devices, no network).
if CommandLine.arguments.contains("--identity") {
    IdentityTest.run()
    RenamedAppTest.run()
    print("all checks passed")
    exit(0)
}

// `--helpers <vulti-mcp> <vulti-native-host>` (Debug builds): the helpers against an app played here.
if let i = CommandLine.arguments.firstIndex(of: "--helpers"), i + 2 < CommandLine.arguments.count {
    try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
    try await HelpersTest.run(mcp: CommandLine.arguments[i + 1], host: CommandLine.arguments[i + 2], dir: tmp)
    try? FileManager.default.removeItem(at: tmp)
    print("all checks passed")
    exit(0)
}

// `--behind`: a device that falls behind (no devices, no network).
if CommandLine.arguments.contains("--behind") {
    BehindTest.run()
    print("all checks passed")
    exit(0)
}

// `--join-steps`: the joining screens' steps alone (no devices, no network).
if CommandLine.arguments.contains("--join-steps") {
    JoinStepsTest.run()
    print("all checks passed")
    exit(0)
}

// `--sites`: which site an address is on (no devices, no network).
if CommandLine.arguments.contains("--sites") {
    SitesTest.run()
    exit(0)
}
if CommandLine.arguments.contains("--sites-time") {
    SitesTest.time()
    exit(0)
}
if CommandLine.arguments.contains("--list-time") {
    try ListModelTest.time()
    exit(0)
}
// `--fitted`: passwords for a site's length limit (no devices, no network).
if CommandLine.arguments.contains("--fitted") {
    try AgentTest.fittedTest()
    print("all checks passed")
    exit(0)
}

// `--auto-lock`: when an idle vault locks (no devices, no network).
if CommandLine.arguments.contains("--auto-lock") {
    AutoLockTest.run()
    print("all checks passed")
    exit(0)
}

// `--card-scan`: the Scan card parser and the scan camera's crop alone (no devices, no network).
if CommandLine.arguments.contains("--card-scan") {
    CardScanTest.run()
    print("all checks passed")
    exit(0)
}

// `--wifi-scan`: the Wi-Fi form's Scan alone (no devices, no network).
if CommandLine.arguments.contains("--wifi-scan") {
    WifiScanTest.run()
    print("all checks passed")
    exit(0)
}

// `--probe`: find running hosts over Bonjour (as a guest does) and send each
// a hello for a session it does not own; a host must answer `error`.
if CommandLine.arguments.contains("--probe") {
    let hosts = BonjourHosts()
    hosts.start()
    try await Task.sleep(nanoseconds: 4_000_000_000)
    let found = hosts.current()
    hosts.stop()
    print("bonjour: found \(found.count) host(s): \(found.map(\.name))")
    for host in found {
        let conn = FramedConnection(endpoint: host.endpoint)
        try await conn.start()
        try conn.send(["t": "hello", "sid": Wire.hex(Wire.random(16)), "response": Wire.b64(Data([1, 2, 3]))])
        let reply = try await withTimeout(10) { try await conn.receive() }
        print("\(host.name) answered: \(reply)")
        conn.close()
    }
    exit(found.isEmpty ? 1 : 0)
}

let mac = Device("Test Mac"), phone = Device("Test Phone"), android = Device("Test Android")

let loop = try HostServer(bonjourName: nil, loopbackOnly: true)
let port = try await loop.start()
// A decoy host listed first that owns no sessions: guests must try it,
// get `error`, and move on.
let decoy = try HostServer(bonjourName: nil, loopbackOnly: true)
let decoyPort = try await decoy.start()
let locator = FixedHosts(hosts: [("decoy", ep(decoyPort)), ("loop", ep(port))])
print("host listening on 127.0.0.1:\(port), decoy on \(decoyPort)")

// `--interop <dir>`: the inbox across the Swift and Kotlin implementations,
// with the Kotlin engine in another process (scripts/interop-inbox.sh).
if let i = CommandLine.arguments.firstIndex(of: "--interop"), i + 1 < CommandLine.arguments.count {
    try await InteropTest.run(URL(fileURLWithPath: CommandLine.arguments[i + 1]))
    loop.stop(); decoy.stop()
    try? FileManager.default.removeItem(at: tmp)
    print("all checks passed")
    exit(0)
}

// `--cosigner`: Co-signers (CosignerTest.swift) and a watch as one (WatchTest.swift), on devices of
// their own; `--watch`: the watch alone.
if CommandLine.arguments.contains("--cosigner") || CommandLine.arguments.contains("--watch") {
    if CommandLine.arguments.contains("--cosigner") { try await CosignerTest.run() }
    try await WatchTest.run()
    loop.stop(); decoy.stop()
    try? FileManager.default.removeItem(at: tmp)
    print("all checks passed")
    exit(0)
}
// `--refresh`: Refresh device key (RefreshTest.swift), on devices of its own.
if CommandLine.arguments.contains("--refresh") {
    try await RefreshTest.run()
    loop.stop(); decoy.stop()
    try? FileManager.default.removeItem(at: tmp)
    print("all checks passed")
    exit(0)
}

// The harness's devices use tailcat alone, as before the trial; the iroh
// tests and the bench say what each of their devices uses.
Iroh.override = false

// `--net-lab`: the engines over the network lab (NetLab.swift): slow, silent and cut links, offline.
if CommandLine.arguments.contains("--net-lab") {
    try await NetLabTest.run()
    loop.stop(); decoy.stop()
    try? FileManager.default.removeItem(at: tmp)
    print("all checks passed")
    exit(0)
}

// `--ssh`: the SSH agent alone, with the real ssh tools (SshAgentTest.swift).
if CommandLine.arguments.contains("--ssh") {
    try await SshAgentTest.run(dir: tmp)
    loop.stop(); decoy.stop()
    try? FileManager.default.removeItem(at: tmp)
    print("all checks passed")
    exit(0)
}

// `--unlock-hangs [N]`: what once left an unlock waiting for ever, then N unlocks in a row (a soak; run several at once).
if let i = CommandLine.arguments.firstIndex(of: "--unlock-hangs") {
    try await setUp(" Main ")
    try await seed()
    try await UnlockTest.hangs()
    let n = CommandLine.arguments.dropFirst(i + 1).first.flatMap { Int($0) } ?? 0
    for k in 0..<n {
        let t = try await unlock(host: mac, guest: phone)
        let ok = await settled(t)
        t.lock()
        if !ok { check(false, "unlock \(k + 1) of \(n) settles") }
    }
    if n > 0 { check(true, "\(n) unlocks in a row") }
    loop.stop(); decoy.stop()
    try? FileManager.default.removeItem(at: tmp)
    print("all checks passed")
    exit(0)
}

// --two-device, --long-list, --list, --import, --share, --two-owners, --auto, --locked-drop, --files, --tailcat, --codes, --login-asks: those sections alone.
if CommandLine.arguments.contains("--two-device") || CommandLine.arguments.contains("--one-device")
    || CommandLine.arguments.contains("--emergency") || CommandLine.arguments.contains("--key-change")
    || CommandLine.arguments.contains("--signing-root")
    || CommandLine.arguments.contains("--long-list")
    || CommandLine.arguments.contains("--list") || CommandLine.arguments.contains("--import")
    || CommandLine.arguments.contains("--share") || CommandLine.arguments.contains("--two-owners") || CommandLine.arguments.contains("--auto")
    || CommandLine.arguments.contains("--locked-drop") || CommandLine.arguments.contains("--tailcat")
    || CommandLine.arguments.contains("--iroh") || CommandLine.arguments.contains("--net-bench")
    || CommandLine.arguments.contains("--files") || CommandLine.arguments.contains("--locked-inbox")
    || CommandLine.arguments.contains("--items")
    || CommandLine.arguments.contains("--backup")
    || CommandLine.arguments.contains("--records") || CommandLine.arguments.contains("--codes")
    || CommandLine.arguments.contains("--login-asks")
    || CommandLine.arguments.contains("--relay")
    || CommandLine.arguments.contains("--bench") || CommandLine.arguments.contains("--agent")
    || CommandLine.arguments.contains("--relay") || CommandLine.arguments.contains("--id-scan")
    || CommandLine.arguments.contains("--decoy-retired") || CommandLine.arguments.contains("--fetch")
    || CommandLine.arguments.contains("--rename") || CommandLine.arguments.contains("--add-device")
    || CommandLine.arguments.contains("--health") || CommandLine.arguments.contains("--fill") {
    if let i = CommandLine.arguments.firstIndex(of: "--bench") {
        try await BenchTest.run(CommandLine.arguments.dropFirst(i + 1).first.flatMap { Int($0) } ?? 1500)
    }
    if CommandLine.arguments.contains("--list") { ListModelTest.run(); try await ListTest.run() }
    if CommandLine.arguments.contains("--health") { try await HealthTest.run() }
    // A vault on the three devices, then "Use retired logins as decoy".
    if CommandLine.arguments.contains("--fetch") { try await setUp(" Main "); try await FetchTest.run() }
    if CommandLine.arguments.contains("--decoy-retired") { try await setUp(" Main "); try await DecoyTest.retired() }
    // Rename, every device ending unlocked under the new name (docs/APP-PROTOCOL.md "Ending unlocked").
    if CommandLine.arguments.contains("--rename") { try await setUp(" Main "); try await seed(); try await VaultsTest.renames() }
    // Add device: every device ending unlocked, the new one with the vault's records.
    if CommandLine.arguments.contains("--add-device") { try await setUp(" Main "); try await seed(); try await AddDeviceTest.endsUnlocked() }
    if CommandLine.arguments.contains("--import") {
        try await SetupTest.run()
        try await ImportTest.run(try await VaultsTest.second())
    }
    if CommandLine.arguments.contains("--long-list") { try await LongListTest.run() }
    if CommandLine.arguments.contains("--fill") { try await setUp(" Main "); try await FillTest.run() }
    if CommandLine.arguments.contains("--two-device") { try await SetupTest.run(); try await TwoDeviceTest.run() }
    if CommandLine.arguments.contains("--one-device") { try await OneDeviceTest.run() }
    if CommandLine.arguments.contains("--emergency") { try await EmergencyTest.run() }
    if CommandLine.arguments.contains("--key-change") { try await KeyChangeTest.run() }
    if CommandLine.arguments.contains("--signing-root") { try await SigningRootTest.run() }
    if CommandLine.arguments.contains("--backup") {
        try await SetupTest.run()
        try await BackupTest.run(try await VaultsTest.second())
    }
    if CommandLine.arguments.contains("--share") { try await SetupTest.run(); try await ShareTest.run() }
    if CommandLine.arguments.contains("--share") || CommandLine.arguments.contains("--two-owners") {
        if !CommandLine.arguments.contains("--share") { try await SetupTest.run() }
        try await ShareTest.twoOwners("one version") { $0 }
        try await ShareTest.twoOwners("two versions") { "other version: " + $0 }
    }
    if CommandLine.arguments.contains("--auto") { try await SetupTest.run(); try await ShareTest.run(); try await AutoSyncTest.run() }
    if CommandLine.arguments.contains("--locked-drop") { try await SetupTest.run(); try await LockedDropTest.run() }
    if CommandLine.arguments.contains("--locked-inbox") { try await SetupTest.run(); try await LockedInboxTest.run() }
    // A vault on the three devices (setup alone, without SetupTest's checks), then the records tests.
    if CommandLine.arguments.contains("--records") { try await setUp(" Main "); try await RecordsTest.run() }
    // The same vault, then what a locked device hears of by way of another locked one.
    if CommandLine.arguments.contains("--relay") { try await setUp(" Main "); try await RecordsTest.relay() }
    if CommandLine.arguments.contains("--files") { try await SetupTest.run(); try await FilesTest.run(); try await FilesTest.dropped() }
    if CommandLine.arguments.contains("--items") { try await SetupTest.run(); try await ItemsTest.run() }
    if CommandLine.arguments.contains("--tailcat") { try await TailcatTest.run() }
    if CommandLine.arguments.contains("--iroh") { try await IrohTest.run() }
    if let i = CommandLine.arguments.firstIndex(of: "--net-bench") {
        await IrohTest.bench(rounds: i + 1 < CommandLine.arguments.count ? Int(CommandLine.arguments[i + 1]) ?? 5 : 5)
    }
    if CommandLine.arguments.contains("--codes") { try await AutoSyncTest.codes() }
    // Ask first: a bot asking for logins (SPEC.md 6.33), the owner side.
    if CommandLine.arguments.contains("--login-asks") { try await setUp(" Main "); try await seed(); try await LoginAsksTest.run() }
    // --relay <path to vulti-native-host>: the browser relay alone.
    if let i = CommandLine.arguments.firstIndex(of: "--relay"), i + 1 < CommandLine.arguments.count {
        try await BrowserRelayTest.run(helper: CommandLine.arguments[i + 1], dir: tmp)
    }
    if CommandLine.arguments.contains("--id-scan") { IdScanTest.run(); try await SetupTest.run(); try await IdScanTest.devices() }
    if CommandLine.arguments.contains("--agent") {
        try AgentTest.plan()
        try AgentTest.listing()
        try await SetupTest.run()
        try await AgentTest.run()
        if let i = CommandLine.arguments.firstIndex(of: "--mcp-helper"), i + 1 < CommandLine.arguments.count {
            try await AgentTest.relay(helper: CommandLine.arguments[i + 1], dir: tmp)
        }
    }
    loop.stop(); decoy.stop()
    try? FileManager.default.removeItem(at: tmp)
    print("all checks passed")
    exit(0)
}

try await SetupTest.run()
try await UnlockTest.run()
try await SetupTest.failure()
try await DecoyTest.run()
try await DecoyTest.retired()
try await ActivityTest.run()
try await VaultsTest.renames()
let second = try await VaultsTest.second()
try await ImportTest.run(second)
try await FillTest.run()
try await FilesTest.run()
try await ItemsTest.run()
IdScanTest.run()
try await FilesTest.dropped()
try await VaultsTest.switchMain()
SitesTest.run()
try await ListTest.run()
AutoLockTest.run()
try await LongListTest.run()
try await UnlockTest.tailnet()
try await UnlockTest.hangs()
try await ShareTest.run()
try await HealthTest.run()
try AgentTest.plan()
try await AgentTest.run()
try await HistoryPhotoTest.run()

// The locked home's unsynced changes (UnsyncedTest.swift).
try await UnsyncedTest.run()
BehindTest.run()
try await LockedDropTest.run()
try await LockedInboxTest.run()

try await BackupTest.run(second)
try await AutoSyncTest.run()
// Last of the shared devices: the Android device is "lost" in it.
try await AddDeviceTest.run()
try await EmergencyTest.run()
try await KeyChangeTest.run()
try await SigningRootTest.run()
try await TwoDeviceTest.run()
try await OneDeviceTest.run()
// Its own devices, over the network lab (offline).
try await NetLabTest.run()
// Its own devices, over the real relay: needs the internet.
try await TailcatTest.run()
try await IrohTest.run()
try await SshAgentTest.run(dir: tmp)

if let i = CommandLine.arguments.firstIndex(of: "--helper"), i + 1 < CommandLine.arguments.count {
    try await BrowserRelayTest.run(helper: CommandLine.arguments[i + 1], dir: tmp)
}
if let i = CommandLine.arguments.firstIndex(of: "--mcp-helper"), i + 1 < CommandLine.arguments.count {
    try await AgentTest.relay(helper: CommandLine.arguments[i + 1], dir: tmp)
}

loop.stop(); decoy.stop()
try? FileManager.default.removeItem(at: tmp)
print("all checks passed")
exit(0)
