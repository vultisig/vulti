// The app's names for the core's site rule (crates/vulti-core/tests/sites.rs
// tests the rule).
import Foundation

enum SitesTest {
    static func run() {
        print("== sites")
        check(Sites.clean("https://www.Bank.com:443/login") == "www.bank.com" && Sites.lookupHost("bank.com?u=https://evil.com") == "bank.com"
              && Sites.lookupHost("https://evil.com\\@bank.com") == nil, "an address is on the site a browser opens")
        check(Sites.site("https://www.gov.uk/x") == "www.gov.uk" && Sites.site("www.bank.com") == "bank.com", "www. is kept where the site differs without it")
        check(Sites.shown("login.bbc.co.uk") == "bbc.co.uk" && Sites.rootName("login.bbc.co.uk") == "bbc" && Sites.rootKey("login.bbc.co.uk") == "bbc.co.uk",
              "a login is listed and found by its site")
        let old = Entry(id: "1", host: "bank.com..", username: "ann", password: "pw", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        check(Sites.lookupHost("bank.com..") == nil && Sites.ofLogin("bank.com..") == "bank.com"
              && EntryList.logins([old], site: "www.bank.com", username: "ann").count == 1, "a login saved as \"bank.com..\" is bank.com's; a page there is not")
    }
}
