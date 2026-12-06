// Who has joined a setup or Add device run so far, for the joining
// steps (docs/APP-UI.md "Joining"). Every device taking part keeps one:
// it learns the others' names from `assigned` and `roster`
// (docs/APP-PROTOCOL.md). Names are optional on the wire; older apps send
// none and the steps show the fallback name.
import Foundation

struct JoinProgress: Equatable, Sendable {
    /// The devices that have joined, by id, with their names.
    var joined: [UInt8: String] = [:]
    /// Add device: the new device's id. Its lines fill in only once the
    /// key pieces are handed out (`complete`).
    var newcomer: UInt8?
    var complete = false
    /// The vault's devices: 3, or 2 for a two-device setup (then the
    /// run has two steps).
    var devices = 3

    /// A line is filled when both ends have joined, and for the new
    /// device's lines when the run is complete.
    func edge(_ a: UInt8, _ b: UInt8) -> Bool {
        guard joined[a] != nil, joined[b] != nil else { return false }
        if let n = newcomer, a == n || b == n { return complete }
        return true
    }

    func with(_ id: UInt8, _ name: String?) -> JoinProgress {
        var p = self
        p.joined[id] = DeviceNames.clean(name) ?? p.joined[id] ?? DeviceNames.fallback
        return p
    }

    func merging(_ names: [UInt8: String]) -> JoinProgress {
        var p = self
        for (id, n) in names { p.joined[id] = n }
        return p
    }

    /// The names other devices actually sent, to keep in the vault's
    /// `NameBook` (a fallback name is not one).
    func heard(except me: UInt8) -> [UInt8: String] {
        joined.filter { $0.key != me && $0.value != DeviceNames.fallback }
    }

    func completed() -> JoinProgress {
        var p = self
        p.complete = true
        return p
    }

    /// One step of the run as the joining screens list it: a device.
    struct Step: Equatable, Sendable {
        enum State: Equatable, Sendable { case done, now, next }
        var title: String
        var detail: String
        var state: State
    }

    /// The run as steps, one per device: the vault's devices in id order,
    /// a new device (Add device) last. A device is done once it has joined
    /// (the new one once its key pieces are handed out); the first that is
    /// not is the step under way. Before it joins a device goes by its
    /// place ("Second device"), or "New device", so a lost device's name
    /// is never shown.
    var steps: [Step] {
        let order = (1...UInt8(devices)).filter { $0 != newcomer } + (newcomer.map { [$0] } ?? [])
        let places = ["First device", "Second device", "Third device"]
        var current = false
        return order.enumerated().map { i, id in
            let isNew = id == newcomer
            let name = joined[id]
            let done = name != nil && (!isNew || complete)
            let state: Step.State = done ? .done : (current ? .next : .now)
            if !done { current = true }
            let title = name ?? (isNew ? "New device" : places[min(i, 2)])
            let detail: String
            switch state {
            case .done: detail = isNew ? "Added" : "Joined"
            case .now: detail = name != nil ? "Receiving its key pieces" : "Waiting to join"
            case .next: detail = ""
            }
            return Step(title: title, detail: detail, state: state)
        }
    }

    /// Steps done, for the progress bar.
    var stepsDone: Int { steps.filter { $0.state == .done }.count }

    /// `"names"` on the wire: `{"1": "Mac", ...}`.
    static func wire(_ names: [UInt8: String]) -> [String: String] {
        Dictionary(uniqueKeysWithValues: names.map { (String($0.key), $0.value) })
    }

    /// Ids 1 to 3 only, each name cleaned; anything else is dropped.
    static func parse(_ any: Any?) -> [UInt8: String] {
        guard let d = any as? [String: Any] else { return [:] }
        var out: [UInt8: String] = [:]
        for (k, v) in d {
            guard let id = UInt8(k), (1...3).contains(id), let n = DeviceNames.clean(v as? String) else { continue }
            out[id] = n
        }
        return out
    }
}
