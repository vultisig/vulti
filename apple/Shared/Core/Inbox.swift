// The Inbox (docs/APP-UI.md "Inbox"): what waits on this device, in two
// parts. Vault: saves made while locked that have not joined the vault yet.
// Drops: files handed over from another device, and the ones dropped here
// that nobody has taken yet. One user check opens both.
import Foundation

/// A drop for this device, its ticket opened: the name and the key are
/// only in memory, while the Inbox is up.
struct InboxFile: Identifiable, Sendable {
    let ticket: DropTicket
    /// Where it is kept: the vault's own drops, or the ones with the owner of shared logins.
    let hub: DropHub
    var id: String { ticket.file.blob }
}

/// A drop this device made that no other device has taken yet. Its name
/// is not known here any more: only another device's ticket has it.
struct InboxSent: Identifiable, Sendable, Equatable {
    let id: String
    let size: UInt64
    let at: Date
    let hub: DropHub
    /// The member it was dropped to, by id; "" for this vault's own devices or the owner.
    let with: String

    static func == (a: InboxSent, b: InboxSent) -> Bool { a.id == b.id }
}

struct InboxList: Identifiable, Sendable {
    let id = UUID()
    /// Saves waiting to join the vault.
    let vault: UnsyncedList
    /// Files from other devices, newest first.
    var files: [InboxFile]
    /// Dropped here, not taken yet, newest first.
    var sent: [InboxSent]
}

extension QuickTier {
    /// The Inbox: one user check, then each note and each ticket is opened
    /// with the device key. `hubs`: the vault's own drops, and a member's
    /// with the owner; none where there are no drops (the decoy).
    func inbox(main: SharedContainer, hubs: [DropHub]) async throws -> InboxList {
        let grant = try await auth.authenticate(reason: "Open your Inbox")
        defer { grant.invalidate() }
        let k = key.provider(grant)
        let own = try key.publicKey()
        let mine = main.unsynced(key: k, ownKey: own)
        let theirs = main.member.unsynced(key: k, ownKey: own, shared: true, limit: UnsyncedChange.maxListed - mine.changes.count)
        var files: [InboxFile] = [], sent: [InboxSent] = []
        for hub in hubs {
            for d in hub.store.all() {
                if d.mine {
                    sent.append(InboxSent(id: d.id, size: d.size, at: Date(timeIntervalSince1970: TimeInterval(d.at)), hub: hub, with: d.with))
                } else if let t = try? hub.store.ticket(d.id, key: k, ownKey: own) {
                    files.append(InboxFile(ticket: t, hub: hub))
                }
            }
        }
        return InboxList(vault: UnsyncedList(changes: mine.changes + theirs.changes, more: mine.more + theirs.more),
                         files: files.sorted { $0.ticket.at > $1.ticket.at }, sent: sent.sorted { $0.at > $1.at })
    }
}

extension DropHub {
    /// How much of a drop is on this device, 0 to 1.
    func progress(_ id: String) -> Double {
        guard let d = store.get(id) else { return 0 }
        if d.have { return 1 }
        let held = store.held(id, size: d.size)
        return held.isEmpty ? 0 : Double(held.filter { $0 }.count) / Double(held.count)
    }

    /// Writes a drop's file, decrypted, to `url`, taking from another
    /// device what is not here yet. Only where the user asked for the file.
    func write(_ ticket: DropTicket, to url: URL) async throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        guard FileManager.default.createFile(atPath: url.path, contents: nil,
                                             attributes: [.protectionKey: FileProtectionType.complete]) else {
            throw StorageError(message: "Could not write the file")
        }
        let out = try FileHandle(forWritingTo: url)
        defer { try? out.close() }
        for i in 0..<fileChunkCount(size: ticket.file.size) {
            try out.write(contentsOf: try await read(ticket, index: i))
        }
    }

    /// A whole drop in memory (for a file small enough for the vault).
    func data(_ ticket: DropTicket) async throws -> Data {
        var all = Data()
        for i in 0..<fileChunkCount(size: ticket.file.size) { all.append(try await read(ticket, index: i)) }
        return all
    }
}
