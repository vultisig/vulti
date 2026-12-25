// Cards, IDs, Wi-Fi, notes and SSH keys: made, synced, searched, filtered,
// in a locked Get without their secrets, kept out of sharing, in the decoy, deleted.
import Foundation

enum ItemsTest {
    /// The core's rules beside the ones that were written in Swift.
    static func before() {
        for n in ["4111 1111 1111 4242", "12-34-56-78", "4111 42", "", "٤١١١ ١١١١ ١١١١ ٤٢٤٢"] {
            check(cardLastFour(number: n) == ItemsBefore.lastFour(n), "last four: the core's rule and the Swift one")
        }
        check(cardLastFour(number: "4111 1111 1111 4242²") == "4242" && ItemsBefore.lastFour("4111 1111 1111 4242²") == "242²",
              "last four: a small raised 2 is no digit of a card")
        for k in Items.kinds.map(\.kind) + ["later"] {
            for (title, folder) in [(" Visa ", " Taxes / 2026/"), ("", "")] {
                let keys = ["future", "photos"] + (Items.kind(k)?.fields.map(\.key) ?? [])
                check(itemDraft(kind: k, title: title, folder: folder, keys: keys) == ItemsBefore.form(k, title, folder: folder, keys: keys),
                      "\(k): saved alike by the core's rule and the Swift one")
            }
        }
        let own = itemName(item: Item(kind: "card", title: "Card", fields: [:], folder: ""))
        let word = itemName(item: Item(kind: "card", title: "", fields: [:], folder: ""))
        check(own.text == "Card" && !own.word && word.text == "Card" && word.word, "a kind's name is a word to translate; the user's own is not")
    }

    static func run() async throws {
        print("-- cards, IDs, Wi-Fi, notes and SSH keys")
        before()
        let it = try await unlock(host: mac, guest: phone)
        check(await settled(it), "Mac and phone link")
        let loginsBefore = await it.host.session.contents.entries
        check(!loginsBefore.isEmpty && loginsBefore.allSatisfy { $0.item == nil },
              "entries saved before items existed read with no item (\(loginsBefore.count))")
        let card = Items.new(kind: "card", title: "Visa", fields: ["cardholder": "A Smith", "number": "4111 1111 1111 1111",
                                                                 "expiry": "08/29", "cvv": "123", "pin": "0000", "unused": ""],
                             notes: "travel card")
        let passport = Items.new(kind: "identity", title: "", fields: ["document": "Passport", "name": "Alice Smith",
                                                                     "number": "PA1234567", "issuer": "New Zealand",
                                                                     "issued": "2021-03-01", "expires": "2031-03-01"], notes: "")
        let wifi = Items.new(kind: "wifi", title: "", fields: ["ssid": "Home;5G", "password": "correct horse"], notes: "")
        let note = Items.new(kind: "note", title: "Safe", fields: [:], notes: "12-34-56\nturn left first")
        let ssh = Items.new(kind: "ssh", title: "github", fields: [
            "private_key": "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXk\n-----END OPENSSH PRIVATE KEY-----\n",
            "public_key": "ssh-ed25519 AAAAC3NzaC1 alice@mac", "passphrase": "hunter2"], notes: "")
        let made = [card, passport, wifi, note, ssh]
        check(made.allSatisfy { $0.host.isEmpty && $0.username.isEmpty && $0.password.isEmpty && !$0.quick && $0.file == nil }
              && card.item?.fields["unused"] == nil,
              "an item entry has no site, username or password, is not quick, and keeps no empty field")
        check(Items.kinds.map(\.kind) == ["card", "identity", "wifi", "note", "secret", "ssh"]
              && Items.kind("ssh")!.group == "secret" && Items.kind("secret")!.fields.filter(\.secret).map(\.key) == ["secret", "passphrase"]
              && Items.kind("card")!.fields.filter(\.secret).map(\.key) == ["number", "cvv", "pin"]
              && Items.kind("ssh")!.fields.filter(\.secret).map(\.key) == ["private_key", "passphrase"]
              && Items.kind("wifi")!.fields.filter(\.secret).map(\.key) == ["password"],
              "six kinds, SSH keys among secret keys; card number, CVV, PIN, Wi-Fi password, private key and passphrase are secret")
        try await it.host.saveAll(made)
        check(await settled(it), "five items saved on the Mac sync")
        for e in made {
            let there = await it.guest.session.contents.entries.first { $0.id == e.id }
            check(there?.item == e.item && there?.notes == e.notes && there?.createdAt == e.createdAt && there?.quick == false,
                  "the \(Items.kind(e.item!.kind)!.name) arrives on the phone unchanged")
        }
        let all = await it.guest.session.contents.entries
        check(EntryList.title(card) == "Visa" && EntryList.title(passport) == "Alice Passport New Zealand" && EntryList.title(wifi) == "Home;5G"
              && EntryList.title(note) == "Safe", "an item is called by its title, else a name from its own fields (an ID's first name, kind and issuer; a network's name)")
        let byFilter: [EntryFilter: String] = [.cards: card.id, .ids: passport.id, .wifi: wifi.id, .notes: note.id, .secrets: ssh.id]
        check(byFilter.allSatisfy { EntryList.visible(all, query: "", sort: .name, filter: $0.key).map(\.id) == [$0.value] },
              "each item filter shows exactly its kind")
        check(EntryList.visible(all, query: "", sort: .name, filter: .passwords).allSatisfy { $0.item == nil }
              && EntryList.visible(all, query: "", sort: .name, filter: .files).allSatisfy { $0.item == nil },
              "Passwords and Files show no items")
        check(EntryFilter.offered(all) && EntryFilter.shown(all, current: .all).contains(.secrets)
              && !EntryFilter.shown(loginsBefore, current: .all).contains(.cards)
              && EntryFilter.cards.label == "Cards" && EntryFilter.secrets.label == "Secret keys",
              "the filter offers an item kind once the vault holds one")
        check(EntryList.visible(all, query: "new zealand", sort: .name).map(\.id) == [passport.id]
              && EntryList.visible(all, query: "wi-fi", sort: .name).map(\.id) == [wifi.id]
              && EntryList.visible(all, query: "turn left", sort: .name).map(\.id) == [note.id],
              "search finds an item by a field, its kind or its notes")
        check(EntryList.visible(all, query: "4111", sort: .name).isEmpty && EntryList.visible(all, query: "hunter2", sort: .name).isEmpty
              && EntryList.visible(all, query: "correct horse", sort: .name).isEmpty,
              "search never looks in a secret")
        let byName = EntryList.visible(made, query: "", sort: .name).map(EntryList.title)
        check(byName == ["Alice Passport New Zealand", "github", "Home;5G", "Safe", "Visa"], "items sort by their title: \(byName)")
        check(wifiQr(item: wifi.item!) == "WIFI:T:WPA;S:Home\\;5G;P:correct horse;;" && wifiQr(item: card.item!) == nil,
              "Show QR gives the standard Wi-Fi join code, escaped")

        // Items reach a locked Get without their secrets (SPEC 6.24, 6.25); a member never gets one.
        let quickKey = mac.key.provider(AuthGrant(context: nil))
        let store = try QuickStore.rebuild(key: quickKey, entries: made, decoys: 0)
        let keys = try store.findWithFiles(key: quickKey, query: "github").compactMap(\.item).filter { $0.fields["public_key"] != nil }
        let visa = try store.findWithFiles(key: quickKey, query: "visa")
        check(keys.count == 1 && keys[0].fields["public_key"] == "ssh-ed25519 AAAAC3NzaC1 alice@mac"
              && visa.compactMap(\.card).first?.number.filter(\.isNumber) == "4111111111111111",
              "a locked Get finds an item by its title")
        check(keys.allSatisfy { $0.fields["private_key"] == nil && $0.fields["passphrase"] == nil }
              && visa.allSatisfy { $0.item?.fields["pin"] == nil && $0.item?.fields["cvv"] == nil },
              "a locked Get never gives an SSH private key, its passphrase, or a card's PIN or whole CVV")
        // Any item can be shared (SPEC.md 6.11), one by one or its whole kind,
        // cut down to what a locked Get shows of it; the Logins switch shares none.
        let canShare = shareableKinds(entries: all)
        check(made.allSatisfy { canShare[$0.id] == $0.item!.kind }, "every item can be shared, as its own kind")
        let marked = SharedState(all: false, ids: made.map(\.id), members: [], createdAt: 0, updatedAt: 0)
        let sharedItems = sharedLogins(state: marked, entries: all)
        func cut(_ e: Entry) -> Entry? { sharedItems.first { $0.id == e.id } }
        check(sharedItems.count == 5 && cut(note)?.item?.fields.isEmpty == true && cut(note)?.notes == note.notes
              && cut(card)?.item?.fields.keys.sorted() == ["cardholder", "expiry", "number"] && cut(card)?.notes == ""
              && cut(ssh)?.item?.fields.keys.sorted() == ["public_key"]
              && cut(wifi)?.item?.fields == ["ssid": "Home;5G", "password": "correct horse"]
              && cut(passport)?.item?.fields.count == 6,
              "a marked item is shared as a locked Get shows it: a card without CVV and PIN, an SSH key as its public key, a note as title and text")
        let byKind = SharedState(all: false, ids: [], members: [], createdAt: 0, updatedAt: 0, kinds: ["card", "ssh", "telepathy"])
        check(Set(sharedLogins(state: byKind, entries: all).map(\.id)) == [card.id, ssh.id],
              "a kind's switch shares every entry of that kind; a kind this version does not know shares nothing")
        let allOnly = SharedState(all: true, ids: [], members: [], createdAt: 0, updatedAt: 0)
        check(sharedLogins(state: allOnly, entries: all).allSatisfy { $0.item == nil },
              "the Logins switch shares no item")

        // An edit on the phone (a new CVV) reaches the Mac; a field this
        // version does not know is kept.
        var withUnknown = card
        withUnknown.item!.fields["billing_zip"] = "1010"
        let keep = Items.edited(withUnknown, title: "Visa", fields: ["number": "4111 1111 1111 1111", "cvv": "999"], notes: "x")
        check(keep.item?.fields["billing_zip"] == "1010" && keep.item?.fields["cardholder"] == nil && keep.item?.fields["cvv"] == "999",
              "an edit replaces the kind's fields and keeps unknown ones")
        let onPhone = await it.guest.session.contents.entries.first { $0.id == card.id }!
        var fields = onPhone.item!.fields
        fields["cvv"] = "999"
        let edited = Items.edited(onPhone, title: "Visa Gold", fields: fields, notes: onPhone.notes)
        try await it.guest.save(edited)
        check(await settled(it), "an edited card syncs")
        let onMac = await it.host.session.contents.entries.first { $0.id == card.id }
        check(onMac?.item?.fields["cvv"] == "999" && onMac?.item?.title == "Visa Gold" && onMac?.createdAt == card.createdAt
              && (onMac?.updatedAt ?? 0) > card.updatedAt, "the Mac has the edit, with the same id and date added")

        // In the decoy, like a login.
        try await it.host.setDecoy(wifi.id, true)
        check(await settled(it), "putting the Wi-Fi network in the decoy syncs")
        _ = await decoyKept(it.host)
        it.lock()
        let dv = try await unlock(host: mac, guest: android, vault: "not the name")
        check(await settled(dv), "the decoy vault opens")
        let inDecoy = await dv.guest.session.contents.entries.first { $0.id == wifi.id }
        check(inDecoy?.item == wifi.item && inDecoy?.quick == false, "the decoy holds a copy of the item")
        dv.lock()

        // Read back from storage at the next unlock, the other way round.
        let again = try await unlock(host: phone, guest: mac)
        check(await settled(again), "Mac and phone link again")
        let reread = await again.host.session.contents.entries
        for e in [edited, passport, wifi, note, ssh] {
            check(reread.first { $0.id == e.id }?.item == e.item, "the \(Items.kind(e.item!.kind)!.name) reads back from storage unchanged")
        }
        check(loginsBefore.allSatisfy { l in reread.contains { $0.id == l.id && $0.item == nil && $0.password == l.password } },
              "the logins are unchanged by all this")
        let marker = VaultOps.deletionMarker(ssh)
        check(marker.item == nil && marker.notes.isEmpty && marker.deleted, "a delete marker keeps nothing of the item")

        // Clean up for the sections that follow: out of the decoy, then delete.
        try await again.guest.setDecoy(wifi.id, false)
        for e in made {
            let current = await again.guest.session.contents.entries.first { $0.id == e.id }!
            try await again.guest.delete(current)
        }
        check(await settled(again), "deletes sync")
        let left = await again.host.session.contents.entries.filter { $0.item != nil }
        check(left.isEmpty, "a delete on the Mac removes every item on the phone")
        _ = await decoyKept(again.guest)
        again.lock()
    }
}
