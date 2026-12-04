// The emergency key (docs/APP-PROTOCOL.md "The emergency key"): a fourth
// key share, id 4, kept offline as a QR under a passphrase or as a
// picture with no passphrase (PictureCodec.swift). Export needs
// every device of the vault (three, or two in a two-device vault): they
// reshare to their ids and 4, so the previous
// key (if any) stops working everywhere. With the key, one device opens the
// vault on its own and can add new devices. UI-free, like setup.
import Foundation

enum EmergencyError: Error, LocalizedError, Equatable {
    case wrongPassphrase
    /// Replaced by a later export or by Add device, or another vault's key.
    case replaced
    /// The second QR was scanned by the device that scanned the first.
    case sameDevice
    /// The passphrase is the vault's name, or too short.
    case passphrase(String)
    /// The chosen image holds no key (or is not an image).
    case noKeyInPicture
    /// The check of a two-device key: the key read back is not this vault's.
    case notThisVault
    /// The picture chosen for the key can't hold it through a print (too
    /// dark, or fine repeating lines): pick another, or one from the gallery.
    case pictureCantHold

    var errorDescription: String? {
        switch self {
        case .pictureCantHold: return "This picture can't hold the key. Try another, or pick one below"
        case .wrongPassphrase: return "Wrong passphrase"
        case .replaced: return "This key no longer opens the vault"
        case .sameDevice: return "Scan with your third device"
        case .notThisVault: return "That isn't this vault's key"
        case .passphrase(let why): return why
        case .noKeyInPicture: return "This picture doesn't open a vault"
        }
    }
}

/// What Export emergency key makes: a QR under a passphrase, or a picture.
enum EmergencyForm: Equatable, Sendable {
    case qr(passphrase: String)
    case picture
}

/// The key just exported, in the form asked for.
enum EmergencyExport {
    case qr(String)
    /// The hidden picture key: the user picks or uploads the picture it
    /// goes in next (docs/APP-UI.md "Export emergency key").
    case picture(HiddenPicture)

    /// The key as the host hands it to the devices that took part, in its
    /// `done` (docs/APP-PROTOCOL.md "Exporting"), so they show it too. A
    /// picture key is shown on the host only: nil.
    var wire: JSON? {
        switch self {
        case .qr(let text): return ["qr": text]
        case .picture: return nil
        }
    }

    /// The key in a host's `done`; nil from a host that sends none (a
    /// picture key, or an older host's drawn picture).
    init?(wire: Any?) throws {
        guard let k = wire as? JSON else {
            if wire == nil { return nil }
            throw ProtocolError.malformed("key")
        }
        if let text = k["qr"] as? String, isEmergencyKey(text: text) {
            self = .qr(text)
        } else if k["picture"] != nil {
            return nil
        } else {
            throw ProtocolError.malformed("key")
        }
    }
}

enum EmergencyKeys {
    static var minLength: Int { Int(minPassphraseLength()) }

    /// Why `passphrase` cannot protect the key of the vault `name`, or nil.
    static func problem(_ passphrase: String, name: String) -> String? {
        if passphrase.trimmingCharacters(in: .whitespacesAndNewlines).count < minLength {
            return "At least \(minLength) characters"
        }
        if let a = try? normalizeVaultName(name: passphrase), let b = try? normalizeVaultName(name: name), a == b {
            return "Use something other than the vault's name"
        }
        return nil
    }

    /// The QR text a real export shows, or in the decoy vault the same kind
    /// of text holding a share of nothing.
    /// `v3`: the vault is version 3, whose key is longer (the decoy's too).
    static func seal(_ share: KeyShare?, decoyEpoch: UInt32, v3: Bool = false, passphrase: String,
                     name: String) throws -> String {
        if let why = problem(passphrase, name: name) { throw EmergencyError.passphrase(why) }
        if let share { return try sealEmergencyKey(share: share, passphrase: passphrase, vaultName: name) }
        return try decoyEmergencyKey(epoch: decoyEpoch, passphrase: passphrase, vaultName: name, v3: v3)
    }

    /// A one-device vault's code: share 4 and share 5 sealed under the
    /// picture's key (`spare`), so the code and the picture restore with no
    /// device; in the decoy vault, a code of the same length holding nothing.
    static func sealCode(_ share: KeyShare?, spare: Data?, decoyEpoch: UInt32, passphrase: String, name: String) throws -> String {
        if let why = problem(passphrase, name: name) { throw EmergencyError.passphrase(why) }
        if let share, let spare {
            return try sealEmergencyCode(share: share, spare: spare, passphrase: passphrase, vaultName: name)
        }
        return try decoyEmergencyCode(epoch: decoyEpoch, passphrase: passphrase, vaultName: name)
    }

    /// What the decoy vault sends where a real export sends a sealed share:
    /// random bytes of the same length (format 1).
    static func decoySealed(v3: Bool) -> Data {
        emergencyDecoySealed(v3: v3)
    }

    /// The key in a picture the user chose (any image file), with no
    /// passphrase. One message for every image that holds no key.
    static func open(picture data: Data) throws -> EmergencyKey {
        guard let px = PictureCodec.rgba(from: data) else { throw EmergencyError.noKeyInPicture }
        do { return try EmergencyKey.fromPicture(rgba: px.rgba, width: UInt32(px.width), height: UInt32(px.height)) }
        catch { throw EmergencyError.noKeyInPicture }
    }

    /// Step 1 of recovering: the passphrase opens the key, before any
    /// device key is used.
    static func open(_ text: String, passphrase: String) throws -> EmergencyKey {
        do { return try EmergencyKey.open(text: text, passphrase: passphrase) } catch VultiError.Other {
            throw EmergencyError.wrongPassphrase
        }
    }

    /// Step 3 and 4: the key's share for the vault found for the typed name
    /// (real or decoy), and that vault unlocked with it and this device's
    /// share, here alone.
    static func unlock(_ stored: StoredVault, with key: EmergencyKey) throws -> (UnlockedVault, KeyShare) {
        let emergency: KeyShare
        do { emergency = try key.shareFor(own: stored.share) } catch VultiError.StaleShare {
            throw EmergencyError.replaced
        }
        let challenge = try stored.vault.unlockChallenge()
        let unlocked = try stored.vault.unlock(publicShares: try stored.share.publicShares(),
                                               partials: [try stored.share.partialUnlock(challenge: challenge),
                                                          try emergency.partialUnlock(challenge: challenge)])
        return (unlocked, emergency)
    }
}

/// What reading back a two-device key found (docs/APP-PROTOCOL.md "Setup
/// with two devices", the check).
struct EmergencyCheck: @unchecked Sendable {
    /// The host's share the key must open the vault with; nil in the decoy
    /// vault, whose key holds a share of nothing.
    let share: KeyShare?
    /// The decoy vault: the epoch of the key it showed.
    let decoyEpoch: UInt32
    /// The decoy vault: the picture key it showed, which seals nothing.
    var decoyPicture: HiddenPicture? = nil

    /// Throws `notThisVault` unless `key` is the key just made. In the
    /// decoy vault a code at the epoch shown, or the picture key shown,
    /// passes, so the screens match.
    func verify(_ key: EmergencyKey) throws {
        if let share {
            do { _ = try key.shareFor(own: share) } catch VultiError.StaleShare { throw EmergencyError.notThisVault }
        } else if key.isHidden() {
            guard let decoyPicture, key.isKeyOf(picture: decoyPicture) else { throw EmergencyError.notThisVault }
        } else if key.epoch() != decoyEpoch {
            throw EmergencyError.notThisVault
        }
    }
}

/// The key an export made, and how to check it.
struct EmergencyMade: @unchecked Sendable {
    let key: EmergencyExport
    /// A two-device vault: its run ends with the check.
    let check: EmergencyCheck?
}

enum EmergencyHost {
    /// Export, on the unlocked device `stored` (any device): the vault's other
    /// devices scan in turn (`showQR` step 1, and 2 with three devices),
    /// then they all reshare. Saves this device's new share (and, with two
    /// devices, the "key not checked" flag) and returns the key: its QR text,
    /// or its picture. In the decoy vault the same messages run, nothing is
    /// saved anywhere, and the key holds a share of nothing.
    static func export(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, store: VaultStore,
                       form: EmergencyForm, name: String,
                       showQR: (_ step: UInt8, _ qr: String) -> Void,
                       working: @escaping @Sendable () -> Void = {}) async throws -> EmergencyMade {
        if case .qr(let passphrase) = form, let why = EmergencyKeys.problem(passphrase, name: stored.name) {
            throw EmergencyError.passphrase(why)
        }
        var guests: [(id: UInt8, ch: SecureChannel)] = []
        var offer: HostServer.Offer?
        let abort = Abort(server: server)
        do {
            let h = stored.deviceId
            // Every device of the vault deals, to those devices and the key.
            let ids = stored.deviceIds
            guard ids.contains(h), ids.count >= 2 else { throw VultiError.UnknownDevice }
            let participants = Data(ids)
            let members = [UInt8](emergencyMembers(participants: participants))
            let challenge = try stored.vault.unlockChallenge()
            for step in 1 ... UInt8(ids.count - 1) {
                let o = try server.offer(.unlock, identity: identity, allowedPeers: stored.peers(except: h))
                offer = o
                abort.offer = o
                showQR(step, try server.qrText(o, vaultName: stored.name))
                let ch = try await o.accept()
                offer = nil
                abort.offer = nil
                abort.add(ch)
                guard let id = stored.roster.id(of: ch.session.peerIdentity()), id != h,
                      ids.contains(id) else {
                    ch.fail("unknown device")
                    throw VultiError.UnknownDevice
                }
                guard !guests.contains(where: { $0.id == id }) else {
                    ch.fail("scan with the third device")
                    throw EmergencyError.sameDevice
                }
                guests.append((id, ch))
                try ch.send(["t": "emergency_request", "challenge": Wire.b64(challenge), "host": name])
                _ = try await ch.next("emergency_ready")
            }
            working()

            // 2. Every device deals, to the devices and 4.
            let oldPublic = try stored.share.publicShares()
            for g in guests {
                try g.ch.send(["t": "emergency_deal", "public_shares": Wire.b64(oldPublic),
                               "participants": ids.map { Int($0) }])
            }
            let me = try ReshareSession(current: stored.share, participants: participants)
            var dealings: [UInt8: Data] = [h: try me.dealing()]
            // Shares by recipient, then by dealer.
            var shares: [UInt8: [UInt8: Data]] = [:]
            for r in members { shares[r] = [h: try me.shareFor(recipient: r)] }
            for g in guests {
                let m = try await g.ch.next("dealing")
                dealings[g.id] = try m.bytes("dealing")
                let theirs = try Wire.parseIdMap(m["shares"], field: "shares")
                let wanted = Set(members).subtracting([g.id])
                guard Set(theirs.keys) == wanted else { throw ProtocolError.mismatch("shares") }
                for (r, s) in theirs { shares[r]?[g.id] = s }
            }

            // 3. Each guest gets the dealings and its shares from the others.
            for g in guests {
                let forIt = (shares[g.id] ?? [:]).filter { $0.key != g.id }
                try g.ch.send(["t": "dealings", "dealings": Wire.idMap(dealings), "shares": Wire.idMap(forIt)])
            }
            for g in guests {
                guard try await g.ch.next("ready").bytes("vault_key") == stored.vaultPublicKey else {
                    throw ProtocolError.mismatch("vault key")
                }
            }
            // The decoy vault computes no share; its key opens nothing.
            var mine: KeyShare?
            var key: KeyShare?
            if !stored.isDecoy {
                let finalize = { (id: UInt8) in
                    try emergencyFinalize(deviceId: id, oldPublicShares: oldPublic, participants: participants,
                                          dealings: ordered(dealings), sharesForMe: shares[id] ?? [:])
                }
                mine = try finalize(h)
                key = try finalize(emergencyDeviceId())
                guard mine?.vaultPublicKey() == stored.vaultPublicKey else { throw ProtocolError.mismatch("vault key") }
            }
            // Sealed before anything is saved, so nothing can fail after. A
            // picture key: the key's share sealed under it, which every
            // device keeps with its own (docs/SPEC.md 6.18).
            let made: EmergencyExport
            var commit: JSON = ["t": "emergency_commit"]
            var decoyPicture: HiddenPicture?
            switch form {
            case .qr(let passphrase):
                made = .qr(try EmergencyKeys.seal(key, decoyEpoch: stored.share.epoch() + 1,
                                                  v3: stored.share.isV3(), passphrase: passphrase,
                                                  name: stored.name))
            case .picture:
                let picture = HiddenPicture()
                let sealed = try key.map { try picture.seal(share: $0) } ?? EmergencyKeys.decoySealed(v3: stored.share.isV3())
                commit["sealed_key"] = Wire.b64(sealed)
                mine = mine?.withSealedKey(sealed: sealed)
                if mine == nil { decoyPicture = picture }
                made = .picture(picture)
            }

            // 4-5. The guests save, then this device. Two devices: the key is
            // not checked yet.
            let two = ids.count == 2
            for g in guests { try g.ch.send(commit) }
            for g in guests { _ = try await g.ch.next("saved") }
            if let mine { try store.reshared(stored, share: mine, roster: stored.roster, keyUnchecked: two) }
            // Every device that took part shows a QR code too; a picture key
            // only here.
            var done: JSON = ["t": "done"]
            if let wire = made.wire { done["key"] = wire }
            for g in guests { try g.ch.send(done) }
            guests.forEach { $0.ch.closeSoon() }
            return EmergencyMade(key: made, check: two ? EmergencyCheck(share: mine, decoyEpoch: stored.share.epoch() + 1,
                                                                       decoyPicture: decoyPicture) : nil)
        } catch {
            if let offer { server.withdraw(offer) }
            let reason = error.reason
            guests.forEach { $0.ch.fail(reason) }
            throw error
        }
    }
}

enum EmergencyGuest {
    /// "Making an emergency key", while the host waits for the third device.
    struct Hooks: Sendable {
        let store: VaultStore
        let making: @Sendable (_ hostName: String) -> Void
    }

    /// One of the vault's other devices, after `emergency_request` from `h`
    /// (its challenge already checked against `stored`). Returns the key the
    /// host made, to show here too; nil from a host that does not send it.
    static func take(_ ch: SecureChannel, stored: StoredVault, host h: UInt8, request: JSON,
                     _ hooks: Hooks) async throws -> EmergencyExport? {
        let me = stored.deviceId
        guard h != me else { throw ProtocolError.unexpected("emergency_request from this device") }
        hooks.making(DeviceNames.clean(request["host"] as? String) ?? stored.names[h] ?? DeviceNames.fallback)
        try ch.send(["t": "emergency_ready"])

        // 2. The same sharing as the host's; deal to the others and the key.
        let oldPublic = try stored.share.publicShares()
        let deal = try await ch.next("emergency_deal")
        guard try deal.bytes("public_shares") == oldPublic else {
            throw ProtocolError.mismatch("public shares")
        }
        // The devices taking part (absent: the three).
        var ids: [UInt8] = [1, 2, 3]
        if let list = deal["participants"] {
            guard let nums = list as? [NSNumber] else { throw ProtocolError.malformed("participants") }
            ids = nums.compactMap { (1...3).contains($0.intValue) ? UInt8($0.intValue) : nil }
            guard ids.count == nums.count, ids == Set(ids).sorted() else { throw ProtocolError.malformed("participants") }
        }
        guard ids.count >= 2, ids.contains(me), ids.contains(h) else { throw ProtocolError.mismatch("participants") }
        let participants = Data(ids)
        let members = [UInt8](emergencyMembers(participants: participants))
        let session = try ReshareSession(current: stored.share, participants: participants)
        let myDealing = try session.dealing()
        var out: [UInt8: Data] = [:]
        for r in members where r != me { out[r] = try session.shareFor(recipient: r) }
        try ch.send(["t": "dealing", "dealing": Wire.b64(myDealing), "shares": Wire.idMap(out)])

        // 3. The dealings and this device's new share.
        let m = try await ch.next("dealings")
        let dealings = try Wire.parseIdMap(m["dealings"], field: "dealings")
        var mine = try Wire.parseIdMap(m["shares"], field: "shares")
        guard Set(dealings.keys) == Set(ids), dealings[me] == myDealing,
              Set(mine.keys) == Set(ids).subtracting([me]) else { throw ProtocolError.mismatch("dealings") }
        mine[me] = try session.shareFor(recipient: me)
        var share = try emergencyFinalize(deviceId: me, oldPublicShares: oldPublic, participants: participants,
                                          dealings: ordered(dealings), sharesForMe: mine)
        try ch.send(["t": "ready", "vault_key": Wire.b64(share.vaultPublicKey())])

        // 4. Save on the host's word; the decoy vault saves nothing. A
        // picture key: the key's share sealed under it, kept with this one.
        let commit = try await ch.next("emergency_commit")
        if commit["sealed_key"] != nil { share = share.withSealedKey(sealed: try commit.bytes("sealed_key")) }
        if !stored.isDecoy { try hooks.store.reshared(stored, share: share, roster: stored.roster) }
        try ch.send(["t": "saved"])
        let done = try await ch.next("done")
        ch.close()
        // Saved already: a key that does not read is not shown, but the
        // export stands.
        return (try? EmergencyExport(wire: done["key"])) ?? nil
    }
}

extension AddDeviceHost {
    /// Add device on a device opened with the emergency key
    /// (docs/APP-PROTOCOL.md "Add device with the emergency key"): the key
    /// is the second participant, so only the new device scans. It takes
    /// the lower of the two ids that are not this device's.
    ///
    /// A one-device vault (docs/SPEC.md 6.27 "Add device") becomes a
    /// two-device vault in this one step: the new set is 1, 2 and a new
    /// emergency key (4), whose share is returned (and sent to the new
    /// device) for the key screens, as a two-device setup ends. Both old
    /// keys stop working.
    struct Added: @unchecked Sendable {
        /// The new device's id.
        let id: UInt8
        /// A one-device vault's new emergency key (id 4); never saved.
        let key: KeyShare?
    }

    static func runWithEmergencyKey(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault,
                                    emergency: KeyShare, store: VaultStore, decoyVault: Data?,
                                    showQR: (_ qr: String) -> Void,
                                    working: @escaping @Sendable () -> Void = {}) async throws -> Added {
        var channel: SecureChannel?
        var offer: HostServer.Offer?
        do {
            let h = stored.deviceId
            let k = emergency.deviceId()
            let one = stored.isOneDevice
            let lost = [UInt8(1), 2, 3].filter { $0 != h }.min()!
            let o = try server.offer(.reshare, identity: identity, allowedPeers: nil)
            offer = o
            showQR(try server.qrText(o, vaultName: stored.name))
            let chN = try await o.accept()
            offer = nil
            channel = chN
            _ = try await chN.next("confirmed")
            let newKey = chN.session.peerIdentity()
            let myIdentity = try ownIdentity(identity: identity)
            guard !Pin.same(newKey, myIdentity), !stored.roster.holds(newKey) else {
                throw AddDeviceError.notNew
            }
            try chN.send(["t": "assigned", "device_id": Int(lost)])
            working()

            // This device's pin is its whole identity (upgraded here if it
            // was from before the ML-DSA keys).
            var roster = stored.roster
            roster[h] = myIdentity
            roster[lost] = newKey
            let oldPublic = try stored.share.publicShares()
            var rosterMsg: JSON = ["t": "roster", "devices": Wire.idMap(roster), "public_shares": Wire.b64(oldPublic),
                                   "emergency": true]
            // A one-device vault's picture key is id 5 (docs/SPEC.md 6.27).
            if k != emergencyDeviceId() { rosterMsg["key_id"] = Int(k) }
            // The new set is a two-device vault's: 1, 2 and a new key.
            if one { rosterMsg["one_device"] = true }
            try chN.send(rosterMsg)

            // 5-6. Both dealings and both shares come from here.
            let participants = Data([h, k].sorted())
            let mine = try ReshareSession(current: stored.share, participants: participants)
            let key = try ReshareSession(current: emergency, participants: participants)
            let dealings: [UInt8: Data] = [h: try mine.dealing(), k: try key.dealing()]
            try chN.send(["t": "dealings", "dealings": Wire.idMap(dealings)])
            try chN.send(["t": "share", "from": Int(h), "share": Wire.b64(try mine.shareFor(recipient: lost))])
            try chN.send(["t": "share", "from": Int(k), "share": Wire.b64(try key.shareFor(recipient: lost))])

            // 7.
            func finalize(_ id: UInt8) throws -> KeyShare {
                let shares = [h: try mine.shareFor(recipient: id), k: try key.shareFor(recipient: id)]
                return one
                    ? try addDeviceFinalize(deviceId: id, oldPublicShares: oldPublic, participants: participants,
                                            dealings: ordered(dealings), sharesForMe: shares)
                    : try reshareFinalize(deviceId: id, oldPublicShares: oldPublic, participants: participants,
                                          dealings: ordered(dealings), sharesForMe: shares)
            }
            let share = try finalize(h)
            let made = one ? try finalize(emergencyDeviceId()) : nil
            guard share.vaultPublicKey() == stored.vaultPublicKey,
                  made.map({ $0.vaultPublicKey() == stored.vaultPublicKey }) ?? true,
                  try await chN.next("ready").bytes("vault_key") == stored.vaultPublicKey else {
                throw ProtocolError.mismatch("vault key")
            }
            if stored.isDecoy { throw AddDeviceError.failed }

            // 8-10.
            var vaultMsg: JSON = ["t": "vault", "vault": Wire.b64(try stored.vault.toBytes())]
            if let decoyVault, !decoyVault.isEmpty { vaultMsg["decoy"] = Wire.b64(decoyVault) }
            try chN.send(vaultMsg)
            _ = try await chN.next("saved")
            // A one-device vault: the new key goes to the new device too,
            // which shows it as well; neither has checked it yet.
            try store.reshared(stored, share: share, roster: roster, keyUnchecked: one)
            var doneMsg: JSON = ["t": "done"]
            if let made { doneMsg["key"] = Wire.b64(try made.toBytes()) }
            try chN.send(doneMsg)
            chN.closeSoon()
            return Added(id: lost, key: made)
        } catch {
            if let offer { server.withdraw(offer) }
            channel?.fail(error.reason)
            throw error
        }
    }
}

/// Make a new code and key, in a one-device vault (docs/APP-PROTOCOL.md "A one-device
/// vault"): the device and the key it was opened with deal to 1, 4 and 5,
/// all here. Nothing is saved until `commit`, after the new code and key are
/// checked: the old share and keys keep working until then.
enum OneDeviceKeys {
    struct Made: @unchecked Sendable {
        /// This device's new share, keeping share 5 sealed under `picture`.
        let share: KeyShare
        /// The new QR code's share (4) and the picture key's (5). Never saved.
        let key: KeyShare
        let spare: KeyShare
        /// The new picture key, and share 5 sealed under it (also in the code).
        let picture: HiddenPicture
        let sealedSpare: Data
    }

    static func reshare(_ stored: StoredVault, key: KeyShare) throws -> Made {
        try reshare(stored.share, key)
    }

    /// Two shares of a one-device vault, both held here, deal to 1, 4 and
    /// 5: this device's new share and a new code and key, all at a new epoch.
    static func reshare(_ a: KeyShare, _ b: KeyShare) throws -> Made {
        let (x, y) = (a.deviceId(), b.deviceId())
        let participants = Data([x, y].sorted())
        let sa = try ReshareSession(current: a, participants: participants)
        let sb = try ReshareSession(current: b, participants: participants)
        let dealings: [UInt8: Data] = [x: try sa.dealing(), y: try sb.dealing()]
        let old = try a.publicShares()
        func finalize(_ id: UInt8) throws -> KeyShare {
            try newKeysFinalize(deviceId: id, oldPublicShares: old, participants: participants, dealings: ordered(dealings),
                                sharesForMe: [x: try sa.shareFor(recipient: id), y: try sb.shareFor(recipient: id)])
        }
        let share = try finalize(1), key = try finalize(emergencyDeviceId()), spare = try finalize(spareKeyId())
        guard [share, key, spare].allSatisfy({ $0.vaultPublicKey() == a.vaultPublicKey() }) else {
            throw ProtocolError.mismatch("vault key")
        }
        let picture = HiddenPicture()
        let sealed = try picture.seal(share: spare)
        return Made(share: share.withSealedKey(sealed: sealed), key: key, spare: spare, picture: picture, sealedSpare: sealed)
    }

    /// Both new keys are checked: this device's new share replaces the old
    /// one (in the vault's slot and its decoy's), and the old code and key stop working.
    static func commit(_ stored: StoredVault, share: KeyShare, store: VaultStore) throws {
        try store.reshared(stored, share: share, roster: stored.roster)
    }
}

/// Restore on a new device (docs/SPEC.md 6.27, docs/APP-PROTOCOL.md "A
/// one-device vault"): a one-device vault from a backup and its code and key,
/// on a device with no vault of that name. Nothing is saved until the new
/// keys are checked (`commit`); until then the old code and key and the backup can
/// do it again anywhere.
enum RestoreOnNewDevice {
    struct Prepared: @unchecked Sendable {
        /// The vault as it will be saved: id 1, this device's roster, the
        /// backup's log, the new share.
        let stored: StoredVault
        let unlocked: UnlockedVault
        let decoy: Vault
        /// The new keys' shares (4 and 5). Never saved.
        let made: OneDeviceKeys.Made
        /// The backup's files follow its head; restored after the save.
        let files: Int
    }

    /// `head` is the backup's preamble and head (`VaultBackup.head`); `a`
    /// and `b` the code and the key, in either order.
    static func prepare(head: Data, _ a: EmergencyKey, _ b: EmergencyKey, identity: IdentityKeyProvider,
                        name: String, slot: VaultSlot, decoySlot: VaultSlot?) throws -> Prepared {
        let r = try restoreUnlock(head: head, a: a, b: b)
        let opened = try r.unlocked.openBackup(vault: r.vault, head: head)
        let log = VaultLog()
        _ = try log.apply(vault: r.vault, delta: try opened.log.deltaFor(theirSummary: try log.summary()))
        let made = try OneDeviceKeys.reshare(r.key, r.spare)
        // The decoy vault: the one the backup names, which starts empty here
        // (its log was the lost device's); a new one if it names none.
        let now = VaultOps.now()
        let contents = try r.unlocked.reconcile(vault: r.vault, log: log, now: now)
        let decoy: Vault
        if let d = contents.decoy, let v = try? Vault.fromBytes(bytes: d.vault) {
            decoy = v
        } else {
            decoy = try r.unlocked.createDecoy(share: made.share)
            let record = try decoyEntry(state: DecoyState(vault: try decoy.toBytes(), ids: [], createdAt: now, updatedAt: now))
            log.add(sealed: try r.unlocked.sealEntry(vault: r.vault, entry: record))
        }
        let stored = StoredVault(name: try normalizeVaultName(name: name), slot: slot, deviceId: 1,
                                 roster: [1: try ownIdentity(identity: identity)], vault: r.vault, share: made.share, log: log,
                                 decoySlot: decoySlot)
        return Prepared(stored: stored, unlocked: r.unlocked, decoy: decoy, made: made, files: opened.blobs.count)
    }

    /// Both new keys are checked: the vault is saved here.
    static func commit(_ p: Prepared, store: VaultStore) throws {
        try store.saveSetup(p.stored, decoy: p.decoy)
    }
}

extension RestoreOnNewDevice {
    /// One line for a refused restore (docs/APP-UI.md "Restore on a new device").
    static func describe(_ error: Error) -> String {
        if case VultiError.Other(let reason) = error {
            if reason.hasPrefix("this backup is from another vault") { return "This backup isn't from this vault" }
            if let first = reason.first { return first.uppercased() + reason.dropFirst() }
        }
        if case VultiError.Malformed = error { return "This file is not a Vulti backup" }
        if case BackupError.notBackup = error { return "This file is not a Vulti backup" }
        return FailureText.describe(error)
    }
}
