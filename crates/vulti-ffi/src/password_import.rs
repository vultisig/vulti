//! Importing logins from another password manager (`vulti_core::password_import`;
//! docs/APP-UI.md "Importing passwords"). The logins stay in here: an app gets
//! what its sheet shows, and the entries themselves only to save them.
//!
//! UniFFI passes a call's arguments and its answer through buffers that it
//! frees as they are. `Wiped` wipes the one an argument came in, and makes the
//! one an answer goes out in without leaving a copy. That last buffer is freed
//! by the app's side of the binding, which does not wipe it.

use crate::{
    Entry, FileRef, Item, Passkey, PastPassword, Result, SecondFactor, Totp, UniFfiTag, VultiError,
};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use uniffi::{Lift, Lower, LowerReturn, MetadataBuffer, RustBuffer, RustCallError, TypeId};
use vulti_core::password_import as import;
use vulti_core::rng::OsRng;
use vulti_core::vault;
use zeroize::{Zeroize, Zeroizing};

/// Why a file could not be imported. The apps have the words.
#[derive(Clone, Copy, Debug, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum LoginImportError {
    #[error("not a text file")]
    NotText,
    /// No column of a site, a username or a password.
    #[error("no known column")]
    NoColumns,
    #[error("no logins")]
    Empty,
    #[error("too large")]
    TooLarge,
}

impl From<import::ImportError> for LoginImportError {
    fn from(e: import::ImportError) -> Self {
        match e {
            import::ImportError::NotText => Self::NotText,
            import::ImportError::NoColumns => Self::NoColumns,
            import::ImportError::Empty => Self::Empty,
            import::ImportError::TooLarge => Self::TooLarge,
        }
    }
}

/// One login of an app exchange.
#[derive(uniffi::Record)]
pub struct LoginImportRow {
    pub title: String,
    pub url: String,
    pub username: String,
    pub password: String,
    pub notes: String,
    /// One-time-code setups, one a line: `otpauth://` links or setup keys.
    pub otp: String,
}

/// What an import comes to.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct LoginImportCounts {
    /// New logins, ready to save.
    pub new: u32,
    /// Rows already in the vault (same site, username and password).
    pub duplicates: u32,
    /// Of those, the ones with a note or a code the vault's login has not.
    pub other: u32,
    /// Rows repeating an earlier row of the same file, imported once.
    pub repeated: u32,
    /// Of those, the ones whose note or code was added to the first's.
    pub added: u32,
    /// Rows with nothing in them.
    pub unusable: u32,
    /// Not one row of the file has a password: the column may have a name
    /// Vulti does not know. Never of an app exchange.
    pub no_passwords: bool,
}

/// A new login as the sheet lists it.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ListedLogin {
    /// Empty for a note.
    pub host: String,
    pub username: String,
}

/// The largest file an import reads, in bytes.
#[uniffi::export]
pub fn max_password_import() -> u64 {
    import::MAX_BYTES as u64
}

/// An import read and planned, waiting to be saved. It holds every new login
/// with its password, until `wipe` or until it is dropped.
#[derive(uniffi::Object)]
pub struct LoginImport {
    counts: LoginImportCounts,
    entries: Mutex<Option<Vec<Zeroizing<vault::Entry>>>>,
}

/// A password manager's CSV export as new logins, minus duplicates of
/// `existing` and of each other. `now` is every login's date added.
#[uniffi::export]
pub fn plan_password_import(
    data: Wiped<Vec<u8>>,
    existing: Wiped<Vec<Entry>>,
    now: u64,
) -> std::result::Result<Arc<LoginImport>, LoginImportError> {
    let plan = import::plan_file(
        Zeroizing::new(data.0),
        core(existing).iter().map(|e| &**e),
        now,
        &mut OsRng,
    )?;
    Ok(LoginImport::of(plan))
}

/// The same for the rows of an app exchange.
#[uniffi::export]
pub fn plan_import_rows(
    rows: Wiped<Vec<LoginImportRow>>,
    existing: Wiped<Vec<Entry>>,
    now: u64,
) -> Arc<LoginImport> {
    let texts = |r: LoginImportRow| {
        Zeroizing::new([r.title, r.url, r.username, r.password, r.notes, r.otp])
    };
    let rows: Vec<_> = rows.0.into_iter().map(texts).collect();
    let rows = rows.iter().map(|r| {
        let [title, url, username, password, notes, otp] = r.each_ref().map(String::as_str);
        import::Row {
            title,
            url,
            username,
            password,
            notes,
            otp,
        }
    });
    let existing = core(existing);
    LoginImport::of(import::plan_rows(
        rows,
        existing.iter().map(|e| &**e),
        now,
        &mut OsRng,
    ))
}

/// Which of `entries`, by their place, an import would not take for one of
/// `existing`.
#[uniffi::export]
pub fn import_not_in(existing: Wiped<Vec<Entry>>, entries: Wiped<Vec<Entry>>) -> Vec<u32> {
    let (existing, entries) = (core(existing), core(entries));
    import::not_in(existing.iter().map(|e| &**e), entries.iter().map(|e| &**e))
        .into_iter()
        .map(|i| i as u32)
        .collect()
}

/// A login as the + form makes it: a new id, added `now`, the site as a new
/// login's is stored (`site_to_store`), the username without spaces at its
/// ends. `login_page` is an address the user gave (`normalize_login_url`),
/// empty for none.
#[uniffi::export]
#[allow(clippy::too_many_arguments)]
pub fn new_login(
    site: String,
    username: String,
    password: String,
    notes: String,
    quick: bool,
    totp: Option<Totp>,
    login_page: String,
    now: u64,
) -> Wiped<Entry> {
    // The site and the page may be an address with a password in it.
    let (site, page) = (Zeroizing::new(site), Zeroizing::new(login_page));
    let username = Zeroizing::new(username);
    let mut e = import::new_login(
        import::NewLogin {
            site: &site,
            username: &username,
            password,
            notes,
            quick,
            totp: totp.map(Into::into),
            login_page: &page,
        },
        now,
        &mut OsRng,
    );
    Wiped(std::mem::take(&mut *e).into())
}

impl LoginImport {
    fn of(plan: import::Plan) -> Arc<Self> {
        Arc::new(Self {
            counts: LoginImportCounts {
                new: plan.entries.len() as u32,
                duplicates: plan.duplicates as u32,
                other: plan.other as u32,
                repeated: plan.repeated as u32,
                added: plan.added as u32,
                unusable: plan.unusable as u32,
                no_passwords: plan.no_passwords,
            },
            entries: Mutex::new(Some(plan.entries)),
        })
    }

    fn held(&self) -> MutexGuard<'_, Option<Vec<Zeroizing<vault::Entry>>>> {
        self.entries.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

#[uniffi::export]
impl LoginImport {
    pub fn counts(&self) -> LoginImportCounts {
        self.counts
    }

    /// The first `most` new logins, for the sheet.
    pub fn listed(&self, most: u32) -> Vec<ListedLogin> {
        let held = self.held();
        let entries = held.iter().flatten().take(most as usize);
        entries
            .map(|e| ListedLogin {
                host: e.host.clone(),
                username: e.username.clone(),
            })
            .collect()
    }

    /// The new logins to save: all but those that reached the vault
    /// (`existing`) since the import was planned. `NotFound` after `wipe`.
    pub fn to_save(&self, existing: Wiped<Vec<Entry>>) -> Result<Wiped<Vec<Entry>>> {
        let existing = core(existing);
        let held = self.held();
        let entries = held.as_ref().ok_or(VultiError::NotFound)?;
        let fresh = import::not_in(existing.iter().map(|e| &**e), entries.iter().map(|e| &**e));
        let copy = |i: usize| Entry::from(vault::Entry::clone(&entries[i]));
        Ok(Wiped(fresh.into_iter().map(copy).collect()))
    }

    /// Wipes the logins: they are saved, or will not be.
    pub fn wipe(&self) {
        *self.held() = None;
    }
}

/// The core's entries, wiped when dropped. The texts are moved, not copied.
fn core(entries: Wiped<Vec<Entry>>) -> Vec<Zeroizing<vault::Entry>> {
    let entries = entries.0.into_iter();
    entries.map(|e| Zeroizing::new(e.into())).collect()
}

// ------------------------------------------------- secrets across the binding

/// A `T` that crosses the binding as any other, but leaves nothing of itself in
/// the memory it passed through on this side.
pub struct Wiped<T>(pub T);

impl<T: TypeId<UniFfiTag>> TypeId<UniFfiTag> for Wiped<T> {
    const TYPE_ID_META: MetadataBuffer = T::TYPE_ID_META;
}

// SAFETY: it reads and writes the bytes T itself does.
unsafe impl<T: Lift<UniFfiTag>> Lift<UniFfiTag> for Wiped<T> {
    type FfiType = RustBuffer;

    fn try_lift(buffer: RustBuffer) -> uniffi::Result<Self> {
        let buffer = Zeroizing::new(buffer.destroy_into_vec());
        let mut rest = buffer.as_slice();
        let value = Self::try_read(&mut rest)?;
        if !rest.is_empty() {
            uniffi::deps::anyhow::bail!("junk after an argument");
        }
        Ok(value)
    }

    fn try_read(rest: &mut &[u8]) -> uniffi::Result<Self> {
        T::try_read(rest).map(Self)
    }
}

/// How an answer is written with nothing of it left behind.
trait WriteWiped: Sized {
    /// At least as many bytes as `write_wiped` writes.
    fn room(&self) -> usize;
    /// The bytes `Lower::write` writes; then the texts are wiped.
    fn write_wiped(self, out: &mut Vec<u8>);
}

// SAFETY: it writes the bytes T itself does (a test compares them).
unsafe impl<T: WriteWiped> Lower<UniFfiTag> for Wiped<T> {
    type FfiType = RustBuffer;

    fn lower(value: Self) -> RustBuffer {
        // In one piece: a buffer that grows leaves its old one behind.
        let mut out = Vec::with_capacity(value.0.room());
        value.0.write_wiped(&mut out);
        RustBuffer::from_vec(out)
    }

    fn write(value: Self, out: &mut Vec<u8>) {
        value.0.write_wiped(out);
    }
}

// SAFETY: as Lower.
unsafe impl<T: WriteWiped> LowerReturn<UniFfiTag> for Wiped<T> {
    type ReturnType = RustBuffer;

    fn lower_return(value: Self) -> std::result::Result<RustBuffer, RustCallError> {
        Ok(Self::lower(value))
    }
}

impl WriteWiped for Vec<Entry> {
    fn room(&self) -> usize {
        4 + self.iter().map(WriteWiped::room).sum::<usize>()
    }

    fn write_wiped(self, out: &mut Vec<u8>) {
        put(self.len() as i32, out);
        for e in self {
            e.write_wiped(out);
        }
    }
}

fn put<T: Lower<UniFfiTag>>(value: T, out: &mut Vec<u8>) {
    T::write(value, out);
}

fn put_text(mut s: String, out: &mut Vec<u8>) {
    put(s.len() as i32, out);
    out.extend_from_slice(s.as_bytes());
    s.zeroize();
}

impl WriteWiped for Entry {
    fn room(&self) -> usize {
        let code = self.totp.as_ref();
        let texts = [
            &self.id,
            &self.host,
            &self.username,
            &self.password,
            &self.notes,
        ];
        let code = code.map_or(0, |t| t.secret.len() + t.issuer.len() + t.account.len());
        let page = self.login_url.as_ref().map_or(0, String::len);
        // The rest of a new login's fields are numbers, and nothing.
        texts.iter().map(|s| s.len()).sum::<usize>() + code + page + 256
    }

    fn write_wiped(self, out: &mut Vec<u8>) {
        // Every field, in the order UniFFI writes them: theirs.
        let Self {
            id,
            host,
            username,
            password,
            notes,
            quick,
            created_at,
            updated_at,
            deleted,
            file,
            totp,
            passkey,
            edit_of,
            password_history,
            item,
            login_url,
            owner_code,
            retired_at,
            second_factor,
            keeps_password,
            changes,
            note_line,
            label,
            alt_hosts,
            agent_change,
        } = self;
        for s in [id, host, username, password, notes] {
            put_text(s, out);
        }
        put(quick, out);
        put(created_at, out);
        put(updated_at, out);
        put(deleted, out);
        put::<Option<FileRef>>(file, out);
        put(totp.is_some(), out);
        if let Some(t) = totp {
            let Totp {
                secret,
                issuer,
                account,
                digits,
                period,
                algorithm,
                piece,
                alone,
                fixed,
            } = t;
            for s in [secret, issuer, account] {
                put_text(s, out);
            }
            put(digits, out);
            put(period, out);
            put(algorithm, out);
            put(piece, out);
            put(alone, out);
            put(fixed, out);
        }
        put::<Option<Passkey>>(passkey, out);
        put(edit_of, out);
        put::<Vec<PastPassword>>(password_history, out);
        put::<Option<Item>>(item, out);
        put(login_url.is_some(), out);
        if let Some(page) = login_url {
            put_text(page, out);
        }
        put(owner_code, out);
        put(retired_at, out);
        put::<Option<SecondFactor>>(second_factor, out);
        put(keeps_password, out);
        put(changes, out);
        put(note_line, out);
        put(label, out);
        put(alt_hosts, out);
        put(agent_change, out);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn login() -> Entry {
        let totp = crate::totp_from_secret("GEZDGNBVGY3TQOJQ".into(), "B".into(), "me".into());
        let e = new_login(
            "https://www.bank.com/login".into(),
            " me ".into(),
            " p ".into(),
            "n\u{e9}".into(),
            true,
            Some(totp.unwrap()),
            "https://www.bank.com/login".into(),
            7,
        );
        e.0
    }

    /// The apps read what `Wiped` writes as they read any entry, so the bytes
    /// must be UniFFI's own, for every field an entry can have.
    #[test]
    fn an_entry_is_written_as_uniffi_writes_it() {
        let full = Entry {
            file: Some(FileRef::from(vulti_core::blob::FileRef::default())),
            passkey: None,
            edit_of: Some("o".into()),
            password_history: vec![PastPassword {
                password: "old".into(),
                replaced_at: 2,
            }],
            item: Some(vulti_core::item::Item::default().into()),
            owner_code: true,
            retired_at: 3,
            second_factor: Some(SecondFactor {
                method: "sms".into(),
                detail: "d".into(),
            }),
            keeps_password: true,
            changes: vec!["notes".into()],
            note_line: "l".into(),
            label: "work".into(),
            alt_hosts: vec!["a.com".into(), "b.com".into()],
            agent_change: true,
            ..login()
        };
        for e in [login(), full, Entry::default()] {
            let all = vec![e.clone(), Entry::default(), e];
            let mut theirs = Vec::new();
            <Vec<Entry> as Lower<UniFfiTag>>::write(all.clone(), &mut theirs);
            let ours = Wiped::lower(Wiped(all)).destroy_into_vec();
            assert!(ours == theirs);
        }
    }

    #[test]
    fn the_plan_is_held_until_it_is_wiped() {
        let csv = "url,username,password\na.com,me,1\nb.com,me,2\nb.com,me,2\n,,\n";
        let p = plan_password_import(Wiped(csv.into()), Wiped(vec![]), 5).unwrap();
        let counts = LoginImportCounts {
            new: 2,
            duplicates: 0,
            other: 0,
            repeated: 1,
            added: 0,
            unusable: 1,
            no_passwords: false,
        };
        assert_eq!(p.counts(), counts);
        let listed: Vec<String> = p.listed(1).into_iter().map(|l| l.host).collect();
        assert_eq!(listed, ["a.com"]);
        let all = p.to_save(Wiped(vec![])).unwrap().0;
        let b = p.to_save(Wiped(all[..1].to_vec())).unwrap().0;
        assert_eq!(b, all[1..]);
        assert_eq!((b[0].created_at, b[0].password.as_str()), (5, "2"));
        assert_eq!(import_not_in(Wiped(b), Wiped(all)), [0]);
        p.wipe();
        assert!(matches!(
            p.to_save(Wiped(vec![])),
            Err(VultiError::NotFound)
        ));
        assert!(p.listed(9).is_empty());
        assert_eq!(p.counts(), counts);
    }

    #[test]
    fn a_new_login() {
        let e = login();
        assert_eq!((e.host.as_str(), e.username.as_str()), ("bank.com", "me"));
        assert_eq!((e.password.as_str(), e.notes.as_str()), (" p ", "n\u{e9}"));
        assert_eq!(e.login_url.as_deref(), Some("https://www.bank.com/login"));
        assert_eq!((e.id.len(), e.created_at, e.updated_at), (32, 7, 7));
    }
}
