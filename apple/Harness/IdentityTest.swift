import CryptoKit
import Foundation
import Security

// This device's identity: never made or replaced while the keychain cannot
// be read or a vault is here, and the launch check against its own roster
// entry (the 2026-12-20 incident: a launch on a locked Mac deleted the
// ML-DSA seed, and the next one made a new seed no peer had pinned).
//
//   VultiHarness --identity
enum IdentityTest {
    /// A keychain that can be locked, as the real one behaves: locked, a
    /// read fails (errSecInteractionNotAllowed), an add fails, and a delete
    /// still goes through (which is how `set` lost the seed).
    final class LockableSecrets: SecretStore, @unchecked Sendable {
        let inner = MemorySecrets()
        var locked = false
        func get(_ account: String) -> Data? { locked ? nil : inner.get(account) }
        func read(_ account: String) -> SecretRead {
            locked ? .unavailable(errSecInteractionNotAllowed) : inner.read(account)
        }
        func set(_ account: String, _ data: Data) throws {
            inner.delete(account)
            if locked { throw StorageError(message: "Keychain write failed (-25308)") }
            try inner.set(account, data)
        }
        func add(_ account: String, _ data: Data) throws {
            if locked { throw StorageError(message: "Keychain add failed (-25308)") }
            try inner.add(account, data)
        }
        func delete(_ account: String) { inner.delete(account) }
        /// Every stored item, to show nothing changed.
        var snapshot: [String: Data] {
            var all: [String: Data] = [:]
            for a in [IdentityLoader.enclaveAccount, IdentityLoader.softwareAccount, IdentityLoader.pqAccount,
                      QuickKeyLoader.enclaveAccount, QuickKeyLoader.softwareAccount] {
                all[a] = inner.get(a)
            }
            return all
        }
    }

    static func pin(_ r: IdentityLoad) -> Data? {
        if case .ready(let id, _) = r { return try? ownIdentity(identity: id) }
        return nil
    }

    static func run() {
        // A new device, no vault: an identity is made, and the same one loads again.
        let s = LockableSecrets()
        let first = pin(IdentityLoader.loadOrCreate(s, vaultHere: false))
        check(first?.count == Pin.fullLength, "identity: a device with no vault makes one, both halves")
        check(pin(IdentityLoader.loadOrCreate(s, vaultHere: true)) == first, "identity: the stored identity loads unchanged")

        // The incident: a launch on a locked device, then one unlocked.
        let before = s.snapshot
        s.locked = true
        if case .unavailable = IdentityLoader.loadOrCreate(s, vaultHere: true) {} else {
            check(false, "identity: a locked keychain is told apart from a missing identity")
        }
        if case .unavailable = IdentityLoader.loadOrCreate(s, vaultHere: false) {} else {
            check(false, "identity: locked, nothing is made even with no vault")
        }
        s.locked = false
        check(s.snapshot == before, "identity: a locked launch deletes and makes nothing")
        check(pin(IdentityLoader.loadOrCreate(s, vaultHere: true)) == first,
              "identity: the launch after a locked one has the same key and the same ML-DSA key")

        // The seed gone, on a device with a vault: lost, nothing made.
        let seed = s.inner.get(IdentityLoader.pqAccount)
        s.delete(IdentityLoader.pqAccount)
        if case .lost(let missing) = IdentityLoader.loadOrCreate(s, vaultHere: true) {
            check(missing == [IdentityLoader.pqAccount], "identity: a missing seed is said as missing")
        } else {
            check(false, "identity: no new ML-DSA seed while a vault is here")
        }
        check(s.inner.get(IdentityLoader.pqAccount) == nil, "identity: nothing stored for the lost seed")

        // Make a new key (the user's choice): the P-256 key is kept, a seed is added.
        let made = pin(IdentityLoader.create(s))
        check(made != nil && Pin.same(made, first) && made != first,
              "identity: Make a new key keeps the P-256 key and adds an ML-DSA seed")
        check(IdentityCheck.compare(own: made!, pinned: first) == .pqChanged,
              "identity check: a new ML-DSA key under the same P-256 key is found")

        // A stored seed is never replaced, by create or by the seed's own add.
        let kept = s.inner.get(IdentityLoader.pqAccount)
        check(IdentityLoader.addSeed(s) == kept && s.inner.get(IdentityLoader.pqAccount) == kept,
              "identity: an existing ML-DSA seed is kept, never replaced")
        _ = seed

        // The whole identity gone, with a vault: lost, nothing made.
        let g = LockableSecrets()
        if case .lost = IdentityLoader.loadOrCreate(g, vaultHere: true) {} else {
            check(false, "identity: no new identity while a vault is here")
        }
        check(g.snapshot.values.isEmpty, "identity: nothing made for a lost identity")
        // A seed left with no key: a new key keeps it.
        let lone = newPqIdentitySeed()
        try? g.add(IdentityLoader.pqAccount, lone)
        _ = IdentityLoader.create(g)
        check(g.inner.get(IdentityLoader.pqAccount) == lone, "identity: a new key keeps the stored seed")

        // The AutoFill copy: a locked read never deletes it.
        let app = LockableSecrets(), ext = MemorySecrets()
        _ = IdentityLoader.loadOrCreate(app, vaultHere: false)
        IdentityLoader.share(app, to: ext)
        app.locked = true
        IdentityLoader.share(app, to: ext)
        check(IdentityLoader.load(ext) != nil, "code sheet: a locked app keychain leaves the copy alone")

        // The quick key: locked, nothing made or replaced.
        let q = LockableSecrets()
        let qk = QuickKeyLoader.load(q, create: true)
        let qBefore = q.snapshot
        q.locked = true
        check(QuickKeyLoader.load(q, create: true) == nil, "quick key: locked, none is made")
        q.locked = false
        check(q.snapshot == qBefore && (try? QuickKeyLoader.load(q, create: true)?.publicKey()) == (try? qk?.publicKey()),
              "quick key: a locked launch keeps the stored key")

        // The launch check and its line.
        check(IdentityCheck.compare(own: first!, pinned: first) == .ok, "identity check: own entry matches")
        check(IdentityCheck.compare(own: first!, pinned: nil) == .ok, "identity check: no roster, nothing to say")
        let other = try! ownIdentity(identity: SoftwareIdentity())
        check(IdentityCheck.compare(own: first!, pinned: other) == .keyChanged, "identity check: another key is found")
        let line = IdentityCheck.message(.pqChanged, changedAt: Date(timeIntervalSince1970: 1_798_000_000))
        check(line?.contains("This device's key changed on") == true && line?.contains("to refresh it") == true,
              "identity check: the line says when and to refresh it at the unlock")
        check(IdentityCheck.message(.keyChanged, changedAt: nil)?.contains("Add device") == true,
              "identity check: a new P-256 key is added again with Add device")
        check(IdentityCheck.message(.ok, changedAt: nil) == nil, "identity check: nothing shown when it matches")
        let fp = IdentityCheck.fingerprint(first!)
        check(fp.hasPrefix("p256=") && fp.contains(" mldsa=") && fp.count == "p256= mldsa=".count + 32,
              "identity check: fingerprints of both halves, 8 bytes each")
        print("identity: ok")
    }
}
