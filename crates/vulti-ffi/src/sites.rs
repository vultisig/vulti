//! Which site an address, a page or a login is on (docs/SPEC.md 6.7): the
//! core's one rule (`vulti_core::sites`), for the apps. `normalize_host` is
//! the site of a page, or none.

use vulti_core::sites;

/// The host in what a person typed or a file holds, not checked:
/// "https://www.Bank.com:443/login" is "www.bank.com".
#[uniffi::export]
pub fn site_clean(address: String) -> String {
    sites::clean(&address)
}

/// What a new login's site is stored as: `site_clean`, without a leading
/// "www." that is not part of the site.
#[uniffi::export]
pub fn site_to_store(address: String) -> String {
    sites::to_store(&address)
}

/// `host` without a leading "www.", unless that would be another site
/// ("www.gov.uk", "www.com").
#[uniffi::export]
pub fn site_without_www(host: String) -> String {
    sites::without_www(&host).to_owned()
}

/// The host in an address, or none when it names no site.
#[uniffi::export]
pub fn site_typed_host(address: String) -> Option<String> {
    sites::typed_host(&address)
}

/// The site an address is on, or none: what the quick tier looks up.
#[uniffi::export]
pub fn site_lookup(address: String) -> Option<String> {
    sites::lookup(&address)
}

/// The site of a login already in a vault, by its host as stored. Hosts an
/// earlier version stored and a new login cannot have ("bank.com..") are
/// read as that version did.
#[uniffi::export]
pub fn site_of_login(host: String) -> Option<String> {
    sites::site_of_login(&host)
}

/// What Get looks up for what was typed: a bare name ("github"), the host
/// in an address, or none.
#[uniffi::export]
pub fn site_query(typed: String) -> Option<String> {
    sites::query(&typed)
}

/// The first web address in a text shared to the app that names a site.
#[uniffi::export]
pub fn site_from_text(text: String) -> Option<String> {
    sites::from_text(&text).map(str::to_owned)
}

/// What the list shows, sorts and searches a login by.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SiteLabels {
    /// Its registrable domain: "beta.foreflight.com" is "foreflight.com".
    pub shown: String,
    /// What search matches it by: "foreflight".
    pub name: String,
    /// What site rows group logins by.
    pub key: String,
}

#[uniffi::export]
pub fn site_labels(host: String) -> SiteLabels {
    let l = sites::labels(&host);
    SiteLabels {
        shown: l.shown,
        name: l.name,
        key: l.key,
    }
}
