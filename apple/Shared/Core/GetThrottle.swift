// A rate limit on locked lookups (Get on the home screen, AutoFill, the
// browser): someone who can pass the device check on one device must not be
// able to try site after site against the quick store.
//
// The rule is the core's (`get_limit.rs`); the state is kept here.
//
// Two allowances, each refilled by time:
//   misses  5, one more every 10 minutes   (a lookup that finds nothing)
//   finds  30, one more every 2 minutes    (a lookup that finds a login)
// A lookup runs only while both have one left; otherwise it is refused
// before the user check, with how long to wait. Nothing resets them: not a
// find, and not an unlock (an unlock that reset them would tell a right
// vault name from a wrong one).
//
// Time is the boot clock that keeps running in sleep, so changing the
// date does nothing; after a restart the wait starts again. The state is
// one keychain item in the group the app shares with its AutoFill
// extension, so both count together and there is no file to delete.
//
// What it is not: the device key itself has no limit. Code running as the
// app on the device can skip this. It limits the app, the extension and the
// browser, which is what a person holding the device has.
import Foundation

struct GetThrottled: Error, LocalizedError, Equatable {
    /// Seconds until the next lookup may run.
    let seconds: Int
    var errorDescription: String? {
        seconds < 90 ? tr("Too many tries. Wait a minute.")
                     : trn(Int((Double(seconds) / 60).rounded(.up)), "Too many tries. Wait {0} minutes.")
    }
}

final class GetThrottle: @unchecked Sendable {
    static let account = "get.throttle"

    /// The state as it is stored.
    private struct State: Codable {
        var misses, finds, at: Double
        var logged: Double?
    }

    private let secrets: SecretStore
    private let clock: @Sendable () -> Double
    private let lock = NSLock()

    /// Seconds since boot, counting sleep.
    static let bootClock: @Sendable () -> Double = {
        Double(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)) / 1_000_000_000
    }

    init(secrets: SecretStore, clock: @escaping @Sendable () -> Double = GetThrottle.bootClock) {
        self.secrets = secrets
        self.clock = clock
    }

    private func load() -> GetLimit? {
        guard let d = secrets.get(Self.account), let s = try? JSONDecoder().decode(State.self, from: d) else { return nil }
        return GetLimit(misses: s.misses, finds: s.finds, at: s.at, logged: s.logged)
    }

    private func store(_ s: GetLimit) {
        let state = State(misses: s.misses, finds: s.finds, at: s.at, logged: s.logged)
        if let d = try? JSONEncoder().encode(state) { try? secrets.set(Self.account, d) }
    }

    /// Throws `GetThrottled` if a lookup may not run now. Call before the
    /// user check.
    func check() throws {
        try lock.withLock {
            let t = (RustCore.limits ? getTurn : GetThrottleBefore.turn)(load(), clock())
            // Saved, so a restart cannot be used to refill.
            store(t.state)
            if t.wait > 0 { throw GetThrottled(seconds: Int(t.wait)) }
        }
    }

    /// After a refusal: whether to record it in the activity box. At most
    /// one per 10 minutes, so tapping Get over and over cannot push the
    /// older events out of the box.
    func shouldLogRefusal() -> Bool {
        lock.withLock {
            guard let s = (RustCore.limits ? getRefused : GetThrottleBefore.refused)(load(), clock()) else { return false }
            store(s)
            return true
        }
    }

    /// After a lookup: it found something, or nothing.
    func record(found: Bool) {
        lock.withLock { store((RustCore.limits ? getUsed : GetThrottleBefore.used)(load(), clock(), found)) }
    }
}

/// The rule as it was written here, for `RustCore.limits` off.
enum GetThrottleBefore {
    static let missCap = 5.0, missEvery = 600.0
    static let findCap = 30.0, findEvery = 120.0

    /// The allowances as of now. A boot clock that went backwards is a
    /// restart: nothing is refilled for the time before it.
    private static func current(_ stored: GetLimit?, _ now: Double) -> GetLimit {
        guard var s = stored else { return GetLimit(misses: missCap, finds: findCap, at: now, logged: nil) }
        let passed = max(0, now - s.at)
        if now >= s.at {
            s.misses = min(missCap, s.misses + passed / missEvery)
            s.finds = min(findCap, s.finds + passed / findEvery)
        }
        s.at = now
        return s
    }

    static func turn(_ stored: GetLimit?, _ now: Double) -> GetTurn {
        let s = current(stored, now)
        let wait = max(s.misses >= 1 ? 0 : (1 - s.misses) * missEvery, s.finds >= 1 ? 0 : (1 - s.finds) * findEvery)
        return GetTurn(state: s, wait: UInt32(min(wait.rounded(.up), Double(UInt32.max))))
    }

    static func used(_ stored: GetLimit?, _ now: Double, _ found: Bool) -> GetLimit {
        var s = current(stored, now)
        if found { s.finds = max(0, s.finds - 1) } else { s.misses = max(0, s.misses - 1) }
        return s
    }

    static func refused(_ stored: GetLimit?, _ now: Double) -> GetLimit? {
        var s = current(stored, now)
        if let last = s.logged, s.at >= last, s.at - last < missEvery { return nil }
        s.logged = s.at
        return s
    }
}
