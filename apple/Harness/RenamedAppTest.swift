// The apps' ids became org.vulti.app (December 2026). The Mac keeps the
// names its keys and files are under, and carries its settings over once;
// the iPhone's are its own, apart from the app it replaces.
import Foundation

enum RenamedAppTest {
    static func run() {
        check(MacShared.appService == "org.vulti.mac" && MacShared.keychainService == "org.vulti.shared",
              "the Mac's keychain names are those from before the rename")
        check(!["group.org.vulti.shared", "org.vulti.shared", "org.vulti.phone"].contains {
            [PhoneShared.appGroup, PhoneShared.keychainService, PhoneShared.appService].contains($0)
        }, "the iPhone's names are not the replaced app's")

        let suite = "org.vulti.harness.renamed.\(UUID().uuidString)"
        let new = UserDefaults(suiteName: suite)!
        defer { new.removePersistentDomain(forName: suite) }
        new.set(15, forKey: "someNumber")
        let old: [String: Any] = ["sshAgent": true, "someNumber": 1]
        check(EarlierMacApp.carrySettings(old, to: new) && new.bool(forKey: "sshAgent"), "the earlier app's settings come along")
        check(new.integer(forKey: "someNumber") == 15, "a setting already made is kept")
        new.set(false, forKey: "sshAgent")
        check(!EarlierMacApp.carrySettings(old, to: new) && !new.bool(forKey: "sshAgent"), "once only")

        let fresh = suite + ".fresh"
        let none = UserDefaults(suiteName: fresh)!
        defer { none.removePersistentDomain(forName: fresh) }
        check(!EarlierMacApp.carrySettings(nil, to: none), "no earlier app: nothing to carry")
        print("renamed apps: ok")
    }
}
