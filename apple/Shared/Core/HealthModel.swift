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

    @Published private(set) var report = HealthModel.empty {
        didSet { byLogin = Dictionary(report.logins.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a }) }
    }
    /// The breach check is on but some passwords' replies never came (offline,
    /// or Have I Been Pwned failed): the report is not an all-clear for them.
    /// Health says so, with Try again (`retryBreachCheck`).
    @Published private(set) var breachIncomplete = false
    /// The report's logins by id, for each login's page.
    private var byLogin: [String: LoginHealth] = [:]
    /// The reused logins, one group per shared password: the largest group
    /// first, each in the report's order (busiest first).
    private(set) var reuseGroups: [[Entry]] = []
    /// The other logins with `id`'s password, in its group's order.
    func sharesWith(_ id: String) -> [Entry] {
        reuseGroups.first { g in g.contains { $0.id == id } }?.filter { $0.id != id } ?? []
    }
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

    func health(of id: String) -> LoginHealth? { byLogin[id] }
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
            ShareOps.breachRanges = [:]
            breachIncomplete = false
            self.entries = []
            reuseGroups = []
            report = Self.empty
            return
        }
        self.entries = entries
        recompute()
    }

    /// Waits for a breach check in flight (the harness).
    func settle() async { await fetching?.value }

    private func analyse() {
        let r = passwordHealth(entries: entries, now: UInt64(now().timeIntervalSince1970), ranges: ranges, usage: usage)
        // A bot on Ask first gets health lines that count breaches the same way.
        ShareOps.breachRanges = ranges
        let byId = Dictionary(entries.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        // By bytes, as the core counts: two Swift strings are equal when they only look the same.
        var groups: [Data: [Entry]] = [:]
        var order: [Data] = []
        for h in r.logins where h.reused > 0 {
            guard let e = byId[h.id] else { continue }
            let k = Data(e.password.utf8)
            if groups[k] == nil { order.append(k) }
            groups[k, default: []].append(e)
        }
        // Stable: equal sizes keep the order their busiest login has.
        reuseGroups = order.enumerated().map { ($0.offset, groups[$0.element]!) }
            .sorted { $0.1.count != $1.1.count ? $0.1.count > $1.1.count : $0.0 < $1.0 }.map(\.1)
        report = r
    }

    /// Asks again for the replies a breach check is missing.
    func retryBreachCheck() { recompute() }

    private func recompute() {
        analyse()
        guard breachCheck, unlocked else { breachIncomplete = false; return }
        guard fetching == nil else { return }
        let missing = breachPrefixes(entries: entries).filter { ranges[$0] == nil }
        breachIncomplete = false
        guard !missing.isEmpty else { return }
        generation += 1
        let gen = generation
        let fetch = self.fetch
        fetching = Task { [weak self] in
            let got = await BreachCheck.ranges(missing, fetch: fetch)
            guard let self, gen == self.generation else { return }
            self.fetching = nil
            // What came back counts; the rest is asked for again at the
            // next change or Try again, and Health says the check is incomplete.
            guard self.unlocked, self.breachCheck else { return }
            self.ranges.merge(got) { a, _ in a }
            self.breachIncomplete = missing.contains { self.ranges[$0] == nil }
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
        reusedPasswords = Set(reused.compactMap { passwords[$0.id].map { Data($0.utf8) } }).count
        weak = r.logins.filter { $0.weak != nil }.count
        toChange = r.logins.filter { $0.reused > 0 || $0.weak != nil }.count
    }

    var byHand: String { Self.duration(toChange * Self.byHandMinutes) }
    var withAgent: String { Self.duration(toChange * Self.agentMinutes) }

    static func duration(_ minutes: Int) -> String {
        if minutes < 60 { return trn(minutes, "{0} minutes") }
        let h = minutes / 60, m = minutes % 60
        let hours = trn(h, "{0} hours")
        return m == 0 ? hours : hours + " " + tr("{0} min", m)
    }
}
