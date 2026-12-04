// The one-shot migration to version 3 (Shared/Core/MigrateV3.swift), with
// the real engines over the loopback: a version 1 vault on three devices,
// with logins, a locked save, the decoy vault, and a login only one phone
// has; the Mac migrates with both phones; then every pair unlocks the new
// vault and finds everything. Removed with the migration.
import Foundation

enum MigrateTest {
    static func run() async throws {
        print("-- one-shot migration to version 3")
        let (m, p, a) = (Device("Mac M"), Device("iPhone M"), Device("Pixel M"))
        let typed = "migrate me"
        MigrateV3.setUpVersion1 = true
        let r = try await setUp(typed, host: m, guests: [p, a]).host
        MigrateV3.setUpVersion1 = false
        check(!r.stored.share.isV3() && MigrateV3.can(r.stored), "a version 1 three-device vault can migrate")
        let d = try await UnlockedDevice.start(stored: r.stored, unlocked: r.unlocked, store: m.store, outcome: nil,
                                               quick: nil, grant: nil, onState: { _ in })
        try await d.save(EntryList.new(site: "bank.example", username: "ann", password: "pw-bank", notes: ""))
        try await d.save(EntryList.new(site: "mail.example", username: "ann", password: "pw-mail", notes: ""))
        d.lock()
        let pair = try await unlock(host: m, guest: p, vault: typed)
        check(await settled(pair), "the phone gets the logins")
        pair.lock()
        // A login on the Pixel alone: saved while unlocked with the phone, never synced to the Mac.
        let only = try await unlock(host: a, guest: p, vault: typed)
        _ = await settled(only)
        try await only.host.save(EntryList.new(site: "pixel-only.example", username: "ann", password: "pw-pixel", notes: ""))
        only.lock()
        // The phone may have it too; the Mac does not.
        let macBefore = try m.find(typed).vault!
        check(macBefore.log.count() > 0, "the Mac holds the old log")

        // The Mac migrates; the phones scan in turn.
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let port = try await server.start()
        defer { server.stop() }
        let loc = FixedHosts(hosts: [("decoy", ep(decoyPort)), (m.name, ep(port))])
        let host = try m.find(typed).vault!
        let opened = try await unlock(host: m, guest: p, vault: typed)
        let unlocked = opened.host.session.unlocked
        opened.lock()
        let qrs = [UInt8(1): OneShot<String>(), 2: OneShot<String>()]
        let h = Task {
            try await MigrateV3.host(server: server, identity: m.identity, stored: try m.find(typed).vault!,
                                     unlocked: unlocked, store: m.store, name: m.name,
                                     showQR: { n, q in qrs[n]!.resolve(q) })
        }
        let scans = [a, p].enumerated().map { i, g in
            Task {
                let s = try splitQr(text: try await qrs[UInt8(i + 1)]!.wait())
                guard let st = try g.find(s.vaultName).vault else { throw VaultNameError.missing }
                let answer = try await UnlockGuest.answer(
                    qr: s.qr, identity: g.identity, stored: st, name: g.name, locator: loc, approve: { _ in true },
                    rename: nil, add: nil, migrate: MigrateV3.Hooks(store: g.store, migrating: { _ in }))
                guard case .migrated = answer else { throw ProtocolError.unexpected("not a migration") }
            }
        }
        let saved = try await withTimeout(120) { try await h.value }
        for s in scans { try await withTimeout(30) { try await s.value } }
        check(saved.share.isV3() && saved.vault.isV3(), "the Mac saved the version 3 vault")
        for dev in [m, p, a] {
            let v = try dev.find(typed).vault!
            check(v.share.isV3() && v.vault.isV3() && v.vaultPublicKey == saved.vaultPublicKey
                  && v.share.epoch() == host.share.epoch() + 1 && dev.store.isMain(v.vault),
                  "\(dev.name): the new vault and share are saved, and it is the main vault")
            check(!MigrateV3.can(v), "\(dev.name): it does not migrate again")
        }

        // Every pair opens it and finds every login, the Pixel's too.
        let want: Set = ["bank.example", "mail.example", "pixel-only.example"]
        for (x, y) in [(m, p), (p, a), (a, m)] {
            let pair = try await unlock(host: x, guest: y, vault: typed)
            let hosts = Set(await pair.host.session.contents.entries.map(\.host))
            check(want.isSubset(of: hosts), "\(x.name) and \(y.name) open the new vault and find every login (\(hosts.sorted()))")
            pair.lock()
        }
        // The decoy vault came along, under the new vault.
        for dev in [m, p, a] {
            let real = try dev.find(typed).vault!
            let decoy = try real.decoySlot.flatMap { try dev.store.load($0, name: typed) }
            check(decoy.map { $0.vault.isV3() && $0.share.isV3() } ?? false, "\(dev.name): the decoy vault is version 3 too")
        }
    }
}
