// A rate limit on locked lookups (Get on the home screen, AutoFill, the
// browser): someone who can pass the device check on one device must not be
// able to try site after site against the quick store.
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
        seconds < 90 ? "Too many tries. Wait a minute."
                     : "Too many tries. Wait \(Int((Double(seconds) / 60).rounded(.up))) minutes."
    }
}

final class GetThrottle: @unchecked Sendable {
    static let account = "get.throttle"
    static let missCap = 5.0, missEvery = 600.0
    static let findCap = 30.0, findEvery = 120.0

    private struct State: Codable {
        var misses = GetThrottle.missCap
        var finds = GetThrottle.findCap
        /// Boot-clock seconds when the allowances were last brought up to date.
        var at = 0.0
        /// Boot-clock seconds when a refusal was last put in the activity box.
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

    /// The allowances as of now. A boot clock that went backwards is a
    /// restart: nothing is refilled for the time before it.
    private func current() -> State {
        let now = clock()
        guard let d = secrets.get(Self.account), var s = try? JSONDecoder().decode(State.self, from: d) else {
            return State(at: now)
        }
        let passed = max(0, now - s.at)
        if now >= s.at {
            s.misses = min(Self.missCap, s.misses + passed / Self.missEvery)
            s.finds = min(Self.findCap, s.finds + passed / Self.findEvery)
        }
        s.at = now
        return s
    }

    private func store(_ s: State) {
        if let d = try? JSONEncoder().encode(s) { try? secrets.set(Self.account, d) }
    }

    /// Throws `GetThrottled` if a lookup may not run now. Call before the
    /// user check.
    func check() throws {
        try lock.withLock {
            let s = current()
            // Saved, so a restart cannot be used to refill.
            store(s)
            let wait = max(s.misses >= 1 ? 0 : (1 - s.misses) * Self.missEvery,
                           s.finds >= 1 ? 0 : (1 - s.finds) * Self.findEvery)
            if wait > 0 { throw GetThrottled(seconds: Int(wait.rounded(.up))) }
        }
    }

    /// After a refusal: whether to record it in the activity box. At most
    /// one per 10 minutes, so tapping Get over and over cannot push the
    /// older events out of the box.
    func shouldLogRefusal() -> Bool {
        lock.withLock {
            var s = current()
            if let last = s.logged, s.at >= last, s.at - last < Self.missEvery { return false }
            s.logged = s.at
            store(s)
            return true
        }
    }

    /// Whether a lookup would be refused now.
    var isRefused: Bool { (try? check()) == nil }

    /// After a lookup: it found something, or nothing.
    func record(found: Bool) {
        lock.withLock {
            var s = current()
            if found { s.finds = max(0, s.finds - 1) } else { s.misses = max(0, s.misses - 1) }
            store(s)
        }
    }
}
