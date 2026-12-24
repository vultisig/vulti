// Auto-lock (docs/APP-UI.md "Lock"): when an idle vault locks, and what it
// waits for. No devices, no network. The same answers as the Android engine
// test's (Units.kt).
import Foundation

enum AutoLockTest {
    static func run() {
        print("-- auto-lock")
        let m: TimeInterval = 60
        func due(_ idle: TimeInterval, flow: Bool = false, ask: Bool = false) -> Bool { AutoLock.due(idle: idle, flow: flow, ask: ask) }
        check(!due(15 * m) && due(15 * m + 1), "auto-lock: after 15 idle minutes")
        check(!due(60 * m, flow: true) && !due(60 * m, flow: true, ask: true), "auto-lock waits for a pair, a share or a sync until it is over")
        check(!due(25 * m, ask: true) && due(25 * m + 1, ask: true), "auto-lock waits for an ask, at most 10 minutes more")
        check(AutoLock.ask == LoginAsks.lifetime, "as long as a bot's ask for logins stays open")
    }
}
