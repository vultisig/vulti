//! Gathering scanned one-time codes and saving them (`vulti_core::code_import`).
//! What to do comes back by a code's place and a login's id: no code.

use crate::password_import::Wiped;
use crate::{Entry, ImportedCodes, Totp};
use std::collections::HashMap;
use vulti_core::code_import::{self as import, Action, ScanError};
use vulti_core::{totp, vault};
use zeroize::Zeroizing;

/// Why a scanned QR code gives no one-time code.
#[derive(Clone, Copy, Debug, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum CodeScanError {
    /// A Google Authenticator transfer code that does not read.
    #[error("that transfer code can't be read")]
    Transfer,
    /// An `otpauth://` link that does not read.
    #[error("that one-time-code link can't be read")]
    Link,
    #[error("not a one-time code")]
    NoCode,
}

/// One scanned QR code: a Google Authenticator transfer code (one of several,
/// see `parse_code_transfer`), or a single `otpauth://` link.
#[uniffi::export]
pub fn read_scanned_code(text: String) -> Result<ImportedCodes, CodeScanError> {
    let codes = import::read_scanned(&Zeroizing::new(text)).map_err(|e| match e {
        ScanError::Transfer => CodeScanError::Transfer,
        ScanError::Link => CodeScanError::Link,
        ScanError::NoCode => CodeScanError::NoCode,
    })?;
    Ok(codes.into())
}

/// Which of `fresh`, by their place, are not among `held` or earlier in
/// `fresh`: a QR code may be scanned twice.
#[uniffi::export]
pub fn codes_not_held(held: Wiped<Vec<Totp>>, fresh: Wiped<Vec<Totp>>) -> Vec<u32> {
    let (held, fresh) = (core(held), core(fresh));
    let new = import::not_held(&held, &fresh);
    new.into_iter().map(|i| i as u32).collect()
}

/// The site a new login starts with, from its code's issuer: the host it
/// names, or empty. With `guess`, for a form where the user sees it and can
/// correct it, a bare name gets ".com".
#[uniffi::export]
pub fn code_site(issuer: String, guess: bool) -> String {
    import::issuer_site(&issuer, guess)
}

/// What an import does with one code.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum CodeAction {
    /// It is in the vault already.
    Nothing,
    /// Onto this login, which has no code.
    Attach { entry_id: String },
    /// Onto a new login with this site, or none.
    NewLogin { site: String },
}

/// What an import does with each of `codes`: as `plan_code_import` has it, and
/// where that leaves a code to the user as `chosen` says (the code's place to
/// a login's id, empty for a new login). A code that has no place goes onto a
/// new login, so that none is lost.
#[uniffi::export]
pub fn code_import_actions(
    entries: Wiped<Vec<Entry>>,
    codes: Wiped<Vec<Totp>>,
    chosen: HashMap<u32, String>,
) -> Vec<CodeAction> {
    let entries: Vec<vault::Entry> = entries.0.into_iter().map(Into::into).collect();
    let (entries, codes) = (Zeroizing::new(entries), core(codes));
    let chosen = chosen.into_iter().map(|(i, id)| (i as usize, id)).collect();
    import::actions(&entries, &codes, &chosen)
        .into_iter()
        .map(|a| match a {
            Action::Nothing => CodeAction::Nothing,
            Action::Attach(entry_id) => CodeAction::Attach { entry_id },
            Action::NewLogin(site) => CodeAction::NewLogin { site },
        })
        .collect()
}

/// The core's codes, wiped when dropped. The texts are moved, not copied.
fn core(codes: Wiped<Vec<Totp>>) -> Zeroizing<Vec<totp::Totp>> {
    Zeroizing::new(codes.0.into_iter().map(Into::into).collect())
}
