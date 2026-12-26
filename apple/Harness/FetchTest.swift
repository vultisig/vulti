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
        // And changes each once: 120 retirements, a signed batch each, which
        // go first in the delta (more than one part of them alone).
        for e in await o.session.contents.entries where e.host.hasPrefix("site") {
            try await o.save(EntryList.edited(e, site: e.host, username: e.username, password: "q", notes: e.notes, quick: e.quick))
        }
        let macCount = try await o.session.summary()
        _ = await settled(away)
        away.lock()
        check(Link.retiredIds(macCount).count >= 120, "each change retired a record")
        // And one more: as its vault opens the Mac may write its activity record, which retires the one before.
        let lacking = VaultSession.recordIds(macCount).count + Link.retiredIds(macCount).count + 1

        let seen = Box<[UnlockedDevice.Fetching?]>()
        seen.value = []
        let early = Box<Bool>()
        let r = try await unlock(host: mac, guest: phone, onGuestState: { s in
            if (s.fetching?.have ?? 0) > 0, !s.contents.entries.contains(where: { $0.host.hasPrefix("site") }) { early.value = true }
            if seen.value?.last ?? nil != s.fetching { seen.value?.append(s.fetching) }
        })
        check(await settled(r), "the phone catches up")
        // Within the quiet time after the last delta: both still count as moving data (screen on).
        check(r.guest.syncing && r.host.syncing, "both sides count as syncing while data moves")
        let gone = await eventually { r.guest.state.fetching == nil }
        let steps = (seen.value ?? []).compactMap { $0 }
        print("      progress: \(steps.map { "\($0.have)/\($0.total)" }.joined(separator: " "))")
        check(steps.first.map { $0.have == 0 && $0.total >= 240 && $0.total <= lacking && $0.from == mac.name } ?? false,
              "first the count of changes to come (records and retirements), none yet, from the Mac")
        // The retirements are one merged batch now (sync.rs MERGE_BATCHES): they come with the first part, and count.
        check(steps.dropFirst().first.map { $0.have >= 120 } == true || early.value == true,
              "the retirements count as they come, with the first part")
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
