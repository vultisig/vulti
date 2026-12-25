//! Importing logins from another password manager (docs/APP-UI.md
//! "Importing passwords"): a CSV export, or the rows of an app exchange.
//! The apps show what a [`Plan`] holds and save its entries in one batch.
//!
//! Columns are found by name, so every export with a header row that names
//! them as one of these does reads: Apple Passwords and Safari, Chrome,
//! Firefox, Bitwarden, 1Password, Dashlane and RoboForm. Keeper's has no
//! header, and is known by its shape. A folder is not read.
//!
//! The file is taken apart where it lies: a field is a part of its text, and
//! no other copy of a password is made than the entry's own and the one it
//! is told apart by. All of them are wiped when dropped, and nothing here
//! has a `Debug` that prints one.

use crate::csv::Text;
use crate::login_page::normalize_login_url;
use crate::sites::{clean, key as site_key, lower_chars, to_store, trim};
use crate::totp::{parse_otpauth, Totp};
use crate::vault::Entry;
use rand_core::CryptoRng;
use std::borrow::Borrow;
use std::collections::hash_map::Entry as Slot;
use std::collections::{HashMap, HashSet};
use zeroize::{Zeroize, Zeroizing};

/// Largest file read: a password export is far smaller.
pub const MAX_BYTES: usize = 32 << 20;

/// Why a file could not be imported. The apps have the words.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ImportError {
    /// Not UTF-8.
    NotText,
    /// No column of a site, a username or a password, and not Keeper's shape.
    NoColumns,
    /// Not one login in it.
    Empty,
    /// Over [`MAX_BYTES`].
    TooLarge,
}

/// One login to import: a CSV row, or an exchanged item. (No `Debug`: it
/// would print the password.)
#[derive(Clone, Copy, Default)]
pub struct Row<'a> {
    pub title: &'a str,
    pub url: &'a str,
    pub username: &'a str,
    pub password: &'a str,
    pub notes: &'a str,
    /// One-time-code setups, one a line: `otpauth://` links or setup keys.
    pub otp: &'a str,
}

/// What an import comes to, before anything is saved.
#[derive(Default)]
pub struct Plan {
    /// The new logins, ready to save.
    pub entries: Vec<Zeroizing<Entry>>,
    /// Rows already in the vault (same site, username and password).
    pub duplicates: usize,
    /// Of those, the ones with a note or a code the vault's login has not.
    pub other: usize,
    /// Rows repeating an earlier row of the same file, imported once.
    pub repeated: usize,
    /// Of those, the ones whose note or code was added to the first's.
    pub added: usize,
    /// Rows with nothing in them.
    pub unusable: usize,
    /// Not one row of the file has a password: the column may have a name
    /// that is not known here.
    pub no_passwords: bool,
}

// ------------------------------------------------------------------ the file

/// A CSV file taken apart: its fields one after the other, and where each
/// field and each row ends.
struct Table<'a> {
    text: &'a str,
    /// Where each field ends in `text`; the next one starts there.
    ends: Vec<u32>,
    /// How many fields there are up to the end of each row.
    rows: Vec<u32>,
}

/// RFC 4180 CSV: quoted fields may hold commas, quotes (`""`) and line
/// breaks; CRLF, LF or CR line ends; byte-order marks at the start are
/// ignored, and so are empty lines. A quote may also start or end within a
/// field, and one that is never closed runs to the end of the file.
///
/// What a field reads as is never longer than how it is written, so it is
/// written back over the file. `data` is at most [`MAX_BYTES`] long.
fn parse(data: &mut [u8]) -> Result<Table<'_>, ImportError> {
    std::str::from_utf8(data).map_err(|_| ImportError::NotText)?;
    let (mut ends, mut rows) = (Vec::new(), Vec::new());
    let mut read = 0;
    while data[read..].starts_with("\u{FEFF}".as_bytes()) {
        read += 3;
    }
    let mut written = 0;
    // Where the field starts in the text, and the row in `ends`.
    let (mut field, mut row) = (0, 0);
    let mut quoted = false;
    let end_row = |ends: &mut Vec<u32>, rows: &mut Vec<u32>, row: &mut usize, field, written| {
        ends.push(written as u32);
        if ends.len() == *row + 1 && field == written {
            ends.pop();
        } else {
            rows.push(ends.len() as u32);
        }
        *row = ends.len();
    };
    while let Some(&b) = data.get(read) {
        let next = data.get(read + 1).copied();
        read += 1;
        match b {
            b'"' if !quoted => quoted = true,
            b'"' if next != Some(b'"') => quoted = false,
            b',' if !quoted => {
                ends.push(written as u32);
                field = written;
            }
            b'\r' | b'\n' if !quoted => {
                end_row(&mut ends, &mut rows, &mut row, field, written);
                field = written;
                read += usize::from(b == b'\r' && next == Some(b'\n'));
            }
            _ => {
                // The second of two quotes in a quoted field.
                read += usize::from(b == b'"');
                data[written] = b;
                written += 1;
            }
        }
    }
    if field < written || row < ends.len() {
        end_row(&mut ends, &mut rows, &mut row, field, written);
    }
    // Only whole ASCII characters were left out, so this is text as before.
    let text = std::str::from_utf8(&data[..written]).map_err(|_| ImportError::NotText)?;
    Ok(Table { text, ends, rows })
}

/// One row of a [`Table`].
#[derive(Clone, Copy)]
struct Fields<'a> {
    text: &'a str,
    start: usize,
    ends: &'a [u32],
}

impl<'a> Table<'a> {
    fn row(&'a self, i: usize) -> Fields<'a> {
        let first = i.checked_sub(1).map_or(0, |i| self.rows[i] as usize);
        Fields {
            text: self.text,
            start: first.checked_sub(1).map_or(0, |i| self.ends[i] as usize),
            ends: &self.ends[first..self.rows[i] as usize],
        }
    }

    fn rows(&'a self, from: usize) -> impl Iterator<Item = Fields<'a>> {
        (from..self.rows.len()).map(|i| self.row(i))
    }
}

impl<'a> Fields<'a> {
    /// The field as the file has it; empty in a row that ends before it.
    fn raw(&self, i: usize) -> &'a str {
        let Some(end) = self.ends.get(i) else {
            return "";
        };
        let start = i
            .checked_sub(1)
            .map_or(self.start, |i| self.ends[i] as usize);
        &self.text[start..*end as usize]
    }

    fn cell(&self, i: Option<usize>) -> &'a str {
        i.map_or("", |i| trim(self.raw(i)))
    }

    /// A password as the export has it: its spaces are part of it, and only
    /// line ends at its ends go.
    fn password(&self, i: Option<usize>) -> &'a str {
        i.map_or("", |i| self.raw(i).trim_matches(['\r', '\n']))
    }

    /// A note or a custom field's value as the export has it (it may hold a
    /// secret, spaces and all); empty when there is nothing but space.
    fn kept(&self, i: Option<usize>) -> &'a str {
        i.map_or("", |i| unless_blank(self.raw(i)))
    }
}

fn unless_blank(s: &str) -> &str {
    if trim(s).is_empty() {
        ""
    } else {
        s
    }
}

/// Whether `s` is `name` but for capitals (`sites::lower`). It makes no copy:
/// in a file without a header, what is asked about may be a password.
fn named(s: &str, name: &str) -> bool {
    lower_chars(s).eq(name.chars())
}

/// The names a column goes by, the one that counts most first: Apple
/// Passwords, Chrome, Firefox, Bitwarden (`login_`...), 1Password, Dashlane
/// (`otpSecret`, `otpUrl`) and RoboForm (`Pwd`, `Note`).
const NAMES: [&[&str]; 6] = [
    &["title", "name"],
    &["url", "website", "login_uri", "web site", "login url"],
    &["username", "user name", "login", "login_username", "email"],
    &["password", "login_password", "pwd"],
    &["notes", "note", "comments", "extra"],
    &[
        "otpauth",
        "otp",
        "totp",
        "login_totp",
        "otpsecret",
        "otpurl",
    ],
];
/// Dashlane's secondary logins: kept in the notes so nothing is lost.
const EXTRAS: [&str; 2] = ["username2", "username3"];

/// Where each column is, by the header row.
struct Columns {
    title: Option<usize>,
    url: Option<usize>,
    username: Option<usize>,
    password: Option<usize>,
    notes: Option<usize>,
    otp: Option<usize>,
    extras: Vec<usize>,
}

impl Columns {
    fn of(header: Fields) -> Option<Self> {
        // The place in its names of each column's best name so far, and where
        // that one is first.
        let mut best = [None; NAMES.len()];
        let mut extras = Vec::new();
        let cells = (0..header.ends.len()).map(|i| (i, header.cell(Some(i))));
        for (i, cell) in cells.filter(|(_, c)| !c.is_empty()) {
            for (best, names) in best.iter_mut().zip(NAMES) {
                let place = names.iter().position(|n| named(cell, n));
                if let Some(place) = place.filter(|p| best.is_none_or(|(b, _)| *p < b)) {
                    *best = Some((place, i));
                }
            }
            if EXTRAS.iter().any(|n| named(cell, n)) {
                extras.push(i);
            }
        }
        let [title, url, username, password, notes, otp] = best.map(|b| b.map(|(_, i)| i));
        let known = url.is_some() || username.is_some() || password.is_some();
        known.then_some(Self {
            title,
            url,
            username,
            password,
            notes,
            otp,
            extras,
        })
    }

    /// The row's login; `notes` is where its notes are put together.
    fn read<'a>(&self, row: Fields<'a>, notes: &'a mut Text) -> Row<'a> {
        add_line(notes, row.kept(self.notes));
        // In order, so a short row is done with where it ends.
        for i in self.extras.iter().take_while(|i| **i < row.ends.len()) {
            add_line(notes, row.cell(Some(*i)));
        }
        Row {
            title: row.cell(self.title),
            url: row.cell(self.url),
            username: row.cell(self.username),
            password: row.password(self.password),
            notes: notes.as_str(),
            otp: row.cell(self.otp),
        }
    }
}

/// `line`, if there is one, under what `notes` holds already.
fn add_line(notes: &mut Text, line: &str) {
    if !line.is_empty() {
        if !notes.as_str().is_empty() {
            notes.push('\n');
        }
        notes.push_str(line);
    }
}

/// Whether rows with no header that is known look like a Keeper export: every
/// row has at least the six fixed columns, and some row carries a title with a
/// password or a site. Keeps a truly unknown CSV from being misread.
fn keeper_shaped(table: &Table) -> bool {
    table.rows(0).all(|r| r.ends.len() >= 6)
        && table.rows(0).any(|r| {
            !r.cell(Some(1)).is_empty() && (!r.kept(Some(3)).is_empty() || r.raw(4).contains('.'))
        })
}

/// Keeper's CSV has no header: folder, title, login, password, url, notes,
/// shared folder, then pairs of a custom field's name and its value. The code
/// is the field named `TFC:Keeper` or `$oneTimeCode`, holding an otpauth URI.
fn keeper_row<'a>(row: Fields<'a>, notes: &'a mut Text) -> Row<'a> {
    let mut otp = "";
    add_line(notes, row.kept(Some(5)));
    for i in (7..row.ends.len().saturating_sub(1)).step_by(2) {
        let (name, value) = (row.cell(Some(i)), row.kept(Some(i + 1)));
        if named(name, "tfc:keeper") || named(name, "$onetimecode") {
            if otp.is_empty() {
                otp = value;
            }
        } else if !name.is_empty() && !value.is_empty() {
            add_line(notes, name);
            notes.push_str(": ");
            notes.push_str(value);
        }
    }
    Row {
        // Keeper's own label. The site is the url.
        title: row.cell(Some(1)),
        url: row.cell(Some(4)),
        username: row.cell(Some(2)),
        password: row.password(Some(3)),
        notes: notes.as_str(),
        otp,
    }
}

/// A CSV file's rows as new logins, minus duplicates of `existing` and of each
/// other. `now` is every login's date added. The file is wiped.
pub fn plan_file<'e>(
    mut data: Zeroizing<Vec<u8>>,
    existing: impl IntoIterator<Item = &'e Entry>,
    now: u64,
    rng: &mut impl CryptoRng,
) -> Result<Plan, ImportError> {
    if data.len() > MAX_BYTES {
        return Err(ImportError::TooLarge);
    }
    let table = parse(&mut data)?;
    if table.rows.is_empty() {
        return Err(ImportError::Empty);
    }
    let columns = Columns::of(table.row(0));
    if columns.is_none() && !keeper_shaped(&table) {
        return Err(ImportError::NoColumns);
    }
    let mut planner = Planner::new(existing, now, rng);
    let mut passwords = false;
    for row in table.rows(usize::from(columns.is_some())) {
        let mut notes = Text::with_capacity(0);
        let row = match &columns {
            Some(c) => c.read(row, &mut notes),
            None => keeper_row(row, &mut notes),
        };
        passwords |= !row.password.is_empty();
        planner.add(&row);
    }
    let mut plan = planner.plan;
    if plan.entries.is_empty() && plan.duplicates + plan.repeated == 0 {
        return Err(ImportError::Empty);
    }
    plan.no_passwords = !passwords;
    Ok(plan)
}

// ------------------------------------------------------------------ the plan

/// Rows as new logins, minus duplicates of `existing` and of each other.
pub fn plan_rows<'e, 'r>(
    rows: impl IntoIterator<Item = Row<'r>>,
    existing: impl IntoIterator<Item = &'e Entry>,
    now: u64,
    rng: &mut impl CryptoRng,
) -> Plan {
    let mut planner = Planner::new(existing, now, rng);
    for row in rows {
        planner.add(&row);
    }
    planner.plan
}

/// Which of `entries` are not in `existing` (logins may have reached the vault
/// since they were planned), by their place.
pub fn not_in<'a>(
    existing: impl IntoIterator<Item = &'a Entry>,
    entries: impl IntoIterator<Item = &'a Entry>,
) -> Vec<usize> {
    let have = keys(existing);
    let new = |(i, e)| (!have.contains(&key(e))).then_some(i);
    entries.into_iter().enumerate().filter_map(new).collect()
}

/// [`key`]'s answer: it holds the password.
#[derive(PartialEq, Eq, Hash)]
struct Key(String);

impl Borrow<str> for Key {
    fn borrow(&self) -> &str {
        &self.0
    }
}

impl Drop for Key {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}

/// What makes two logins the same for an import: their site (what the list
/// groups by and Get matches on, so beta.example.com is example.com), username
/// and password. Without a password (a note, or a code alone), the notes and
/// code too, so two different notes are both kept (the spaces round a note
/// aside: earlier versions imported it without them). Character for character:
/// an é in one or two characters makes two usernames and two passwords, as a
/// site takes them. Only a username's capitals do not count.
fn key(e: &Entry) -> Key {
    let mut k = Text::with_capacity(e.host.len() + e.username.len() + e.password.len() + 2);
    k.push_str(&site_key(&e.host));
    k.push('\0');
    lower_chars(&e.username).for_each(|c| k.push(c));
    k.push('\0');
    k.push_str(&e.password);
    if e.password.is_empty() {
        k.push('\0');
        k.push_str(trim(&e.notes));
        k.push('\0');
        if let Some(t) = &e.totp {
            k.push_str(&secret(t));
        }
    }
    Key(k.take())
}

/// A code's setup key: a new one is kept in one form, one kept before is as it
/// was typed.
fn secret(t: &Totp) -> Zeroizing<String> {
    let new = Totp::from_secret(&t.secret, "", "").map(Zeroizing::new);
    Zeroizing::new(new.map_or_else(|_| t.secret.clone(), |mut n| std::mem::take(&mut n.secret)))
}

/// Whether both give the same numbers. A stored code's odd digits or period
/// count as `Totp::code_at` takes them. Not known, so no, of one device's
/// piece of a code and of a fixed value.
fn same_code(a: &Totp, b: &Totp) -> bool {
    let whole = |t: &Totp| t.piece == 0 && !t.fixed;
    let period = |t: &Totp| if t.period == 0 { 30 } else { t.period };
    whole(a)
        && whole(b)
        && a.algorithm == b.algorithm
        && a.digits.clamp(6, 8) == b.digits.clamp(6, 8)
        && period(a) == period(b)
        && secret(a) == secret(b)
}

/// The entries an import compares with.
fn live(e: &&Entry) -> bool {
    e.file.is_none() && !e.deleted
}

fn keys<'e>(entries: impl IntoIterator<Item = &'e Entry>) -> HashSet<Key> {
    entries.into_iter().filter(live).map(key).collect()
}

/// A login's notes, to be asked what is in them. They may be long and asked
/// often, so a line is looked up, not searched for.
struct Notes {
    /// Every line, without the space at its ends, after a line end; and one
    /// more line end.
    text: Text,
    lines: HashSet<Key>,
}

impl Notes {
    fn of(notes: &str) -> Self {
        let mut n = Self {
            text: Text::of("\n".to_owned()),
            lines: HashSet::new(),
        };
        n.add(notes);
        n
    }

    fn add(&mut self, part: &str) {
        for line in part.split('\n').map(trim) {
            self.text.push_str(line);
            self.text.push('\n');
            if !self.lines.contains(line) {
                self.lines.insert(Key(line.to_owned()));
            }
        }
    }

    /// Whether `part`'s lines are in them, one after another, whatever the
    /// space at a line's ends.
    fn have(&self, part: &str) -> bool {
        let part = trim(part);
        if !part.contains('\n') {
            return part.is_empty() || self.lines.contains(part);
        }
        let mut lines = Text::of("\n".to_owned());
        for line in part.split('\n').map(trim) {
            if !self.lines.contains(line) {
                return false;
            }
            lines.push_str(line);
            lines.push('\n');
        }
        self.text.as_str().contains(lines.as_str())
    }
}

/// The vault's logins of one [`key`].
struct Held<'e> {
    entries: Vec<&'e Entry>,
    /// Of all of them, once asked for.
    notes: Option<Notes>,
}

impl Held<'_> {
    /// Whether one of them has each of these notes, and one the code; or the
    /// notes its setup text.
    fn have(&mut self, notes: &[&str], code: Option<(&Totp, &str)>) -> bool {
        let held = self.notes.get_or_insert_with(|| {
            let mut all = Notes::of("");
            for e in &self.entries {
                all.add(&e.notes);
                // No line: the end of one's and the start of the next's are
                // not one after another.
                all.text.push_str("\0\n");
            }
            all
        });
        let mut codes = self.entries.iter().filter_map(|e| e.totp.as_ref());
        notes.iter().all(|n| held.have(n))
            && code.is_none_or(|(t, setup)| codes.any(|c| same_code(c, t)) || held.have(setup))
    }
}

/// A login of the file, for the rows that repeat it.
struct First {
    /// Its place among the plan's entries.
    at: usize,
    /// Its notes, once it is repeated.
    notes: Option<Notes>,
}

/// An `otpauth://totp/` URI, or a bare base32 setup key (some exports carry
/// only the secret). `None` for anything else, a counter-based code too.
fn one_time_code(line: &str, title: &str, username: &str) -> Option<Totp> {
    let link = "otpauth://";
    if lower_chars(line).take(link.len()).eq(link.chars()) {
        parse_otpauth(line).ok()
    } else {
        Totp::from_secret(line, title, username).ok()
    }
}

impl First {
    /// Adds what a row that repeats this login says and `into` does not have:
    /// notes, and its code. A code beside another goes to the notes, as a
    /// second one in a row does. Whether there was anything.
    fn take<'a>(
        &mut self,
        into: &mut Entry,
        mut said: Vec<&'a str>,
        code: Option<Totp>,
        setup: &'a str,
    ) -> bool {
        let held = self.notes.get_or_insert_with(|| Notes::of(&into.notes));
        let mut added = false;
        match (&into.totp, code) {
            (None, Some(code)) => {
                into.totp = Some(code);
                added = true;
            }
            (Some(old), Some(code)) => {
                if !same_code(old, &Zeroizing::new(code)) {
                    said.push(setup);
                }
            }
            (_, None) => {}
        }
        let mut notes = Text::of(std::mem::take(&mut into.notes));
        for part in said {
            if !held.have(part) {
                add_line(&mut notes, part);
                held.add(part);
                added = true;
            }
        }
        into.notes = notes.take();
        added
    }
}

struct Planner<'e, 'r, R> {
    in_vault: HashMap<Key, Held<'e>>,
    in_file: HashMap<Key, First>,
    plan: Plan,
    now: u64,
    rng: &'r mut R,
}

impl<'e, 'r, R: CryptoRng> Planner<'e, 'r, R> {
    fn new(existing: impl IntoIterator<Item = &'e Entry>, now: u64, rng: &'r mut R) -> Self {
        let mut in_vault = HashMap::new();
        for e in existing.into_iter().filter(live) {
            let held = in_vault.entry(key(e)).or_insert_with(|| Held {
                entries: Vec::new(),
                notes: None,
            });
            held.entries.push(e);
        }
        Self {
            in_vault,
            in_file: HashMap::new(),
            plan: Plan::default(),
            now,
            rng,
        }
    }

    fn add(&mut self, row: &Row) {
        let title = trim(row.title);
        let mut site = clean(row.url);
        // The row's own URL is its login page; a site read from the title
        // has none.
        let page = if site.is_empty() { "" } else { row.url };
        if site.is_empty() && !title.contains(' ') {
            site = clean(title);
        }
        // What the notes are put together from.
        let mut said = vec![if site.is_empty() { title } else { "" }];
        said.push(unless_blank(row.notes));
        // The first one-time-code setup that reads becomes the login's code;
        // any other (a second code, or one that does not parse) is kept in
        // the notes so nothing is lost.
        let (mut totp, mut setup) = (None, "");
        for line in row.otp.split(['\r', '\n']).map(trim) {
            if totp.is_none() {
                totp = one_time_code(line, title, row.username);
                if totp.is_some() {
                    setup = line;
                    continue;
                }
            }
            said.push(line);
        }
        let mut notes = Text::with_capacity(0);
        said.iter().for_each(|s| add_line(&mut notes, s));
        let notes = notes.take();
        let nothing = [&site, trim(row.username), row.password, &notes];
        if nothing.iter().all(|s| s.is_empty()) && totp.is_none() {
            self.plan.unusable += 1;
            return;
        }
        let login = NewLogin {
            site: &site,
            username: row.username,
            password: row.password.to_owned(),
            notes,
            quick: !site.is_empty(),
            totp,
            login_page: page,
        };
        let mut entry = login.entry(self.now);
        let key = key(&entry);
        if let Some(held) = self.in_vault.get_mut(&key) {
            self.plan.duplicates += 1;
            let code = entry.totp.as_ref().map(|t| (t, setup));
            self.plan.other += usize::from(!held.have(&said, code));
            return;
        }
        match self.in_file.entry(key) {
            Slot::Vacant(slot) => {
                slot.insert(First {
                    at: self.plan.entries.len(),
                    notes: None,
                });
                entry.id = new_id(self.rng);
                self.plan.entries.push(entry);
            }
            Slot::Occupied(mut slot) => {
                self.plan.repeated += 1;
                let first = slot.get_mut();
                let into = &mut self.plan.entries[first.at];
                self.plan.added += usize::from(first.take(into, said, entry.totp.take(), setup));
            }
        }
    }
}

/// What a login is made of ([`new_login`]). (No `Debug`: it would print the
/// password.)
#[derive(Default)]
pub struct NewLogin<'a> {
    /// As typed or exported: an address, or a host.
    pub site: &'a str,
    pub username: &'a str,
    pub password: String,
    pub notes: String,
    pub quick: bool,
    pub totp: Option<Totp>,
    /// An address the user gave, kept only as far as
    /// [`normalize_login_url`] keeps it; empty for none.
    pub login_page: &'a str,
}

impl NewLogin<'_> {
    /// The login without its id.
    fn entry(self, now: u64) -> Zeroizing<Entry> {
        let host = to_store(self.site);
        Zeroizing::new(Entry {
            login_url: normalize_login_url(self.login_page, &host),
            host,
            username: trim(self.username).to_owned(),
            password: self.password,
            notes: self.notes,
            quick: self.quick,
            created_at: now,
            updated_at: now,
            totp: self.totp,
            ..Entry::default()
        })
    }
}

fn new_id(rng: &mut impl CryptoRng) -> String {
    let mut id = [0; 16];
    rng.fill_bytes(&mut id);
    hex::encode(id)
}

/// A login as the + form or an import makes it: a new id, added `now`, its
/// site as [`to_store`] has it, its username without space at its ends.
pub fn new_login(login: NewLogin, now: u64, rng: &mut impl CryptoRng) -> Zeroizing<Entry> {
    let mut entry = login.entry(now);
    entry.id = new_id(rng);
    entry
}
