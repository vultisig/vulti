// Who has joined a run that pairs the vault's devices so far (setup, Add
// device, Export emergency key, Rename vault), for the joining steps
// (docs/APP-UI.md "Joining"). Every device taking part keeps one:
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
    /// The devices taking part, in id order, when not 1 to `devices` (a
    /// vault whose ids are 1 and 3).
    var members: [UInt8] = []
    /// Names to show before a device joins: the vault's own devices in a
    /// run that needs all of them (Export emergency key, Rename vault).
    /// Never set in Add device, whose lost device's name is not shown.
    var known: [UInt8: String] = [:]
    /// The new device, while the vault's records come in from the host:
    /// how many of the parts have arrived. Nil from a host that sends no
    /// count, and once the run is complete.
    var received: Received?

    struct Received: Equatable, Sendable {
        var got: Int
        var of: Int
    }

    /// The steps of a run that needs every device of the vault: its
    /// devices, by the names it keeps.
    static func pairing(_ stored: StoredVault) -> JoinProgress {
        let ids = stored.deviceIds
        return JoinProgress(devices: ids.count, members: ids, known: stored.names.all)
    }

    private var order: [UInt8] { members.isEmpty ? Array(1...UInt8(devices)) : members }

    /// Every device taking part has joined: the rest of the run is under way.
    func allJoined() -> JoinProgress {
        var p = self
        for id in order where p.joined[id] == nil { p.joined[id] = known[id] ?? DeviceNames.fallback }
        return p
    }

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
        p.received = nil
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
        let run = JoinRun(joined: Data(joined.keys), known: Data(known.keys), newcomer: newcomer, complete: complete,
                          members: Data(members), devices: UInt8(clamping: devices),
                          received: received.map { JoinParts(got: UInt32(clamping: $0.got), of: UInt32(clamping: $0.of)) })
        return (RustCore.joins ? joinSteps(run: run) : JoinBefore.steps(run)).map { s in
            let title: String, detail: String, state: Step.State
            switch s.title {
            case .name: title = DeviceNames.display(joined[s.device] ?? known[s.device] ?? DeviceNames.fallback)
            case .new: title = tr("New device")
            case .place(let i): title = i == 0 ? tr("First device") : i == 1 ? tr("Second device") : tr("Third device")
            }
            switch s.detail {
            case .joined: detail = tr("Joined")
            case .added: detail = tr("Added")
            case .waiting: detail = tr("Waiting to join")
            case .receiving(let got, let of): detail = tr("Receiving the vault, part {0} of {1}", Int(got), Int(of))
            case .keyPieces: detail = tr("Receiving its key pieces")
            case .nothing: detail = ""
            }
            switch s.state {
            case .done: state = .done
            case .now: state = .now
            case .next: state = .next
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
        if RustCore.joins { return deviceNames(sent: d.compactMapValues { $0 as? String }) }
        var out: [UInt8: String] = [:]
        for (k, v) in d {
            guard let id = UInt8(k), (1...3).contains(id), let n = DeviceNames.clean(v as? String) else { continue }
            out[id] = n
        }
        return out
    }
}

/// The steps as they were worked out here, for `RustCore.joins` off.
enum JoinBefore {
    static func steps(_ run: JoinRun) -> [JoinStep] {
        let members = run.members.isEmpty ? Array(1...run.devices) : Array(run.members)
        let order = members.filter { $0 != run.newcomer } + (run.newcomer.map { [$0] } ?? [])
        var current = false
        return order.enumerated().map { i, id in
            let isNew = id == run.newcomer
            let joined = run.joined.contains(id)
            let done = joined && (!isNew || run.complete)
            let state: JoinState = done ? .done : (current ? .next : .now)
            if !done { current = true }
            let title: JoinTitle = joined || run.known.contains(id) ? .name : isNew ? .new : .place(place: UInt8(min(i, 2)))
            let detail: JoinDetail
            switch state {
            case .done: detail = isNew ? .added : .joined
            case .now:
                if !joined { detail = .waiting }
                else if isNew, let r = run.received { detail = .receiving(got: r.got, of: r.of) }
                else { detail = .keyPieces }
            case .next: detail = .nothing
            }
            return JoinStep(device: id, state: state, title: title, detail: detail)
        }
    }
}
