// The activity list (docs/SPEC.md 6.19): locked events sealed into the box,
// read by an unlocked vault; what the decoy vault shows of them.
import Foundation

enum ActivityTest {
    static func run() async throws {
        print("-- activity")
        try phone.reload()
        final class ActivityClock: @unchecked Sendable { var t = 1000.0 }
        let clock = ActivityClock()
        let tier = QuickTier(url: phone.store.quickURL, key: phone.key, auth: phone.auth,
                             throttle: GetThrottle(secrets: MemorySecrets(), clock: { clock.t }), activity: phone.store.main)
        let boxURL = phone.store.main.activityURL
        let size = Int(activityBoxSize())
        check((try? Data(contentsOf: boxURL))?.count == size && (try? Data(contentsOf: mac.store.main.activityURL))?.count == size,
              "every device with a main vault has an activity box, all of one size")
        // Locked: a Get that finds, Gets that find nothing, a locked Add, a refused Get.
        let found = try await tier.findWithFiles(site: "bank.com") ?? []
        _ = try await tier.findWithFiles(site: "nowhere-at-all.example")
        try await tier.lockedAdd(EntryList.new(site: "activity-add.example", username: "act", password: "act-pw"),
                                 main: phone.store.main)
        for i in 0..<4 { _ = try? await tier.findWithFiles(site: "miss\(i).example") }
        var refused = false
        // A passkey sign-in counts as a Get: its refusal is the one recorded.
        do { _ = try await tier.passkeys(rpId: "one-more.example", allow: []) } catch is GetThrottled { refused = true }
        _ = try? await tier.findWithFiles(site: "and-another.example") // refused again at once: not recorded twice
        let locked = try Data(contentsOf: boxURL)
        // Ciphertext holds any three bytes by chance ("get" about once in
        // 200 runs of this 80 KB box), so look for the event as written: "get" quoted.
        let lockedText = String(decoding: locked, as: UTF8.self)
        check(!found.isEmpty && refused && locked.count == size
              && !lockedText.contains("bank.com") && !lockedText.contains("activity-add") && !lockedText.contains("\"get\""),
              "locked events go into the box sealed: the same size, nothing readable")

        /// The lines a device's vault shows.
        func lines(_ d: UnlockedDevice) async -> [String] { await d.session.contents.activity.map { activityLine(event: $0) } }
        /// What this device's decoy slot holds, read with the real vault's session.
        func decoyLines(_ d: Device, _ u: UnlockedDevice) async -> [String] {
            let s = u.session.stored
            guard let state = await u.session.contents.decoy, let dv = try? Vault.fromBytes(bytes: state.vault),
                  let held = try? d.store.loadDecoy(of: s, vault: state.vault),
                  let c = try? u.session.unlocked.openDecoy(decoy: dv).reconcile(vault: dv, log: held.log, now: VaultOps.now())
            else { return [] }
            return c.activity.map { activityLine(event: $0) }
        }
        func count(_ l: [String], _ s: String) -> Int { l.filter { $0 == s }.count }

        let ra = try await unlock(host: mac, guest: phone)
        _ = await settled(ra)
        let want = ["Get for bank.com", "Get found nothing", "Locked Add for activity-add.example",
                    "Get refused (too many tries)", "Unlocked with Test Mac"]
        check(await eventually { let l = await lines(ra.guest); return want.allSatisfy(l.contains) },
              "the phone's unlock reads what happened while it was locked")
        check(await eventually { let l = await lines(ra.host); return want.allSatisfy(l.contains) && l.contains("Unlocked with Test Phone") },
              "the Mac shows the phone's events too (synced), and its own unlock")
        let raEvents = await ra.host.session.contents.activity
        check(raEvents.filter { $0.kind == "get_refused" }.count == 1, "a refusal is recorded once per 10 minutes")
        check(raEvents.filter { $0.kind == "add" }.map(\.device) == [2] && raEvents.contains { $0.kind == "unlock" && $0.device == 1 },
              "each event says which device it happened on")
        check(zip(raEvents, raEvents.dropFirst()).allSatisfy { $0.at >= $1.at }, "newest first")
        // The real vault writes the decoy's activity: what it may show, never a real site.
        check(await eventually { await decoyLines(phone, ra.guest).contains("Get refused (too many tries)") },
              "the real unlock gives the decoy vault the refusal")
        let raDecoy = await decoyLines(phone, ra.guest)
        check(!raDecoy.contains { $0.contains("bank.com") || $0.contains("activity-add") || $0.contains("Locked") }
              && raDecoy.contains("Unlocked with Test Mac"),
              "the decoy vault gets the unlocks, never a site it does not hold or a locked Add: \(raDecoy)")
        try await Task.sleep(nanoseconds: 500_000_000)
        ra.lock()
        let afterReal = try Data(contentsOf: boxURL)

        // A wrong name: the decoy vault, which leaves the box exactly as it was.
        let da = try await unlock(host: phone, guest: mac, vault: "a wrong name")
        _ = await settled(da)
        check(await eventually { await lines(da.host).contains("Unlocked with Test Mac") }, "the decoy vault records its own unlock")
        let dl = await lines(da.host)
        check(!dl.contains { $0.contains("bank.com") || $0.contains("activity-add") || $0.contains("Locked") || $0.contains("decoy") }
              && dl.contains("Get refused (too many tries)") && dl.contains("Get found nothing"),
              "inside the decoy the list has the same kind of rows, and no real site: \(dl)")
        try await Task.sleep(nanoseconds: 500_000_000)
        da.lock()
        check(try Data(contentsOf: boxURL) == afterReal, "a decoy unlock does not change the box")

        // A refusal made now reaches the decoy straight from the box, as the real vault's.
        clock.t += 700
        _ = try? await tier.findWithFiles(site: "late.example") // one more miss is allowed by now
        _ = try? await tier.findWithFiles(site: "later.example") // refused, and recorded: 10 minutes since the last
        let db = try await unlock(host: phone, guest: mac, vault: "another wrong name")
        _ = await settled(db)
        check(await eventually { count(await lines(db.host), "Get refused (too many tries)") == 2 },
              "the decoy reads the new refusal from the box itself")
        try await Task.sleep(nanoseconds: 300_000_000)
        db.lock()
        let boxBefore = try Data(contentsOf: boxURL)
        let rb = try await unlock(host: mac, guest: phone)
        _ = await settled(rb)
        check(await eventually { count(await lines(rb.guest), "Get refused (too many tries)") == 2 },
              "the real vault shows the same refusals: \(await lines(rb.guest).filter { $0.contains("refused") })")
        check(await eventually { await lines(rb.host).contains("In the decoy vault: Unlocked with Test Mac") },
              "the owner sees that the decoy vault was opened, and with which device")
        try await Task.sleep(nanoseconds: 500_000_000)
        rb.lock()
        check(try Data(contentsOf: boxURL) == boxBefore, "a real unlock that changes nothing in the decoy leaves the box as it was")

        // The bound: the box keeps its size, the list its length.
        for _ in 0..<(Int(activityBoxCells()) + 30) { phone.store.main.recordActivity("get_none") }
        check((try Data(contentsOf: boxURL)).count == size, "the box keeps its size however much happens")
        let rc = try await unlock(host: mac, guest: phone)
        _ = await settled(rc)
        let inBox = try rc.guest.session.unlocked.openActivityBox(activityBox: ActivityBox.fromBytes(bytes: Data(contentsOf: boxURL)),
                                                                  device: 2)
        check(inBox.count == Int(activityBoxCells()) && !inBox.contains { $0.kind == "add" },
              "the box holds the newest \(activityBoxCells()) events; older ones were pushed out")
        let shown = await rc.guest.session.contents.activity.count
        check(shown <= Int(activityMaxShown()), "at most \(activityMaxShown()) events are kept: \(shown)")
        try await Task.sleep(nanoseconds: 300_000_000)
        rc.lock()
    }
}
