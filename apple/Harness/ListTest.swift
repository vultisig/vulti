// The list without a device: sort, search, filters, edits, file rows,
// site cleaning; and the framing limit.
import Foundation

enum ListTest {
    static func run() async throws {
        print("-- list")
        let e1 = Entry(id: "1", host: "b.com", username: "zed", password: "x", notes: "", quick: true, createdAt: 10, updatedAt: 50, deleted: false)
        let e2 = Entry(id: "2", host: "A.com", username: "amy", password: "x", notes: "gym", quick: true, createdAt: 30, updatedAt: 20, deleted: false)
        let e3 = Entry(id: "3", host: "c.org", username: "bob", password: "x", notes: "", quick: true, createdAt: 20, updatedAt: 40, deleted: false)
        check(EntryList.visible([e1, e2, e3], query: "", sort: .name).map(\.id) == ["2", "1", "3"], "sort Name")
        check(EntryList.visible([e1, e2, e3], query: "", sort: .newest).map(\.id) == ["2", "3", "1"], "sort Newest")
        check(EntryList.visible([e1, e2, e3], query: "", sort: .changed).map(\.id) == ["1", "3", "2"], "sort Recently changed")
        check(EntryList.visible([e1, e2, e3], query: " GYM", sort: .name).map(\.id) == ["2"], "search matches notes, case-insensitive")
        check(EntryList.visible([e1, e2, e3], query: "bo", sort: .name).map(\.id) == ["3"], "search matches username")
        let edited = EntryList.edited(e2, site: "https://Www.A.com/x", username: " amy ", password: "y", notes: "", quick: false)
        check(edited.id == "2" && edited.createdAt == 30 && edited.host == "www.a.com" && edited.username == "amy" && !edited.quick,
              "edit keeps id and date added, cleans the site")
        let n = EntryList.new(site: "x.com", username: "u", password: "p", now: 99)
        check(n.quick && n.createdAt == 99, "new entries are quick and dated now")
        check(Sites.clean("HTTPS://user@Login.Bank.com:8443/a?b") == "login.bank.com" && Sites.lookupHost("www.bank.co.uk") == "bank.co.uk",
              "site cleaning and lookup host")
        // An imported "https://www.bank.com/login" is kept as bank.com, and
        // one already stored as www.bank.com files under B with it.
        check(EntryList.new(site: "https://WWW.Bank.com/login", username: "u", password: "p").host == "bank.com"
              && Sites.site("www.com") == "www.com" && Sites.site("wwwbank.com") == "wwwbank.com",
              "a new login is kept without a leading www.")
        let w1 = Entry(id: "w1", host: "www.bank.com", username: "amy", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let w2 = Entry(id: "w2", host: "bank.com", username: "bob", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let wSecs = EntryList.sections(EntryList.visible([w1, w2, e1], query: "", sort: .name))
        check(EntryList.title(w1) == "bank.com" && wSecs.map(\.letter) == ["B"]
              && wSecs[0].rows.contains { if case .site(let h, let l) = $0 { return h == "bank.com" && l.count == 2 } else { return false } },
              "a stored www. site is named, sorted and grouped without it")
        let beta = Entry(id: "beta", host: "beta.foreflight.com", username: "amy", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let ff = Entry(id: "ff", host: "foreflight.com", username: "bob", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let uk = Entry(id: "uk", host: "login.bbc.co.uk", username: "cy", password: "x", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        let rSecs = EntryList.sections(EntryList.visible([beta, ff, uk], query: "", sort: .name))
        check(EntryList.title(beta) == "foreflight.com" && EntryList.title(uk) == "bbc.co.uk" && rSecs.map(\.letter) == ["B", "F"]
              && rSecs[1].rows.contains { if case .site(let h, let l) = $0 { return h == "foreflight.com" && l.count == 2 } else { return false } },
              "a subdomain is named, sorted and grouped by its registrable domain (beta.foreflight.com under F)")
        check(EntryList.visible([beta, ff, uk], query: "foreflight", sort: .name).map(\.id) == ["beta", "ff"]
              && Sites.shown("localhost") == "localhost" && Sites.shown("10.0.0.1") == "10.0.0.1"
              && EntryList.new(site: "https://beta.foreflight.com/x", username: "u", password: "p").host == "beta.foreflight.com"
              && EntryList.siteKey("beta.foreflight.com") != EntryList.siteKey("foreflight.com"),
              "found by its root name; what is stored and an import's duplicates keep the whole site")
        let three = [beta, ff, uk]
        check(EntryList.visible(three, query: "foreflight.com", sort: .name).map(\.id) == ["beta", "ff"]
              && EntryList.visible(three, query: "beta", sort: .name).isEmpty
              && EntryList.visible(three, query: "com", sort: .name).isEmpty
              && EntryList.visible(three, query: "login", sort: .name).isEmpty
              && EntryList.visible(three, query: "bbc", sort: .name).map(\.id) == ["uk"],
              "search goes by the root name: not a subdomain or the suffix; a dotted query by the root domain")
        check(EntryList.pendingTitle(2) == "2 saved logins to review", "pending banner text")
        let f1 = Entry(id: "4", host: "", username: "", password: "", notes: "scan", quick: false, createdAt: 40, updatedAt: 60, deleted: false,
                       file: FileRef(label: "Birth certificate", name: "cert-2019.PDF", mime: "application/pdf", size: 1_200_000, blob: "", key: ""))
        check(EntryList.visible([e1, e2, e3, f1], query: "", sort: .name).map(\.id) == ["2", "1", "4", "3"], "sort Name uses a file's label")
        check(EntryList.visible([e1, e2, e3, f1], query: "", sort: .name, filter: .files).map(\.id) == ["4"]
              && EntryList.visible([e1, e2, e3, f1], query: "", sort: .name, filter: .passwords).map(\.id) == ["2", "1", "3"], "filter Passwords / Files")
        check(EntryList.visible([e1, e2, e3, f1], query: "birth", sort: .name).map(\.id) == ["4"]
              && EntryList.visible([e1, e2, e3, f1], query: "2019.pdf", sort: .name).map(\.id) == ["4"], "search matches a file's label and file name")
        check(EntryList.fileSummary(f1.file!) == "PDF · 1.2 MB" && EntryList.title(f1) == "Birth certificate" && EntryList.title(e1) == "b.com",
              "a file's row: label, then type and size (\(EntryList.fileSummary(f1.file!)))")
        check(VaultFiles.defaultLabel("passport.pdf") == "passport" && VaultFiles.defaultLabel("notes") == "notes" && VaultFiles.defaultLabel(".env") == ".env",
              "the label starts as the file name without its extension")
        check(VaultFiles.safeName("../../etc/passwd") == "passwd" && VaultFiles.safeName("a/..") == "file" && VaultFiles.safeName("") == "file"
              && VaultFiles.safeName("scan.pdf") == "scan.pdf", "a file name from an entry cannot leave the preview directory")
        check(EntryList.edited(f1, site: "", username: "", password: "", notes: "", quick: false).file == f1.file
              && VaultFiles.edited(f1, label: "  ", notes: "n").file?.label == "Birth certificate", "an edit keeps the file; an empty label is not taken")

        // Framing limits.
        check((try? Wire.bodyLength(Data([0x00, 0x10, 0x00, 0x01]))) == nil, "frames over 1 MiB are rejected")
        check(try Wire.bodyLength(Data([0x00, 0x10, 0x00, 0x00])) == 1 << 20, "a 1 MiB frame is accepted")
    }
}
