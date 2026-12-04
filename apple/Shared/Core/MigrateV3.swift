// The one-shot migration of the owner's vault to version 3, post-quantum
// (docs/PQ-HYBRID.md 8). One vault predates version 3, with three devices:
// it migrates once, its owner confirms it worked, and this file goes, with
// every version 1 path.
//
// The host is unlocked; its two other devices scan its QR in turn, as for
// an emergency key export. Then:
// 1. Each guest sends the records of the old log the host lacks, so
//    nothing saved on one device alone is left behind.
// 2. The host migrates (`UnlockedVault.migrateToV3`): new shares for 1, 2
//    and 3, a new vault and decoy vault, every record sealed again.
// 3. Each guest gets the new vault, decoy vault, both logs and its own
//    share, and answers with the vault key it reads from them.
// 4. The guests save on the host's word, then the host. Until then nothing
//    is written anywhere; a failure leaves every device on the old vault.
import Foundation

enum MigrateV3 {
    /// Tests only: three-device setup makes a version 1 vault, to migrate.
    nonisolated(unsafe) static var setUpVersion1 = false

    /// The vault this device can migrate: the real vault, version 1, with
    /// devices 1, 2 and 3.
    static func can(_ stored: StoredVault) -> Bool {
        !stored.isDecoy && !stored.share.isV3() && stored.deviceIds == [1, 2, 3]
    }

    /// Sends `parts` as `part` messages, then `parts_done`.
    static func send(_ parts: [Data], which: String, on ch: SecureChannel) throws {
        for p in parts { try ch.send(["t": "part", "which": which, "part": Wire.b64(p)]) }
        try ch.send(["t": "parts_done", "which": which])
    }

    /// The parts `send` sent for `which`.
    static func receive(_ which: String, on ch: SecureChannel) async throws -> [Data] {
        var out: [Data] = []
        while true {
            let m = try await ch.next { ["part", "parts_done"].contains($0.t) }
            guard m["which"] as? String == which else { throw ProtocolError.mismatch("parts") }
            if m.t == "parts_done" { return out }
            out.append(try m.bytes("part"))
        }
    }

    /// A log made of the delta parts of another (`deltaPartsFor` an empty summary).
    static func log(_ parts: [Data], of vault: Vault) throws -> VaultLog {
        let log = VaultLog()
        for p in parts { _ = try log.apply(vault: vault, delta: p) }
        return log
    }

    static func parts(_ log: VaultLog) throws -> [Data] {
        try log.deltaPartsFor(theirSummary: VaultLog().summary(), maxBytes: UInt64(Wire.maxFrame / 2))
    }

    /// The host: `stored` open in `unlocked`. Returns the vault as saved.
    static func host(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, unlocked: UnlockedVault,
                     store: VaultStore, name: String,
                     showQR: (_ step: UInt8, _ qr: String) -> Void,
                     working: @escaping @Sendable () -> Void = {}) async throws -> StoredVault {
        guard can(stored) else { throw ProtocolError.unexpected("this vault does not migrate") }
        var guests: [(id: UInt8, ch: SecureChannel)] = []
        var offer: HostServer.Offer?
        let abort = Abort(server: server)
        do {
            let h = stored.deviceId
            let challenge = try stored.vault.unlockChallenge()
            for step in UInt8(1) ... 2 {
                let o = try server.offer(.unlock, identity: identity, allowedPeers: stored.peers(except: h))
                offer = o
                abort.offer = o
                showQR(step, try server.qrText(o, vaultName: stored.name))
                let ch = try await o.accept()
                offer = nil
                abort.offer = nil
                abort.add(ch)
                guard let id = stored.roster.id(of: ch.session.peerIdentity()), id != h,
                      stored.deviceIds.contains(id) else {
                    ch.fail("unknown device")
                    throw VultiError.UnknownDevice
                }
                guard !guests.contains(where: { $0.id == id }) else {
                    ch.fail("scan with the third device")
                    throw EmergencyError.sameDevice
                }
                guests.append((id, ch))
                try ch.send(["t": "migrate_request", "challenge": Wire.b64(challenge), "host": name,
                             "summary": Wire.b64(try stored.log.summary())])
            }
            working()

            // 1. What the guests hold that this device lacks.
            for g in guests {
                for p in try await receive("missing", on: g.ch) { _ = try stored.log.apply(vault: stored.vault, delta: p) }
            }

            // 2. Migrate.
            let decoy = stored.decoySlot.flatMap { try? store.load($0, name: stored.name) }
            let m = try unlocked.migrateToV3(vault: stored.vault, log: stored.log, decoy: decoy?.vault,
                                             decoyLog: decoy?.log, share: stored.share)
            guard let mine = m.shares[h] else { throw ProtocolError.mismatch("shares") }
            let vaultKey = mine.vaultPublicKey()

            // 3. Each guest's part.
            let logParts = try parts(m.log)
            let decoyParts = try m.decoyLog.map(parts) ?? []
            for g in guests {
                guard let share = m.shares[g.id] else { throw ProtocolError.mismatch("shares") }
                var msg: JSON = ["t": "migrate_vault", "vault": Wire.b64(try m.vault.toBytes()),
                                 "share": Wire.b64(try share.toBytes())]
                if let d = m.decoy { msg["decoy"] = Wire.b64(try d.toBytes()) }
                try g.ch.send(msg)
                try send(logParts, which: "log", on: g.ch)
                try send(decoyParts, which: "decoy", on: g.ch)
            }
            for g in guests {
                guard try await g.ch.next("migrate_ready").bytes("vault_key") == vaultKey else {
                    throw ProtocolError.mismatch("vault key")
                }
            }

            // 4. The guests save, then this device.
            for g in guests { try g.ch.send(["t": "migrate_commit"]) }
            for g in guests { _ = try await g.ch.next("saved") }
            let saved = try store.migrated(stored, vault: m.vault, log: m.log, share: mine,
                                           decoy: m.decoy, decoyLog: m.decoyLog)
            for g in guests { try g.ch.send(["t": "done"]) }
            guests.forEach { $0.ch.closeSoon() }
            Log.net("migrate: version 3, \(m.dropped) records left behind")
            return saved
        } catch {
            if let offer { server.withdraw(offer) }
            let reason = error.reason
            guests.forEach { $0.ch.fail(reason) }
            throw error
        }
    }

    struct Hooks: Sendable {
        let store: VaultStore
        let migrating: @Sendable (_ hostName: String) -> Void
    }

    /// One of the other two devices, after `migrate_request` from `h` (its
    /// challenge already checked against `stored`).
    static func take(_ ch: SecureChannel, stored: StoredVault, host h: UInt8, request: JSON,
                     _ hooks: Hooks) async throws {
        let me = stored.deviceId
        guard h != me, can(stored) else { throw ProtocolError.unexpected("migrate_request") }
        hooks.migrating(DeviceNames.clean(request["host"] as? String) ?? stored.names[h] ?? DeviceNames.fallback)

        // 1. The records the host lacks.
        let missing = try stored.log.deltaPartsFor(theirSummary: try request.bytes("summary"),
                                                   maxBytes: UInt64(Wire.maxFrame / 2))
        try send(missing, which: "missing", on: ch)

        // 3. The new vault, read and checked; nothing saved yet.
        let m = try await ch.next("migrate_vault")
        let vault = try Vault.fromBytes(bytes: try m.bytes("vault"))
        let share = try KeyShare.fromBytes(bytes: try m.bytes("share"))
        let decoy = try m["decoy"].map { _ in try Vault.fromBytes(bytes: try m.bytes("decoy")) }
        let log = try log(try await receive("log", on: ch), of: vault)
        let decoyParts = try await receive("decoy", on: ch)
        let decoyLog = try decoy.map { try Self.log(decoyParts, of: $0) }
        guard vault.isV3(), share.isV3(), share.deviceId() == me, [UInt8](share.members()) == [1, 2, 3] else {
            throw ProtocolError.mismatch("migration")
        }
        try ch.send(["t": "migrate_ready", "vault_key": Wire.b64(share.vaultPublicKey())])

        // 4. Save on the host's word.
        _ = try await ch.next("migrate_commit")
        _ = try hooks.store.migrated(stored, vault: vault, log: log, share: share, decoy: decoy, decoyLog: decoyLog)
        try ch.send(["t": "saved"])
        _ = try await ch.next("done")
        ch.close()
    }
}

extension VaultStore {
    /// The migration's result in place of the vault (`MigrateV3`): the new
    /// vault, its log and this device's new share in its slot, the new
    /// decoy vault and its log in the decoy's slot. A main vault stays the
    /// main vault, as the new one; its quick store goes, and the next
    /// unlock rebuilds it.
    func migrated(_ v: StoredVault, vault: Vault, log: VaultLog, share: KeyShare, decoy: Vault?,
                  decoyLog: VaultLog?) throws -> StoredVault {
        let wasMain = isMain(v.vault)
        var real = v
        real.vault = vault
        real.log = log
        real.share = share
        real.keyCheck = KeyCheckFlag()
        real.spareCheck = KeyCheckFlag()
        try save(real)
        if let slot = v.decoySlot, var d = try load(slot, name: v.name) {
            if let decoy { d.vault = decoy }
            d.log = decoyLog ?? VaultLog()
            d.share = share
            try save(d)
        }
        if wasMain { try setMain(real) }
        return real
    }
}
