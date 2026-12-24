//! The vault's list (docs/APP-UI.md "The list", "Long lists", "Files"): what
//! it shows, in which order and under which heading, the search and the
//! folders. One rule for every platform.
//!
//! [`Rows`] is what the list reads of a vault's entries, and no password or
//! other secret; [`Index`] is made from it once for each change of the vault
//! and asked at each key press. Answers name entries by their place in the
//! vault (row numbers), so an app looks them up in the entries it holds.
//!
//! The order, the same on every device and in every language:
//!
//! - Text compares by [`fold`] (lower case, a final sigma as any other) and
//!   then unit by unit of UTF-16, as both apps always had it on Android.
//!   Rows: title, username, id. No accents are dropped and nothing is
//!   composed: "é" as one character or two is two texts.
//! - Files and folders compare whatever their case ([`caseless`]), character
//!   by character: "Year 10" before "Year 9".
//! - Spaces at the ends, the invisible ones too, are [`trim`]'s.
//!
//! The only Unicode tables used are Rust's own (Unicode 18 now; a test holds
//! them still) and the constants below, so the order never changes with a
//! device's system.

use crate::item::{self, Item};
use crate::sites::{self, fold, trim};
use crate::vault::{Entry, LABELS};
use std::cmp::{Ordering, Reverse};
use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::sync::{Arc, Mutex};
use zeroize::{Zeroize, Zeroizing};

/// Recent shows at most this many.
pub const RECENT_SHOWN: usize = 5;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Sort {
    Name,
    /// By when an entry was added, the newest first.
    Newest,
    /// By when it was last changed.
    Changed,
    /// Under its label, in the menu's order; no label last.
    Label,
    /// Under its username, A to Z; no username last.
    Username,
    /// Retired logins and nothing else, the last retired first.
    Retired,
}

/// The filter beside the sort menu.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Passwords,
    Files,
    /// Anything with a second factor.
    Codes,
    Cards,
    Ids,
    Wifi,
    Notes,
    Secrets,
    All,
}

pub const KINDS: [Kind; 9] = [
    Kind::Passwords,
    Kind::Files,
    Kind::Codes,
    Kind::Cards,
    Kind::Ids,
    Kind::Wifi,
    Kind::Notes,
    Kind::Secrets,
    Kind::All,
];

/// The item kinds' names in an entry, from [`Kind::Cards`] on.
const ITEM_KINDS: [&str; 5] = ["card", "identity", "wifi", "note", "secret"];

/// How a login's second factor goes: the [`Kind::Codes`] filter's own choices.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub enum Factor {
    /// A one-time code Vulti holds.
    Vulti,
    /// Sent to this address ([`fold`]ed; empty when the login names none).
    Email(String),
    /// Texted to this number: its digits.
    Number(String),
    /// An app, a key, or another way.
    Other,
    /// A login with no second factor.
    None,
}

/// The Passwords side's segments.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Pill {
    All,
    /// What other people get.
    Shared,
    /// What the decoy shows.
    Decoy,
}

/// What a screen asks for. No `Debug`: the search is the user's.
pub struct Ask<'a> {
    pub query: &'a str,
    pub sort: Sort,
    pub kind: Kind,
    /// With [`Kind::Codes`]: only logins whose second factor goes this way.
    pub factor: Option<Factor>,
    /// The Passwords side with this segment: files and notes are on the
    /// other side (a search here still finds notes; what is shared is listed
    /// whatever it is), a passkey shown with its login has no row, and a
    /// filter with nothing to choose from is [`Kind::All`]. `None`: the
    /// entries as they are.
    pub pill: Option<Pill>,
    /// When entries were opened on this device, for Recent.
    pub used: &'a [(String, u64)],
}

/// Some of an index's rows: a segment's own set.
pub struct Pick(Vec<bool>);

/// One entry, as far as the list reads it.
#[derive(PartialEq)]
struct Row {
    id: String,
    host: String,
    username: String,
    label: String,
    created: u64,
    updated: u64,
    retired: u64,
    deleted: bool,
    has_password: bool,
    totp: bool,
    /// Method and where it goes.
    second: Option<(String, String)>,
    file: Option<File>,
    item: Option<ItemRow>,
    /// A passkey's own entry: the row of the login it is shown with.
    with: Option<u32>,
}

#[derive(PartialEq)]
struct File {
    label: String,
    name: String,
    folder: String,
}

#[derive(PartialEq)]
struct ItemRow {
    /// The kind it is filtered under.
    group: String,
    note: bool,
    /// As typed; may be empty.
    title: String,
    /// What it is called.
    shown: String,
    /// `shown` is the kind's name or a type: a word an app may translate.
    word: bool,
    folder: String,
    /// [`Item::search_text`], which has no secret field.
    text: String,
    notes: String,
}

/// What the list reads of a vault's entries, in their order. Holds no
/// password, code, key or secret field, and a login's notes neither; wiped
/// when dropped.
pub struct Rows(Vec<Row>);

impl PartialEq for Rows {
    fn eq(&self, other: &Self) -> bool {
        self.0 == other.0
    }
}

impl Drop for Rows {
    fn drop(&mut self) {
        for r in &mut self.0 {
            for s in [&mut r.id, &mut r.host, &mut r.username, &mut r.label] {
                s.zeroize();
            }
            if let Some((m, d)) = &mut r.second {
                m.zeroize();
                d.zeroize();
            }
            if let Some(f) = &mut r.file {
                f.label.zeroize();
                f.name.zeroize();
                f.folder.zeroize();
            }
            if let Some(i) = &mut r.item {
                for s in [
                    &mut i.title,
                    &mut i.shown,
                    &mut i.folder,
                    &mut i.text,
                    &mut i.notes,
                ] {
                    s.zeroize();
                }
            }
        }
    }
}

impl ItemRow {
    fn of(i: &Item, notes: &str) -> Self {
        let kind = item::kind(&i.kind);
        let shown = i.display_title();
        let word = i.title.trim().is_empty()
            && kind.is_none_or(|k| shown == k.name || k.types.contains(&shown.as_str()));
        Self {
            group: kind.map_or(i.kind.as_str(), |k| k.group).to_owned(),
            note: i.kind == "note",
            title: i.title.clone(),
            shown,
            word,
            folder: i.folder.clone(),
            text: i.search_text(),
            notes: notes.to_owned(),
        }
    }
}

impl Rows {
    pub fn of(entries: &[Entry]) -> Self {
        let mut rows: Vec<Row> = entries
            .iter()
            .map(|e| Row {
                id: e.id.clone(),
                host: e.host.clone(),
                username: e.username.clone(),
                label: e.label.clone(),
                created: e.created_at,
                updated: e.updated_at,
                retired: e.retired_at,
                deleted: e.deleted,
                has_password: !e.password.is_empty(),
                totp: e.totp.is_some(),
                second: e
                    .second_factor
                    .as_ref()
                    .map(|s| (s.method.clone(), s.detail.clone())),
                file: e.file.as_ref().map(|f| File {
                    label: f.label.clone(),
                    name: f.name.clone(),
                    folder: f.folder.clone(),
                }),
                item: e.item.as_ref().map(|i| ItemRow::of(i, &e.notes)),
                with: None,
            })
            .collect();
        // Most vaults hold no passkey.
        if entries.iter().any(|e| e.passkey.is_some() && !e.deleted) {
            let at: HashMap<&str, usize> = entries
                .iter()
                .enumerate()
                .map(|(i, e)| (e.id.as_str(), i))
                .collect();
            for f in crate::passkey::folds(entries) {
                if let (Some(p), Some(l)) = (at.get(f.passkey.as_str()), at.get(f.login.as_str())) {
                    rows[*p].with = Some(*l as u32);
                }
            }
        }
        Self(rows)
    }

    pub fn len(&self) -> usize {
        self.0.len()
    }

    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }
}

impl Row {
    fn login(&self) -> bool {
        self.file.is_none() && self.item.is_none()
    }

    fn note(&self) -> bool {
        self.file.is_none() && self.item.as_ref().is_some_and(|i| i.note)
    }

    /// The folder it is in and what the Files side calls it, if it is there.
    fn filed(&self) -> Option<(&str, &str)> {
        if self.deleted {
            return None;
        }
        match (&self.file, &self.item) {
            (Some(f), _) => Some((&f.folder, &f.label)),
            (None, Some(i)) if i.note => Some((&i.folder, &i.title)),
            _ => None,
        }
    }

    /// The filters it is under, retired or not: a bit for each of [`KINDS`].
    fn kinds(&self) -> u16 {
        let is = |k: Kind| match k {
            Kind::All => true,
            Kind::Passwords => {
                self.login() && (self.has_password || !self.username.is_empty() || !self.totp)
            }
            Kind::Files => self.file.is_some(),
            Kind::Codes => self.totp || (self.second.is_some() && self.login()),
            _ => self
                .item
                .as_ref()
                .is_some_and(|i| i.group == ITEM_KINDS[k as usize - Kind::Cards as usize]),
        };
        KINDS.iter().filter(|k| is(**k)).fold(0, |b, k| b | bit(*k))
    }

    fn goes(&self, f: &Factor) -> bool {
        let to = |method: &str| match &self.second {
            Some((m, d)) if m == method => Some(d.as_str()),
            _ => None,
        };
        match f {
            Factor::Vulti => self.totp,
            Factor::Email(a) => to("email").is_some_and(|d| fold(trim(d)) == *a),
            Factor::Number(n) => to("sms").is_some_and(|d| digits(d) == *n),
            Factor::Other => self.second.is_some() && to("email").is_none() && to("sms").is_none(),
            Factor::None => {
                !self.totp && self.second.is_none() && self.kinds() & bit(Kind::Passwords) != 0
            }
        }
    }
}

fn bit(k: Kind) -> u16 {
    1 << k as u16
}

/// A site of the vault's logins.
struct Site {
    shown: String,
    /// `shown` folded, for a search with a dot in it.
    folded: String,
}

impl Drop for Site {
    fn drop(&mut self) {
        self.shown.zeroize();
        self.folded.zeroize();
    }
}

/// Searchable text, a piece after another, each ended by a NUL.
#[derive(Default)]
struct Text {
    all: Zeroizing<String>,
    /// Where each piece starts, and the end.
    starts: Vec<usize>,
}

impl Text {
    fn piece(&mut self, fields: &[&str]) {
        self.starts.push(self.all.len());
        for f in fields {
            // Not `extend`: a buffer that grows leaves its old text behind.
            let f = Zeroizing::new(fold(f));
            if self.all.capacity() < self.all.len() + f.len() + 1 {
                let mut more = String::with_capacity((self.all.len() + f.len() + 1).max(1024) * 2);
                more.push_str(&self.all);
                self.all = Zeroizing::new(more);
            }
            self.all.push_str(&f);
            self.all.push('\0');
        }
    }

    fn end(&mut self) {
        self.starts.push(self.all.len());
    }

    fn get(&self, i: usize) -> &str {
        &self.all[self.starts[i]..self.starts[i + 1]]
    }

    /// Calls `hit` with each piece that `q`, which has no NUL, is in.
    fn find(&self, q: &str, mut hit: impl FnMut(usize)) {
        let (mut from, mut i) = (0, 0);
        while let Some(at) = self.all[from..].find(q) {
            i += self.starts[i + 1..].partition_point(|s| *s <= from + at);
            hit(i);
            from = self.starts[i + 1];
        }
    }
}

/// The rows the last search found, so the next letter looks only there.
struct Found {
    q: Zeroizing<String>,
    rows: Arc<Vec<bool>>,
    count: usize,
}

/// The list of one state of the vault, ready to be asked.
pub struct Index {
    rows: Arc<Rows>,
    kinds: Vec<u16>,
    /// The rows in Name order.
    by_name: Vec<u32>,
    /// The rows by id.
    by_id: Vec<u32>,
    /// Each row's place by username, then id: the order of one site's logins.
    by_username: Vec<u32>,
    letters: Vec<u8>,
    /// Each row's site; `NO_SITE` for what site rows do not group.
    site_of: Vec<u32>,
    /// Each login's host's names; `NO_SITE` for a file or an item.
    host_of: Vec<u32>,
    sites: Vec<Site>,
    /// The sites' names, which a search looks in.
    site_names: Text,
    /// What else it looks in, a row each.
    text: Text,
    /// Logins whose second factor has digits in its address, and the digits.
    numbers: Vec<(u32, String)>,
    /// Each row's group under sort Label and sort Username, in their order.
    label_group: Vec<u32>,
    username_group: Vec<u32>,
    /// The files and notes, in their order.
    files: Vec<u32>,
    last: Mutex<Option<Found>>,
}

const NO_SITE: u32 = u32::MAX;

/// A site with two or more logins in the long list: one row.
pub struct SiteRow {
    /// Its place in [`View::lines`].
    pub line: u32,
    pub shown: String,
    /// Its logins, by username.
    pub logins: Vec<u32>,
}

/// A heading of sort Label or Username, and how many of [`View::rows`] are
/// under it.
pub struct Group {
    /// The label, or `user:` and the folded username.
    pub key: String,
    /// The label or the username as its first login has it.
    pub name: String,
    pub count: u32,
}

/// What a screen shows.
#[derive(Default)]
pub struct View {
    /// The rows shown, in order.
    pub rows: Vec<u32>,
    /// Those of `rows` opened last on this device.
    pub recent: Vec<u32>,
    /// The long list: `sections` and `lines` are its rows.
    pub long: bool,
    /// Each letter ("#" first) and how many of `lines` are under it.
    pub sections: Vec<(u8, u32)>,
    /// The long list's rows: an entry's row, or the first of a site's.
    pub lines: Vec<u32>,
    pub sites: Vec<SiteRow>,
    /// With sort Label or Username.
    pub groups: Vec<Group>,
    /// How many entries each of [`KINDS`] would show, without the search.
    pub counts: [u32; 9],
    /// Whether there is any entry of each of [`KINDS`].
    pub held: [bool; 9],
    /// There is more than one kind to choose from.
    pub filter: bool,
    /// The kind shown.
    pub kind: Option<Kind>,
    /// There is a retired login.
    pub retired: bool,
}

/// Kotlin's order of strings, by UTF-16 unit, on UTF-8: they part only where
/// a character above U+FFFF meets one from U+E000 on.
fn by_unit(a: &str, b: &str) -> Ordering {
    let (a, b) = (a.as_bytes(), b.as_bytes());
    match a.iter().zip(b).find(|(x, y)| x != y) {
        Some((x, y)) => match (*x >= 0xF0, *y >= 0xF0) {
            (true, false) if *y >= 0xEE => Ordering::Less,
            (false, true) if *x >= 0xEE => Ordering::Greater,
            _ => x.cmp(y),
        },
        None => a.len().cmp(&b.len()),
    }
}

impl Index {
    /// `words`: what an app shows for an English word that names an item
    /// without a title ("Card"), when it shows another. Such an item is
    /// sorted as it is shown.
    pub fn new(rows: Arc<Rows>, words: &HashMap<String, String>) -> Self {
        let all = &rows.0;
        let n = all.len();
        let mut sites: Vec<Site> = vec![];
        let mut site_names = Text::default();
        // Hosts seen, and sites by their key; the first host of a site names it.
        let mut hosts: HashMap<&str, (u32, u32)> = HashMap::new();
        let mut keys: HashMap<String, u32> = HashMap::new();
        let (mut site_of, mut host_of) = (Vec::with_capacity(n), Vec::with_capacity(n));
        for r in all {
            if !r.login() {
                site_of.push(NO_SITE);
                host_of.push(NO_SITE);
                continue;
            }
            let (host, site) = *hosts.entry(r.host.as_str()).or_insert_with(|| {
                let l = sites::labels(&r.host);
                site_names.piece(&[&l.name]);
                let host = sites.len() as u32;
                sites.push(Site {
                    folded: fold(&l.shown),
                    shown: l.shown,
                });
                (host, *keys.entry(l.key).or_insert(host))
            });
            host_of.push(host);
            site_of.push(if r.host.is_empty() { NO_SITE } else { site });
        }
        site_names.end();

        let mut text = Text::default();
        let mut numbers = vec![];
        for (i, r) in all.iter().enumerate() {
            match (&r.file, &r.item) {
                (Some(f), _) => text.piece(&[&f.label, &f.name]),
                (_, Some(t)) => text.piece(&[&t.text, &t.notes]),
                _ => {
                    let to = r.second.as_ref().map_or("", |s| s.1.as_str());
                    text.piece(&[&r.username, to]);
                    let d = digits(to);
                    if !d.is_empty() {
                        numbers.push((i as u32, d));
                    }
                }
            }
        }
        text.end();

        let title = |i: usize| -> &str {
            match (&all[i].file, &all[i].item) {
                (Some(f), _) => &f.label,
                (_, Some(t)) if t.word => words.get(&t.shown).unwrap_or(&t.shown),
                (_, Some(t)) => &t.shown,
                _ => &sites[host_of[i] as usize].shown,
            }
        };
        let letters = (0..n).map(|i| letter(title(i))).collect();
        let titles: Vec<Zeroizing<String>> =
            (0..n).map(|i| Zeroizing::new(fold(title(i)))).collect();
        let users: Vec<Zeroizing<String>> = all
            .iter()
            .map(|r| Zeroizing::new(fold(&r.username)))
            .collect();
        let order = |by: &dyn Fn(usize, usize) -> Ordering| {
            let mut v: Vec<u32> = (0..n as u32).collect();
            v.sort_by(|a, b| by(*a as usize, *b as usize));
            v
        };
        let by_id = order(&|a, b| by_unit(&all[a].id, &all[b].id));
        let mut id_place = vec![0u32; n];
        for (p, i) in by_id.iter().enumerate() {
            id_place[*i as usize] = p as u32;
        }
        let users_order =
            order(&|a, b| by_unit(&users[a], &users[b]).then(id_place[a].cmp(&id_place[b])));
        let mut by_username = vec![0u32; n];
        for (p, i) in users_order.iter().enumerate() {
            by_username[*i as usize] = p as u32;
        }
        let by_name = order(&|a, b| {
            by_unit(&titles[a], &titles[b]).then(by_username[a].cmp(&by_username[b]))
        });

        // The labels: the built-in ones as they stand, the user's own
        // between them whatever their case, as `vault::label_menu` has them.
        let own: BTreeSet<String> = all
            .iter()
            .filter(|r| r.login() && !r.label.is_empty() && !LABELS.contains(&r.label.as_str()))
            .map(|r| r.label.to_lowercase())
            .collect();
        let own: BTreeMap<String, u32> = own.into_iter().zip(LABELS.len() as u32 - 1..).collect();
        let other = (LABELS.len() - 1 + own.len()) as u32;
        let label_group = all
            .iter()
            .map(|r| {
                if !r.login() || r.label.is_empty() {
                    return other + 1;
                }
                match LABELS.iter().position(|l| *l == r.label) {
                    Some(p) if p == LABELS.len() - 1 => other,
                    Some(p) => p as u32,
                    None => own[&r.label.to_lowercase()],
                }
            })
            .collect();

        // The usernames, without the spaces at their ends.
        let mut of_user: Vec<(Zeroizing<String>, u32)> = all
            .iter()
            .enumerate()
            .filter(|(_, r)| r.login())
            .map(|(i, r)| (Zeroizing::new(fold(trim(&r.username))), i as u32))
            .filter(|(k, _)| !k.is_empty())
            .collect();
        of_user.sort_by(|a, b| by_unit(&a.0, &b.0));
        let mut username_group = vec![u32::MAX; n];
        let mut g = 0;
        for (p, (k, i)) in of_user.iter().enumerate() {
            g += (p > 0 && of_user[p - 1].0 != *k) as u32;
            username_group[*i as usize] = g;
        }

        let mut files: Vec<(Zeroizing<String>, u32)> = all
            .iter()
            .enumerate()
            .filter_map(|(i, r)| Some((Zeroizing::new(caseless(r.filed()?.1)), i as u32)))
            .collect();
        files.sort_by(|a, b| {
            a.0.cmp(&b.0)
                .then(id_place[a.1 as usize].cmp(&id_place[b.1 as usize]))
        });
        let files = files.into_iter().map(|f| f.1).collect();

        Self {
            kinds: all.iter().map(Row::kinds).collect(),
            by_name,
            by_id,
            by_username,
            letters,
            site_of,
            host_of,
            sites,
            site_names,
            text,
            numbers,
            label_group,
            username_group,
            files,
            last: Mutex::new(None),
            rows,
        }
    }

    /// How many rows there are.
    pub fn len(&self) -> usize {
        self.rows.len()
    }

    pub fn is_empty(&self) -> bool {
        self.rows.is_empty()
    }

    /// The passkeys shown with a login: the passkey's row and the login's.
    pub fn passkeys(&self) -> Vec<(u32, u32)> {
        let with = |(i, r): (usize, &Row)| Some((i as u32, r.with?));
        self.rows.0.iter().enumerate().filter_map(with).collect()
    }

    /// The rows with `id`.
    fn with_id(&self, id: &str) -> &[u32] {
        let of = |i: &u32| self.rows.0[*i as usize].id.as_str();
        let from = self
            .by_id
            .partition_point(|i| by_unit(of(i), id) == Ordering::Less);
        let same = self.by_id[from..].partition_point(|i| of(i) == id);
        &self.by_id[from..from + same]
    }

    pub fn pick(&self, ids: &[String]) -> Pick {
        let mut rows = vec![false; self.len()];
        for id in ids {
            for i in self.with_id(id) {
                rows[*i as usize] = true;
            }
        }
        Pick(rows)
    }

    /// The rows `q` (folded, trimmed, not empty) finds, of any kind.
    fn search(&self, q: &str) -> Arc<Vec<bool>> {
        let n = digits(q);
        // A number is found however it is spaced.
        let number = n.chars().count() >= 4 && q.chars().all(|c| digit(c) || " +-().".contains(c));
        let mut last = self.last.lock().unwrap_or_else(|p| p.into_inner());
        // What a longer search finds the shorter one found too; but a number's
        // spacing counts until it has four digits.
        let from = last.as_ref().filter(|l| q.starts_with(l.q.as_str()));
        if let Some(l) = from.filter(|l| l.q.len() == q.len()) {
            return l.rows.clone();
        }
        let few = from.filter(|l| l.count < self.len() / 8 && !number);
        let mut rows;
        if q.contains('\0') || few.is_some() {
            rows = vec![false; self.len()];
            for (i, hit) in rows.iter_mut().enumerate() {
                *hit = few.is_none_or(|l| l.rows[i]) && self.matches(i, q);
            }
        } else {
            let mut at = vec![false; self.sites.len()];
            self.site_names.find(q, |s| at[s] = true);
            if q.contains('.') {
                for (s, hit) in self.sites.iter().zip(&mut at) {
                    *hit |= s.folded.starts_with(q);
                }
            }
            rows = self
                .host_of
                .iter()
                .map(|s| *s != NO_SITE && at[*s as usize])
                .collect();
            self.text.find(q, |i| rows[i] = true);
        }
        if number {
            for (i, d) in &self.numbers {
                rows[*i as usize] |= d.contains(&n);
            }
        }
        let rows = Arc::new(rows);
        *last = Some(Found {
            q: Zeroizing::new(q.to_owned()),
            count: rows.iter().filter(|r| **r).count(),
            rows: rows.clone(),
        });
        rows
    }

    /// Whether `q` finds row `i`, by its text.
    fn matches(&self, i: usize, q: &str) -> bool {
        if q.contains('\0') {
            // It could span two fields: each by itself.
            let r = &self.rows.0[i];
            let has = |s: &str| fold(s).contains(q);
            return match (&r.file, &r.item) {
                (Some(f), _) => has(&f.label) || has(&f.name),
                (_, Some(t)) => has(&t.text) || has(&t.notes),
                _ => {
                    let s = &self.sites[self.host_of[i] as usize];
                    sites::labels(&r.host).name.contains(q)
                        || (q.contains('.') && s.folded.starts_with(q))
                        || has(&r.username)
                        || r.second.as_ref().is_some_and(|s| has(&s.1))
                }
            };
        }
        self.text.get(i).contains(q)
            || match self.host_of[i] {
                NO_SITE => false,
                s => {
                    self.site_names.get(s as usize).contains(q)
                        || (q.contains('.') && self.sites[s as usize].folded.starts_with(q))
                }
            }
    }

    /// Whether row `i` counts, retired or not: in a segment's own set a
    /// retired login is listed by its kind like any other.
    fn listed(&self, i: usize, only: Option<&Pick>) -> bool {
        match only {
            Some(p) => p.0.get(i).copied().unwrap_or(false),
            None => self.rows.0[i].retired == 0,
        }
    }

    /// Whether row `i` is on the Passwords side of `pill`.
    fn on_side(&self, i: usize, pill: Option<Pill>, notes: bool) -> bool {
        let r = &self.rows.0[i];
        match pill {
            None => true,
            Some(_) if r.with.is_some() => false,
            Some(Pill::Shared) => true,
            Some(_) => r.file.is_none() && (notes || !r.note()),
        }
    }

    /// What a screen shows. `only`: the segment's own set.
    pub fn view(&self, ask: &Ask, only: Option<&Pick>) -> View {
        let all = &self.rows.0;
        let q = Zeroizing::new(fold(trim(ask.query)));
        let mut v = View::default();
        for (i, r) in all.iter().enumerate() {
            v.retired |= r.retired != 0;
            if !self.on_side(i, ask.pill, !q.is_empty()) {
                continue;
            }
            if r.retired == 0 {
                v.filter |= !r.login() || r.totp;
                for (k, held) in v.held.iter_mut().enumerate() {
                    *held |= self.kinds[i] & 1 << k != 0;
                }
            }
            if self.listed(i, only) && self.on_side(i, ask.pill, false) {
                for (k, n) in v.counts.iter_mut().enumerate() {
                    *n += (self.kinds[i] >> k & 1) as u32;
                }
            }
        }
        let kind = match ask.kind {
            Kind::Files | Kind::Notes if ask.pill.is_some() => Kind::All,
            _ if ask.pill.is_some() && !v.filter => Kind::All,
            k => k,
        };
        v.kind = Some(kind);
        let factor = ask.factor.as_ref().filter(|_| kind == Kind::Codes);
        let found = (!q.is_empty()).then(|| self.search(&q));
        v.rows = self
            .by_name
            .iter()
            .copied()
            .filter(|i| {
                let i = *i as usize;
                let shown = if ask.sort == Sort::Retired {
                    all[i].retired != 0 && only.is_none_or(|_| self.listed(i, only))
                } else {
                    self.listed(i, only)
                        && match factor {
                            Some(f) => all[i].goes(f),
                            None => self.kinds[i] & bit(kind) != 0,
                        }
                };
                shown
                    && found.as_ref().is_none_or(|f| f[i])
                    && self.on_side(i, ask.pill, !q.is_empty())
            })
            .collect();
        // Every sort is stable, so Name order stays within one time or group.
        let at = |i: &u32| &all[*i as usize];
        match ask.sort {
            Sort::Name => {}
            Sort::Newest => v.rows.sort_by_key(|i| Reverse(at(i).created)),
            Sort::Changed => v.rows.sort_by_key(|i| Reverse(at(i).updated)),
            Sort::Retired => v.rows.sort_by_key(|i| Reverse(at(i).retired)),
            Sort::Label => self.group(&mut v, &self.label_group, |r| {
                let l = if r.login() {
                    r.label.clone()
                } else {
                    String::new()
                };
                (l.clone(), l)
            }),
            Sort::Username => self.group(&mut v, &self.username_group, |r| {
                let u = if r.login() { trim(&r.username) } else { "" };
                (format!("user:{}", fold(u)), u.to_owned())
            }),
        }
        if ask.sort != Sort::Retired || ask.pill.is_none() {
            v.recent = self.recent(&v.rows, ask.used);
        }
        v.long = ask.sort == Sort::Name && q.is_empty() && only.is_none();
        if v.long {
            self.sections(&mut v);
        }
        v
    }

    fn group(&self, v: &mut View, of: &[u32], heading: impl Fn(&Row) -> (String, String)) {
        v.rows.sort_by_key(|i| of[*i as usize]);
        for same in v.rows.chunk_by(|a, b| of[*a as usize] == of[*b as usize]) {
            let (key, name) = heading(&self.rows.0[same[0] as usize]);
            v.groups.push(Group {
                key,
                name,
                count: same.len() as u32,
            });
        }
    }

    /// Of `shown`, those opened on this device, the last one first.
    fn recent(&self, shown: &[u32], used: &[(String, u64)]) -> Vec<u32> {
        if used.is_empty() {
            return vec![];
        }
        let mut on = vec![false; self.len()];
        shown.iter().for_each(|i| on[*i as usize] = true);
        let mut out: Vec<(u64, u32)> = used
            .iter()
            .flat_map(|(id, at)| self.with_id(id).iter().map(|i| (*at, *i)))
            .filter(|(_, i)| on[*i as usize])
            .collect();
        out.sort_by(|a, b| {
            let id = |x: &(u64, u32)| self.rows.0[x.1 as usize].id.as_str();
            b.0.cmp(&a.0).then_with(|| by_unit(id(a), id(b)))
        });
        out.truncate(RECENT_SHOWN);
        out.into_iter().map(|x| x.1).collect()
    }

    /// The letters, and one row for the logins of one site.
    fn sections(&self, v: &mut View) {
        let mut logins = vec![0u32; self.sites.len()];
        for i in &v.rows {
            if let Some(n) = logins.get_mut(self.site_of[*i as usize] as usize) {
                *n += 1;
            }
        }
        let mut under: BTreeMap<u8, Vec<(u32, Option<usize>)>> = BTreeMap::new();
        let mut placed: HashMap<u32, usize> = HashMap::new();
        for i in &v.rows {
            let site = self.site_of[*i as usize];
            let mut row = None;
            if site != NO_SITE && logins[site as usize] > 1 {
                if let Some(s) = placed.get(&site) {
                    v.sites[*s].logins.push(*i);
                    continue;
                }
                row = Some(v.sites.len());
                placed.insert(site, v.sites.len());
                v.sites.push(SiteRow {
                    line: 0,
                    shown: self.sites[self.host_of[*i as usize] as usize].shown.clone(),
                    logins: vec![*i],
                });
            }
            // "#" is before "A".
            under
                .entry(self.letters[*i as usize])
                .or_default()
                .push((*i, row));
        }
        for (letter, rows) in under {
            v.sections.push((letter, rows.len() as u32));
            for (i, site) in rows {
                if let Some(s) = site {
                    v.sites[s].line = v.lines.len() as u32;
                }
                v.lines.push(i);
            }
        }
        for s in &mut v.sites {
            s.logins.sort_by_key(|i| self.by_username[*i as usize]);
        }
        v.sites.sort_by_key(|s| s.line);
    }

    /// The ways of a second factor there are, how each is shown, and how
    /// many logins of the Passwords side (of `only`) go that way.
    pub fn factors(&self, only: Option<&Pick>) -> Vec<(Factor, String, u32)> {
        // Each way: how its first login has it, whether a login that is not
        // retired goes it, and how many of `only` do.
        #[derive(Default)]
        struct Way<'a>(&'a str, bool, u32);
        let [mut vulti, mut other, mut none] = [(); 3].map(|_| Way::default());
        let mut emails: HashMap<String, Way> = HashMap::new();
        let mut numbers: BTreeMap<String, Way> = BTreeMap::new();
        for (i, r) in self.rows.0.iter().enumerate() {
            let live = r.retired == 0 && r.login() && r.with.is_none();
            let counted = self.listed(i, only) && self.on_side(i, Some(Pill::All), false);
            if !live && !counted {
                continue;
            }
            let add = |w: &mut Way| {
                w.1 |= live;
                w.2 += counted as u32;
            };
            if r.totp {
                add(&mut vulti);
            }
            match &r.second {
                Some((m, d)) if m == "email" => add(emails.entry(fold(trim(d))).or_default()),
                Some((m, d)) if m == "sms" => {
                    let w = numbers.entry(digits(d)).or_default();
                    if live && !w.1 {
                        w.0 = trim(d);
                    }
                    add(w);
                }
                Some(_) => add(&mut other),
                None if r.goes(&Factor::None) => add(&mut none),
                None => {}
            }
        }
        let mut emails: Vec<(String, Way)> = emails.into_iter().collect();
        emails.sort_by(|a, b| by_unit(&a.0, &b.0));
        let mut out = vec![(Factor::Vulti, String::new(), vulti)];
        let emails = emails.into_iter();
        out.extend(emails.map(|(a, w)| (Factor::Email(a.clone()), a, w)));
        let numbers = numbers.into_iter();
        out.extend(numbers.map(|(n, w)| (Factor::Number(n), w.0.to_owned(), w)));
        out.push((Factor::Other, String::new(), other));
        out.push((Factor::None, String::new(), none));
        out.retain(|w| w.2 .1);
        out.into_iter().map(|(f, s, w)| (f, s, w.2)).collect()
    }

    /// A site's page: its logins, those opened on this device first, the
    /// last one first, then by username. Not the retired ones.
    pub fn site(&self, host: &str, used: &[(String, u64)]) -> Vec<u32> {
        let key = sites::labels(host).key;
        let Some(site) = self
            .site_of
            .iter()
            .copied()
            .filter(|s| *s != NO_SITE)
            .find(|s| sites::lower(&self.sites[*s as usize].shown) == key)
        else {
            return vec![];
        };
        let when: HashMap<&str, u64> = used.iter().map(|(i, t)| (i.as_str(), *t)).collect();
        let mut rows: Vec<u32> = (0..self.len() as u32)
            .filter(|i| self.site_of[*i as usize] == site)
            .filter(|i| {
                let r = &self.rows.0[*i as usize];
                r.retired == 0 && r.with.is_none()
            })
            .collect();
        rows.sort_by_key(|i| {
            let at = when.get(self.rows.0[*i as usize].id.as_str());
            (Reverse(at.copied()), self.by_username[*i as usize])
        });
        rows
    }

    // ------------------------------------------------------------- folders

    /// Every folder, in the order shown: those the files and notes are in,
    /// those above them, and `extra`.
    pub fn folders(&self, extra: &[String]) -> Vec<String> {
        let mut all: BTreeSet<&str> = BTreeSet::new();
        let held = self.filed().map(|(_, folder, _)| folder);
        for start in held.chain(extra.iter().map(String::as_str)) {
            let mut p = start;
            while !p.is_empty() && all.insert(p) {
                p = folder_above(p);
            }
        }
        folders_in_order(all.into_iter().map(str::to_owned).collect())
    }

    /// The files and notes in their order: row, folder, label.
    fn filed(&self) -> impl Iterator<Item = (u32, &str, &str)> {
        self.files.iter().filter_map(|i| {
            let (folder, label) = self.rows.0[*i as usize].filed()?;
            Some((*i, folder, label))
        })
    }

    /// The files and notes right inside `folder`.
    pub fn files_in(&self, folder: &str) -> Vec<u32> {
        self.filed()
            .filter(|f| f.1 == folder)
            .map(|f| f.0)
            .collect()
    }

    /// How many files and notes are in `folder`, at any depth.
    pub fn count_in(&self, folder: &str) -> u32 {
        self.filed().filter(|f| within(f.1, folder)).count() as u32
    }

    /// The Files side's search: a file's label and name, a note's title and
    /// text, and the folder of either.
    pub fn files_found(&self, query: &str) -> Vec<u32> {
        let q = Zeroizing::new(fold(trim(query)));
        self.filed()
            .filter(|(i, folder, label)| {
                let r = &self.rows.0[*i as usize];
                let other = match (&r.file, &r.item) {
                    (Some(f), _) => &f.name,
                    (_, Some(t)) => &t.notes,
                    _ => return false,
                };
                [*label, other, *folder]
                    .iter()
                    .any(|s| Zeroizing::new(fold(s)).contains(q.as_str()))
            })
            .map(|f| f.0)
            .collect()
    }

    /// The files and notes to move so that folder `from` becomes `to`, and
    /// where to: a new name, or with `to` the folder above, one level up.
    /// In the vault's order.
    pub fn moved(&self, from: &str, to: &str) -> Vec<(u32, String)> {
        let mut out: Vec<(u32, String)> = self
            .filed()
            .map(|(i, folder, _)| (i, folder, folder_moved(folder, from, to)))
            .filter(|(_, old, new)| old != new)
            .map(|(i, _, new)| (i, new))
            .collect();
        out.sort_unstable();
        out
    }
}

/// The folder above `path`; empty for one at the top.
fn folder_above(path: &str) -> &str {
    path.rfind('/').map_or("", |i| &path[..i])
}

/// The last name of `path`.
fn folder_name(path: &str) -> &str {
    path.split('/')
        .rev()
        .find(|s| !s.is_empty())
        .unwrap_or_default()
}

fn within(path: &str, folder: &str) -> bool {
    folder.is_empty()
        || path
            .strip_prefix(folder)
            .is_some_and(|r| r.is_empty() || r.starts_with('/'))
}

/// `paths` in the order a menu shows them.
pub fn folders_in_order(paths: Vec<String>) -> Vec<String> {
    let mut keyed: Vec<(String, String)> = paths.into_iter().map(|p| (caseless(&p), p)).collect();
    keyed.sort_by(|a, b| a.0.cmp(&b.0).then_with(|| small_first(&a.1, &b.1)));
    keyed.into_iter().map(|k| k.1).collect()
}

/// Of `paths`, those right inside `folder`, by name.
pub fn folders_inside(folder: &str, paths: Vec<String>) -> Vec<String> {
    let mut keyed: Vec<(String, String)> = paths
        .into_iter()
        .filter(|p| !p.is_empty() && folder_above(p) == folder)
        .map(|p| (caseless(folder_name(&p)), p))
        .collect();
    keyed.sort_by(|a, b| {
        a.0.cmp(&b.0)
            .then_with(|| small_first(folder_name(&a.1), folder_name(&b.1)))
            .then_with(|| a.1.cmp(&b.1))
    });
    keyed.into_iter().map(|k| k.1).collect()
}

/// `path` once folder `from` is `to`; itself when it is not in `from`.
pub fn folder_moved(path: &str, from: &str, to: &str) -> String {
    if from.is_empty() || !within(path, from) {
        return path.to_owned();
    }
    crate::blob::folder_path(&format!("{to}{}", &path[from.len()..]))
}

/// The path of a new folder `name` inside `parent` ("/" becomes "-"), or
/// none when the name is empty or one of `taken`; `same`: the folder being
/// renamed, which may keep its name.
pub fn folder_named(
    parent: &str,
    name: &str,
    taken: &[String],
    same: Option<&str>,
) -> Option<String> {
    let name = name.replace('/', "-");
    let path = crate::blob::folder_path(&if parent.is_empty() {
        name
    } else {
        format!("{parent}/{name}")
    });
    (!path.is_empty()
        && folder_above(&path) == parent
        && (same == Some(path.as_str()) || !taken.contains(&path)))
    .then_some(path)
}

// ------------------------------------------------------------------- words

/// What a file's row says it is: its name's extension in capitals; empty
/// without one (an app says "FILE").
pub fn file_type(name: &str) -> String {
    match name.rfind('.') {
        // Something before the dot, and after it.
        Some(i) if i > 0 => name[i + 1..].to_uppercase(),
        _ => String::new(),
    }
}

/// "512 B", "340 KB", "1.2 MB": decimal units, halves up. `point`: the
/// language's decimal mark.
pub fn file_size(bytes: u64, point: &str) -> String {
    match bytes {
        0..=999 => format!("{bytes} B"),
        1000..=999_499 => format!("{} KB", (bytes + 500) / 1000),
        _ => {
            let tenths = (bytes / 50_000).div_ceil(2);
            format!("{}{point}{} MB", tenths / 10, tenths % 10)
        }
    }
}

/// The section of a title: its first letter, A to Z, without its accent,
/// case or width; "#" for anything else. The spaces before it, the
/// invisible ones too, do not count.
pub fn letter(title: &str) -> u8 {
    let Some(c) = trim(title).chars().next() else {
        return b'#';
    };
    let c = c as u32;
    let base = match c {
        0..=0x7F => c as u8,
        0xC0..=0x24F => LATIN[(c - 0xC0) as usize],
        0x1E00..=0x1EFF => LATIN_MORE[(c - 0x1E00) as usize],
        0x212A => b'K',
        0x212B => b'A',
        0xFB00..=0xFB04 => b'F',
        0xFB05 | 0xFB06 => b'S',
        0xFF21..=0xFF3A => (c - 0xFF21) as u8 + b'A',
        0xFF41..=0xFF5A => (c - 0xFF41) as u8 + b'A',
        _ => b'#',
    };
    if base.is_ascii_alphabetic() {
        base.to_ascii_uppercase()
    } else {
        b'#'
    }
}

/// U+00C0 to U+024F without accent and case; "#" where that is not A to Z.
const LATIN: &[u8; 400] = b"AAAAAA#CEEEEIIII#NOOOOO##UUUUY#SAAAAAA#CEEEEIIII#NOOOOO##UUUUY#YAAAAAACCCCCCCCDD##EEEEEEEEEEGGGGGGGGHH##IIIIIIIIII##JJKK#LLLLLL####NNNNNN###OOOOOO##RRRRRRSSSSSSSSTTTT##UUUUUUUUUUUUWWYYYZZZZZZS################################OO#############UU############################AAIIOOUUUUUUUUUU#AAAA####GGKKOOOO##J###GG##NNAA####AAAAEEEEIIIIOOOORRRRUUUUSSTT##HH######AAEEOOOOOOOOYY############################";
/// U+1E00 to U+1EFF, the same.
const LATIN_MORE: &[u8; 256] = b"AABBBBBBCCDDDDDDDDDDEEEEEEEEEEFFGGHHHHHHHHHHIIIIKKKKKKLLLLLLLLMMMMMMNNNNNNNNOOOOOOOOPPPPRRRRRRRRSSSSSSSSSSTTTTTTTTUUUUUUUUUUVVVVWWWWWWWWWWXXXXYYZZZZZZHTWYAS##S#AAAAAAAAAAAAAAAAAAAAAAAAEEEEEEEEEEEEEEEEIIIIOOOOOOOOOOOOOOOOOOOOOOOOUUUUUUUUUUUUUUYYYYYYYY######";

/// The zeros of the decimal digits of any script, up to U+FFFF.
const ZEROS: [u32; 37] = [
    0x30, 0x660, 0x6f0, 0x7c0, 0x966, 0x9e6, 0xa66, 0xae6, 0xb66, 0xbe6, 0xc66, 0xce6, 0xd66,
    0xde6, 0xe50, 0xed0, 0xf20, 0x1040, 0x1090, 0x17e0, 0x1810, 0x1946, 0x19d0, 0x1a80, 0x1a90,
    0x1b50, 0x1bb0, 0x1c40, 0x1c50, 0xa620, 0xa8d0, 0xa900, 0xa9d0, 0xa9f0, 0xaa50, 0xabf0, 0xff10,
];

fn digit(c: char) -> bool {
    if c.is_ascii() {
        return c.is_ascii_digit();
    }
    let c = c as u32;
    let z = ZEROS.partition_point(|z| *z <= c);
    z > 0 && c - ZEROS[z - 1] < 10
}

fn digits(s: &str) -> String {
    s.chars().filter(|c| digit(*c)).collect()
}

/// A character's capital, when that is one character; else itself, but for
/// the Greek letters with an iota below, whose capital Rust gives as two.
fn capital(c: char) -> char {
    let mut u = c.to_uppercase();
    if let (Some(x), None) = (u.next(), u.next()) {
        return x;
    }
    let n = c as u32;
    let up = match n {
        0x1F80..=0x1FAF if n % 16 < 8 => n + 8,
        0x1FB3 | 0x1FC3 | 0x1FF3 => n + 9,
        _ => n,
    };
    char::from_u32(up).unwrap_or(c)
}

/// `s` whatever its case, for files and folders: each character's capital's
/// small letter, so "ı" is as "i" and "ſ" as "s".
pub fn caseless(s: &str) -> String {
    s.chars()
        .map(|c| match capital(c) {
            'İ' => 'i',
            u => u.to_lowercase().next().unwrap_or(u),
        })
        .collect()
}

/// Of two names alike but for case, the one with a small letter where they
/// part is first ("taxes", "Taxes"); "ǅ" is between "ǆ" and "Ǆ".
fn small_first(a: &str, b: &str) -> Ordering {
    let size = |c: char| {
        if c.to_lowercase().next() == Some(c) {
            0
        } else if capital(c) != c {
            1
        } else {
            2
        }
    };
    match a.chars().zip(b.chars()).find(|(x, y)| x != y) {
        Some((x, y)) => size(x).cmp(&size(y)).then(x.cmp(&y)),
        None => a.len().cmp(&b.len()),
    }
}
