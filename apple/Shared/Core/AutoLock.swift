// When an unlocked vault locks by itself (docs/APP-UI.md "Lock"), the same
// rule on every device; Android's, Windows' and Linux's is engine/AutoLock.kt.
import Foundation

enum AutoLock {
    /// Idle this long (seconds), an unlocked vault locks: the same on every
    /// device, with no setting.
    static let after: TimeInterval = 15 * 60

    /// How much longer than that an ask on screen holds it off, whoever asks
    /// and however often: a bot's ask for logins stays open this long, and
    /// the next one must not keep an unattended vault open for ever.
    static let ask: TimeInterval = 10 * 60

    /// Whether a vault idle for `idle` seconds locks now. `flow`: in the
    /// middle of something with another device (a pair, a share, a sync
    /// moving data); `ask`: another device, a member or a bot waits for an
    /// answer here.
    static func due(idle: TimeInterval, flow: Bool, ask waiting: Bool) -> Bool {
        !flow && idle > (waiting ? after + ask : after)
    }
}
