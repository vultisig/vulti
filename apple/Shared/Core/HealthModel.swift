// Password health of the unlocked vault (docs/APP-UI.md "Password health"):
// the core's report (`passwordHealth`) over the unlocked entries, and the
// optional breach check's replies. Memory only: nothing is stored or synced,
// and everything is dropped at lock. Never used by Get or AutoFill.
import Combine
import Foundation

@MainActor
final class HealthModel: ObservableObject {
    static let breachKey = "breachCheck"
    static let empty = PasswordHealth(logins: [], reused: 0, weak: 0, noTotp: 0, old: 0, breached: 0, unused: 0, checked: 0, atRisk: 0)

    @Published private(set) var report = HealthModel.empty
    /// Settings: the breach check (off by default). A device setting, the
    /// same in every vault on the device.
    @Published var breachCheck: Bool {
        didSet {
            defaults.set(breachCheck, forKey: Self.breachKey)
            if !breachCheck { ranges = [:] }
            recompute()
        }
    }
    /// The breach check's replies by prefix. Memory only, cleared at lock.
    private(set) var ranges: [String: String] = [:]
    private var entries: [Entry] = []
    private(set) var unlocked = false
    private var fetching: Task<Void, Never>?
    /// Bumped at lock and at each fetch; replies of an older one are dropped.
    private var generation = 0
    private let fetch: BreachCheck.Fetch
    private let now: () -> Date
    private let defaults: UserDefaults
    /// The app's subscription to its model (HealthViews.swift).
    var sub: AnyCancellable?

    init(fetch: @escaping BreachCheck.Fetch = BreachCheck.hibp, now: @escaping () -> Date = Date.init,
         defaults: UserDefaults = .standard) {
        self.fetch = fetch
        self.now = now
        self.defaults = defaults
        breachCheck = defaults.bool(forKey: Self.breachKey)
    }

    func health(of id: String) -> LoginHealth? { report.logins.first { $0.id == id } }
    private var usage: [UsageRecord] = []

    /// New contents of the unlocked vault, or `unlocked: false` at lock.
    /// `usage`: the vault's use history records (SPEC.md 6.28), for each login's uses and the unused ones.
    func update(_ entries: [Entry], unlocked: Bool, usage: [UsageRecord] = []) {
        self.unlocked = unlocked
        self.usage = usage
        guard unlocked else {
            generation += 1
            fetching?.cancel()
            fetching = nil
            ranges = [:]
            self.entries = []
            report = Self.empty
            return
        }
        self.entries = entries
        recompute()
    }

    /// Waits for a breach check in flight (the harness).
    func settle() async { await fetching?.value }

    private func analyse() {
        report = passwordHealth(entries: entries, now: UInt64(now().timeIntervalSince1970), ranges: ranges, usage: usage)
    }

    private func recompute() {
        analyse()
        guard breachCheck, unlocked, fetching == nil else { return }
        let missing = breachPrefixes(entries: entries).filter { ranges[$0] == nil }
        guard !missing.isEmpty else { return }
        generation += 1
        let gen = generation
        let fetch = self.fetch
        fetching = Task { [weak self] in
            let got = await BreachCheck.ranges(missing, fetch: fetch)
            guard let self, gen == self.generation else { return }
            self.fetching = nil
            // Failures are quiet: what came back counts; the rest is asked
            // for again at the next change.
            guard self.unlocked, self.breachCheck else { return }
            self.ranges.merge(got) { a, _ in a }
            self.analyse()
        }
    }
}

/// What changing the reused and weak passwords comes to (the Mac's page).
struct HealthPlan: Equatable {
    /// Logins whose password is also on another login.
    let reusedLogins: Int
    /// How many different passwords those logins share.
    let reusedPasswords: Int
    let weak: Int
    /// Reused or weak, each login once.
    let toChange: Int

    /// Minutes per login: by hand (find the setting, sign in, change it,
    /// save it in Vulti), and with an agent (its time, mostly unattended).
    static let byHandMinutes = 4
    static let agentMinutes = 2

    init(_ r: PasswordHealth, passwords: [String: String]) {
        let reused = r.logins.filter { $0.reused > 0 }
        reusedLogins = reused.count
        reusedPasswords = Set(reused.compactMap { passwords[$0.id] }).count
        weak = r.logins.filter { $0.weak != nil }.count
        toChange = r.logins.filter { $0.reused > 0 || $0.weak != nil }.count
    }

    var byHand: String { Self.duration(toChange * Self.byHandMinutes) }
    var withAgent: String { Self.duration(toChange * Self.agentMinutes) }

    static func duration(_ minutes: Int) -> String {
        if minutes < 60 { return minutes == 1 ? "1 minute" : "\(minutes) minutes" }
        let h = minutes / 60, m = minutes % 60
        let hours = h == 1 ? "1 hour" : "\(h) hours"
        return m == 0 ? hours : "\(hours) \(m) min"
    }
}
