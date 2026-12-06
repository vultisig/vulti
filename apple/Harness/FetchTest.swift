// A device far behind (a new device's first unlock): the records still to
// come are counted from the other side's summary first, then count up as
// the delta parts arrive, and the progress goes once all have come.
import Foundation

enum FetchTest {
    static func run() async throws {
        print("-- getting the vault: progress")
        // Pieces: the ids of a summary, and how many this log lacks.
        let ids = VaultSession.recordIds(Data(#"{"records":["a","b","c"],"retired":["d"]}"#.utf8))
        check(ids == ["a", "b", "c"], "a summary's record ids, not its retired ones")

        // The Mac saves 120 logins with long notes (more than one delta
        // part) while the phone is away.
        let away = try await unlock(host: mac, guest: android)
        _ = await settled(away)
        let o = away.host
        let notes = String(repeating: "n", count: 6000)
        for i in 0..<120 {
            try await o.save(EntryList.new(site: "site\(i).example", username: "u\(i)", password: "p\(i)", notes: notes))
        }
        let macCount = try await o.session.summary()
        _ = await settled(away)
        away.lock()
        let lacking = VaultSession.recordIds(macCount).count

        let seen = Box<[UnlockedDevice.Fetching?]>()
        seen.value = []
        let r = try await unlock(host: mac, guest: phone, onGuestState: { s in
            if seen.value?.last ?? nil != s.fetching { seen.value?.append(s.fetching) }
        })
        check(await settled(r), "the phone catches up")
        // Within the quiet time after the last delta: both still count as moving data (screen on).
        check(r.guest.syncing && r.host.syncing, "both sides count as syncing while data moves")
        let gone = await eventually { r.guest.state.fetching == nil }
        let steps = (seen.value ?? []).compactMap { $0 }
        print("      progress: \(steps.map { "\($0.have)/\($0.total)" }.joined(separator: " "))")
        check(steps.first.map { $0.have == 0 && $0.total >= 120 && $0.total <= lacking && $0.from == mac.name } ?? false,
              "first the count of records to come, none yet, from the Mac")
        check(steps.count >= 2 && zip(steps, steps.dropFirst()).allSatisfy { $0.have < $1.have && $0.total == $1.total },
              "then it counts up, part by part")
        let lastNone = seen.value?.last.map { $0 == nil } ?? false
        check(gone && lastNone, "and goes once all have come")
        let mine = await r.host.state.fetching
        check(mine == nil, "the Mac, with everything, shows none")
        check(await eventually { !r.guest.syncing && !r.host.syncing }, "and neither once the link goes quiet")
        r.lock()

        // An ordinary sync, a few records behind: no progress.
        let away2 = try await unlock(host: mac, guest: android)
        _ = await settled(away2)
        for i in 0..<3 { try await away2.host.save(EntryList.new(site: "few\(i).example", username: "f", password: "f")) }
        _ = await settled(away2)
        away2.lock()
        let few = Box<Bool>()
        let r2 = try await unlock(host: mac, guest: phone, onGuestState: { s in if s.fetching != nil { few.value = true } })
        check(await settled(r2), "a few records sync")
        check(few.value != true, "with no progress shown for so few")
        r2.lock()
    }
}
