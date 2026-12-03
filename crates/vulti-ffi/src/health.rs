//! Password health (vulti_core::health): computed from the unlocked
//! entries, never stored. The apps call it only while unlocked, and the
//! breach check's fetches (prefixes out, ranges back) are theirs to make.

use crate::Entry;
use std::collections::HashMap;
use vulti_core::{health, vault};

/// What is wrong with one login.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct LoginHealth {
    /// The entry's id.
    pub id: String,
    /// How many logins (this one included) share its password; 0 if none.
    pub reused: u32,
    /// Weak: one line saying how long guessing it takes. `None` if not weak.
    pub weak: Option<String>,
    /// The login has no one-time code.
    pub no_totp: bool,
    /// Unchanged for over `health_old_after_days()` days.
    pub old: bool,
    /// Times the password is in Have I Been Pwned's list (0: not found or not
    /// checked).
    pub breaches: u64,
    /// Uses in the last 90 days, every device (SPEC.md 6.28).
    pub uses: u32,
    /// Not used or edited for half a year: its last use or edit (Unix
    /// seconds); 0 otherwise, and until the vault has counted half a year.
    pub unused_since: u64,
}

/// `password_health`'s result: the flagged logins and how many have each
/// issue (a login can have several).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PasswordHealth {
    /// Flagged logins only, in the order the entries were given.
    pub logins: Vec<LoginHealth>,
    pub reused: u32,
    pub weak: u32,
    pub no_totp: u32,
    pub old: u32,
    pub breached: u32,
    /// Not used for half a year: Retire them (SPEC.md 6.28).
    pub unused: u32,
    /// Logins looked at (live, not files, with a password).
    pub checked: u32,
    /// Flagged for the password itself (breached, reused, weak or old; not
    /// for a missing code alone): the number beside "Password health".
    pub at_risk: u32,
}

/// The health of the unlocked vault's logins at `now` (Unix seconds).
/// `ranges`: the breach check's replies by prefix (`breach_prefixes`); empty
/// when the check is off. A missing prefix counts as not breached. `usage`:
/// `VaultContents.usage`, for each login's uses and the unused ones; the
/// logins whose password wants changing come first, most used first.
#[uniffi::export(default(usage = []))]
pub fn password_health(
    entries: Vec<Entry>,
    now: u64,
    ranges: HashMap<String, String>,
    usage: Vec<crate::UsageRecord>,
) -> PasswordHealth {
    let entries: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
    let records = crate::usage_records(&usage);
    let summary = vulti_core::usage::summary(&records, now);
    let r = health::analyze_with_usage(&entries, now, &ranges, &summary);
    PasswordHealth {
        logins: r
            .logins
            .into_iter()
            .map(|l| LoginHealth {
                id: l.id,
                reused: l.reused,
                weak: l.weak,
                no_totp: l.no_totp,
                old: l.old,
                breaches: l.breaches,
                uses: l.uses,
                unused_since: l.unused_since,
            })
            .collect(),
        reused: r.reused,
        weak: r.weak,
        no_totp: r.no_totp,
        old: r.old,
        breached: r.breached,
        unused: r.unused,
        checked: r.checked,
        at_risk: r.at_risk,
    }
}

/// What the breach check asks Have I Been Pwned for: the first five hex
/// characters of each distinct password's SHA-1, sorted. Fetch
/// `https://api.pwnedpasswords.com/range/<prefix>` with `Add-Padding: true`
/// for each and pass the bodies to `password_health`.
#[uniffi::export]
pub fn breach_prefixes(entries: Vec<Entry>) -> Vec<String> {
    let entries: Vec<vault::Entry> = entries.into_iter().map(Into::into).collect();
    health::breach_prefixes(&entries)
}

/// "Change password on site": `https://<host>/`, or `None` without a host.
#[uniffi::export]
pub fn change_password_url(host: String) -> Option<String> {
    health::change_password_url(&host)
}

/// Days after which an unchanged login counts as old (365).
#[uniffi::export]
pub fn health_old_after_days() -> u32 {
    (health::OLD_AFTER_SECS / 86_400) as u32
}
