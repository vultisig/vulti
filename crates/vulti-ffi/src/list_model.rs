//! The vault's list (docs/APP-UI.md "The list"): the core's one rule
//! (`vulti_core::list_model`), for the apps. `reconcile` keeps what the list
//! reads of the vault (never a password or a secret); an app gets an
//! `EntryIndex` on it by the number in `VaultContents.list` and asks that at
//! each key press. Answers name entries by their place in
//! `VaultContents.entries`.

use crate::{Entry, Wiped};
use std::collections::{BTreeMap, HashMap, VecDeque};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError, Weak};
use vulti_core::list_model::{self as list, Factor, Index, Kind, Pick, Pill, Rows, Sort};
use vulti_core::vault;
use zeroize::Zeroizing;

/// The lists of the vaults open now, by number, and where each one's indexes
/// are noted. An unlocked vault holds them; with it they go.
static OPEN: Mutex<(u64, BTreeMap<u64, Open>)> = Mutex::new((0, BTreeMap::new()));

type Open = (Weak<Rows>, Weak<Made>);

fn locked<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

/// What the list reads of each vault a session reconciled, by
/// `Vault.to_bytes()`: the last two states, as an app may still be drawing
/// the one before.
#[derive(Default)]
pub(crate) struct Lists(Mutex<HashMap<Vec<u8>, States>>, Arc<Made>);

/// A vault's last states, each with its number.
type States = VecDeque<(u64, Arc<Rows>)>;

/// The indexes made of a session's lists. An app lets go of one when its
/// garbage collector does, which may be long after the vault is locked, so
/// they are emptied here, with the vault's keys.
#[derive(Default)]
struct Made(Mutex<Vec<Weak<EntryIndex>>>);

impl Drop for Made {
    fn drop(&mut self) {
        for index in locked(&self.0).iter().filter_map(Weak::upgrade) {
            // Wiped now, or when a question being answered is.
            *locked(&index.0) = Arc::new(Index::new(Arc::new(Rows::of(&[])), &HashMap::new()));
        }
    }
}

impl Lists {
    /// Keeps `entries`' list and gives its number: the one before's, when
    /// nothing the list reads has changed.
    pub(crate) fn hold(&self, vault: Vec<u8>, entries: &[vault::Entry]) -> u64 {
        let rows = Rows::of(entries);
        let mut all = locked(&self.0);
        let of = all.entry(vault).or_default();
        if let Some((n, _)) = of.back().filter(|(_, last)| **last == rows) {
            return *n;
        }
        let rows = Arc::new(rows);
        let mut open = locked(&OPEN);
        open.1.retain(|_, (r, _)| r.strong_count() > 0);
        open.0 += 1;
        let n = open.0;
        let of_it = (Arc::downgrade(&rows), Arc::downgrade(&self.1));
        open.1.insert(n, of_it);
        of.push_back((n, rows));
        if of.len() > 2 {
            of.pop_front();
        }
        n
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum IndexSort {
    Name,
    /// The last added first.
    Newest,
    /// The last changed first.
    Changed,
    /// Under its label, in menu order; no label last.
    Label,
    /// Under its username, A to Z; no username last.
    Username,
    /// Retired logins and nothing else, the last retired first.
    Retired,
}

impl From<IndexSort> for Sort {
    fn from(s: IndexSort) -> Self {
        match s {
            IndexSort::Name => Sort::Name,
            IndexSort::Newest => Sort::Newest,
            IndexSort::Changed => Sort::Changed,
            IndexSort::Label => Sort::Label,
            IndexSort::Username => Sort::Username,
            IndexSort::Retired => Sort::Retired,
        }
    }
}

/// The filter. `IndexView.counts` and `held` are in this order.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum IndexKind {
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

const KINDS: [(IndexKind, Kind); 9] = [
    (IndexKind::Passwords, Kind::Passwords),
    (IndexKind::Files, Kind::Files),
    (IndexKind::Codes, Kind::Codes),
    (IndexKind::Cards, Kind::Cards),
    (IndexKind::Ids, Kind::Ids),
    (IndexKind::Wifi, Kind::Wifi),
    (IndexKind::Notes, Kind::Notes),
    (IndexKind::Secrets, Kind::Secrets),
    (IndexKind::All, Kind::All),
];

/// How a login's second factor goes.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum IndexFactor {
    /// A one-time code Vulti holds.
    Vulti,
    /// To this address, in lower case; empty when the login names none.
    Email { address: String },
    /// To this number: its digits.
    Number { digits: String },
    /// An app, a key, or another way.
    Other,
    /// No second factor.
    None,
}

impl From<IndexFactor> for Factor {
    fn from(f: IndexFactor) -> Self {
        match f {
            IndexFactor::Vulti => Factor::Vulti,
            IndexFactor::Email { address } => Factor::Email(address),
            IndexFactor::Number { digits } => Factor::Number(digits),
            IndexFactor::Other => Factor::Other,
            IndexFactor::None => Factor::None,
        }
    }
}

impl From<Factor> for IndexFactor {
    fn from(f: Factor) -> Self {
        match f {
            Factor::Vulti => IndexFactor::Vulti,
            Factor::Email(address) => IndexFactor::Email { address },
            Factor::Number(digits) => IndexFactor::Number { digits },
            Factor::Other => IndexFactor::Other,
            Factor::None => IndexFactor::None,
        }
    }
}

/// A choice of the 2FA filter.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct IndexFactorChoice {
    pub factor: IndexFactor,
    /// The address or the number, as the first login has it; else empty.
    pub shown: String,
    pub count: u32,
}

/// The Passwords side's segments.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum IndexPill {
    All,
    /// What other people get.
    Shared,
    /// What the decoy shows.
    Decoy,
}

/// What a screen asks for.
#[derive(uniffi::Record)]
pub struct IndexAsk {
    pub query: String,
    pub sort: IndexSort,
    pub kind: IndexKind,
    /// With `Codes`: only logins whose second factor goes this way.
    pub factor: Option<IndexFactor>,
    /// The Passwords side with this segment: files and notes are on the
    /// other side (a search still finds notes; what is shared is listed
    /// whatever it is), a passkey shown with its login has no row, and a
    /// filter with nothing to choose from is `All`. None: every entry.
    pub pill: Option<IndexPill>,
    /// When entries were opened on this device, by id, for Recent.
    pub used: HashMap<String, u64>,
}

/// A site with two or more logins in the long list: one row.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct IndexSite {
    /// Its place in `IndexView.lines`.
    pub line: u32,
    pub shown: String,
    /// Row numbers, by username.
    pub logins: Vec<u8>,
}

/// A heading of sort Label or Username.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct IndexGroup {
    /// The label ("" for none), or "user:" and the username in lower case.
    pub key: String,
    /// The label or the username as its first login has it.
    pub name: String,
    /// How many of `IndexView.rows` it has: the first group the first ones.
    pub count: u32,
}

/// What a screen shows. Entries are row numbers: places in the entries the
/// index was made of. A list of them is bytes, four a number, the lowest
/// first: a whole vault's is read at once, not a number at a time.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct IndexView {
    /// The rows shown, in order.
    pub rows: Vec<u8>,
    /// Those opened last on this device, at most five.
    pub recent: Vec<u8>,
    /// The long list, with letters: `lines` are its rows, not `rows`.
    pub long: bool,
    /// The letters there are, "#" first.
    pub letters: String,
    /// How many of `lines` each letter has.
    pub letter_lines: Vec<u32>,
    /// The long list's rows: an entry, or the first login of a site.
    pub lines: Vec<u8>,
    pub sites: Vec<IndexSite>,
    pub groups: Vec<IndexGroup>,
    /// How many entries each `IndexKind` would show, without the search.
    pub counts: Vec<u32>,
    /// Whether there is any of each `IndexKind`.
    pub held: Vec<bool>,
    /// There is more than one kind to choose from.
    pub filter: bool,
    /// The kind shown.
    pub kind: IndexKind,
    /// There is a retired login.
    pub retired: bool,
}

/// A passkey's own entry and the login it is shown with, by row number.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct IndexPasskey {
    pub passkey: u32,
    pub login: u32,
}

/// A file or note to move, by row number, and the folder to put it in.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct IndexMove {
    pub row: u32,
    pub folder: String,
}

fn bytes(rows: &[u32]) -> Vec<u8> {
    rows.iter().flat_map(|r| r.to_le_bytes()).collect()
}

/// Some of an index's entries: a segment's own set.
#[derive(uniffi::Object)]
pub struct IndexPick(Pick);

/// The list of one state of a vault. Make it once for each change of the
/// vault (`entry_index`), ask it at each key press. Once that vault is locked
/// it answers as an empty vault's.
#[derive(uniffi::Object)]
pub struct EntryIndex(Mutex<Arc<Index>>);

impl EntryIndex {
    fn of(rows: Arc<Rows>, words: &HashMap<String, String>) -> Arc<Self> {
        Arc::new(Self(Mutex::new(Arc::new(Index::new(rows, words)))))
    }

    fn held(&self) -> Arc<Index> {
        locked(&self.0).clone()
    }
}

/// The index of the vault state `list` numbers (`VaultContents.list`).
/// None once that vault is locked or has changed twice since: make one with
/// `EntryIndex.new`. `words`: as there.
#[uniffi::export]
pub fn entry_index(list: u64, words: HashMap<String, String>) -> Option<Arc<EntryIndex>> {
    let (rows, made) = {
        let open = locked(&OPEN);
        let (rows, made) = open.1.get(&list)?;
        (rows.upgrade()?, made.upgrade()?)
    };
    let index = EntryIndex::of(rows, &words);
    let mut all = locked(&made.0);
    all.retain(|i| i.strong_count() > 0);
    all.push(Arc::downgrade(&index));
    drop(all);
    Some(index)
}

#[uniffi::export]
impl EntryIndex {
    /// The index of `entries`, for a list that is no open vault's.
    /// `words`: what the app shows for the English name of an item without a
    /// title ("Card"), where that is another word; such an item is sorted as
    /// it is shown.
    #[uniffi::constructor]
    pub fn new(entries: Wiped<Vec<Entry>>, words: HashMap<String, String>) -> Arc<Self> {
        // Every password came with them.
        let entries: Vec<vault::Entry> = entries.0.into_iter().map(Into::into).collect();
        Self::of(Arc::new(Rows::of(&Zeroizing::new(entries))), &words)
    }

    /// How many entries it was made of.
    pub fn count(&self) -> u32 {
        self.held().len() as u32
    }

    /// The entries with these ids.
    pub fn pick(&self, ids: Vec<String>) -> Arc<IndexPick> {
        Arc::new(IndexPick(self.held().pick(&ids)))
    }

    /// The passkeys shown with their login (`passkey_folds`).
    pub fn passkeys(&self) -> Vec<IndexPasskey> {
        let of = |(passkey, login)| IndexPasskey { passkey, login };
        self.held().passkeys().into_iter().map(of).collect()
    }

    /// What a screen shows. `only`: the segment's own set, in which a
    /// retired login is listed by its kind like any other.
    pub fn view(&self, ask: IndexAsk, only: Option<Arc<IndexPick>>) -> IndexView {
        let used: Vec<(String, u64)> = ask.used.into_iter().collect();
        let kind = KINDS[ask.kind as usize].1;
        let v = self.held().view(
            &list::Ask {
                query: &ask.query,
                sort: ask.sort.into(),
                kind,
                factor: ask.factor.map(Into::into),
                pill: ask.pill.map(|p| match p {
                    IndexPill::All => Pill::All,
                    IndexPill::Shared => Pill::Shared,
                    IndexPill::Decoy => Pill::Decoy,
                }),
                used: &used,
            },
            only.as_ref().map(|p| &p.0),
        );
        let kind = v.kind.unwrap_or(kind);
        IndexView {
            rows: bytes(&v.rows),
            recent: bytes(&v.recent),
            long: v.long,
            letters: v.sections.iter().map(|s| char::from(s.0)).collect(),
            letter_lines: v.sections.iter().map(|s| s.1).collect(),
            lines: bytes(&v.lines),
            sites: v
                .sites
                .into_iter()
                .map(|s| IndexSite {
                    line: s.line,
                    shown: s.shown,
                    logins: bytes(&s.logins),
                })
                .collect(),
            groups: v
                .groups
                .into_iter()
                .map(|g| IndexGroup {
                    key: g.key,
                    name: g.name,
                    count: g.count,
                })
                .collect(),
            counts: v.counts.to_vec(),
            held: v.held.to_vec(),
            filter: v.filter,
            kind: KINDS[kind as usize].0,
            retired: v.retired,
        }
    }

    /// The ways of a second factor there are among the Passwords side's
    /// logins, in menu order, and how many (of `only`) go each way.
    pub fn factors(&self, only: Option<Arc<IndexPick>>) -> Vec<IndexFactorChoice> {
        self.held()
            .factors(only.as_ref().map(|p| &p.0))
            .into_iter()
            .map(|(f, shown, count)| IndexFactorChoice {
                factor: f.into(),
                shown,
                count,
            })
            .collect()
    }

    /// A site's page: its logins, those opened on this device first (`used`),
    /// the last one first, then by username. Row numbers.
    pub fn site(&self, host: String, used: HashMap<String, u64>) -> Vec<u8> {
        let used: Vec<(String, u64)> = used.into_iter().collect();
        bytes(&self.held().site(&host, &used))
    }

    /// Every folder, in the order a menu shows them: those the files and
    /// notes are in, those above them, and `extra`.
    pub fn folders(&self, extra: Vec<String>) -> Vec<String> {
        self.held().folders(&extra)
    }

    /// The files and notes right inside `folder`, by label. Row numbers.
    pub fn files_in(&self, folder: String) -> Vec<u8> {
        bytes(&self.held().files_in(&folder))
    }

    /// How many files and notes are in `folder`, at any depth.
    pub fn count_in(&self, folder: String) -> u32 {
        self.held().count_in(&folder)
    }

    /// The Files side's search, by label. Row numbers.
    pub fn files_found(&self, query: String) -> Vec<u8> {
        bytes(&self.held().files_found(&query))
    }

    /// What to save so that folder `from` becomes `to`: a new name, or, with
    /// the folder above it, what was in it one level up.
    pub fn moved(&self, from: String, to: String) -> Vec<IndexMove> {
        let of = |(row, folder)| IndexMove { row, folder };
        self.held().moved(&from, &to).into_iter().map(of).collect()
    }
}

/// `paths` in the order a menu shows them.
#[uniffi::export]
pub fn folders_in_order(paths: Vec<String>) -> Vec<String> {
    list::folders_in_order(paths)
}

/// Of `paths`, the folders right inside `folder`, by name.
#[uniffi::export]
pub fn folders_inside(folder: String, paths: Vec<String>) -> Vec<String> {
    list::folders_inside(&folder, paths)
}

/// `path` once folder `from` is `to`; itself when it is not in `from`.
#[uniffi::export]
pub fn folder_moved(path: String, from: String, to: String) -> String {
    list::folder_moved(&path, &from, &to)
}

/// The path of a new folder `name` inside `parent`, or none when the name is
/// empty or one of `taken`. `same`: the folder being renamed, which may keep
/// its name.
#[uniffi::export]
pub fn folder_named(
    parent: String,
    name: String,
    taken: Vec<String>,
    same: Option<String>,
) -> Option<String> {
    list::folder_named(&parent, &name, &taken, same.as_deref())
}

/// A file name's extension in capitals; empty without one.
#[uniffi::export]
pub fn file_type(name: String) -> String {
    list::file_type(&name)
}

/// "512 B", "340 KB", "1.2 MB". `point`: the language's decimal mark.
#[uniffi::export]
pub fn file_size(bytes: u64, point: String) -> String {
    list::file_size(bytes, &point)
}

/// The letter section of a title: "A" to "Z", or "#".
#[uniffi::export]
pub fn title_letter(title: String) -> String {
    char::from(list::letter(&title)).to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{Item, UnlockedVault, Vault, VaultLog};
    use vulti_core::rng::OsRng;

    fn login(i: usize) -> Entry {
        Entry {
            id: format!("{i:032x}"),
            host: format!("site{i}.com"),
            username: "me".into(),
            password: format!("Secret-{i}"),
            notes: "Secret-note".into(),
            created_at: 100,
            updated_at: 100,
            ..Entry::default()
        }
    }

    fn vault() -> (Vault, UnlockedVault) {
        let group =
            <p384::SecretKey as p384::elliptic_curve::Generate>::generate_from_rng(&mut OsRng)
                .public_key();
        let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut OsRng);
        let (vault, unlocked) = vault::VaultPublic::create(&group, &k, &mut OsRng).unwrap();
        (Vault(vault), UnlockedVault::new(unlocked))
    }

    fn ask(query: &str) -> IndexAsk {
        IndexAsk {
            query: query.into(),
            sort: IndexSort::Name,
            kind: IndexKind::All,
            factor: None,
            pill: None,
            used: HashMap::new(),
        }
    }

    fn numbers(b: &[u8]) -> Vec<u32> {
        b.chunks(4)
            .map(|c| u32::from_le_bytes(c.try_into().unwrap()))
            .collect()
    }

    #[test]
    fn a_vaults_list_is_made_from_what_reconcile_read_and_goes_with_it() {
        let (vault, unlocked) = vault();
        let log = VaultLog::new();
        for i in [3, 1, 2] {
            log.add(unlocked.seal_entry(&vault, login(i)).unwrap());
        }
        let first = unlocked.reconcile(&vault, &log, 300).unwrap();
        let ix = entry_index(first.list, HashMap::new()).unwrap();
        let got = ix.view(ask("site"), None);
        let ids: Vec<&str> = numbers(&got.rows)
            .iter()
            .map(|i| first.entries[*i as usize].id.as_str())
            .collect();
        assert_eq!(ids, [1, 2, 3].map(|i| login(i).id));
        // The same as one made of the entries an app was given.
        let own = EntryIndex::new(Wiped(first.entries.clone()), HashMap::new());
        assert_eq!(own.view(ask("site"), None), got);

        // Nothing changed: contents that are alike stay alike, so an app
        // that compares them draws nothing.
        let same = unlocked.reconcile(&vault, &log, 300).unwrap();
        assert_eq!(same.list, first.list);
        let mut edited = login(2);
        edited.username = "you".into();
        edited.updated_at = 200;
        log.add(unlocked.seal_entry(&vault, edited).unwrap());
        let second = unlocked.reconcile(&vault, &log, 300).unwrap();
        assert_ne!(second.list, first.list);
        // The one before is still there for a screen that is being drawn.
        assert!(entry_index(first.list, HashMap::new()).is_some());
        // Locked: the vault's lists go with its keys, and an index that an app
        // has not let go of holds nothing more.
        let old = entry_index(first.list, HashMap::new()).unwrap();
        let own_rows = own.view(ask(""), None).rows;
        drop(unlocked);
        for i in [&ix, &old] {
            assert_eq!(i.count(), 0);
            let v = i.view(ask(""), Some(own.pick(vec![login(1).id])));
            assert!(v.rows.is_empty() && v.lines.is_empty() && v.counts == [0; 9]);
            assert!(i.site("site1.com".into(), HashMap::new()).is_empty());
        }
        // One made of the app's own entries is the app's.
        assert_eq!(own.view(ask(""), None).rows, own_rows);
        assert!(entry_index(first.list, HashMap::new()).is_none());
        assert!(entry_index(second.list, HashMap::new()).is_none());
        assert!(entry_index(0, HashMap::new()).is_none());
    }

    /// Everything the list gives an app, read through for a secret.
    #[test]
    fn nothing_returned_holds_a_password_or_a_secret() {
        let mut v: Vec<Entry> = (0..12).map(login).collect();
        for (n, k) in vulti_core::item::kinds().iter().enumerate() {
            let mut e = login(100 + n);
            (e.host, e.username, e.password) = Default::default();
            let secret = |f: &&vulti_core::item::Field| f.secret;
            e.item = Some(Item {
                kind: k.kind.into(),
                title: String::new(),
                fields: k
                    .fields
                    .iter()
                    .filter(secret)
                    .map(|f| (f.key.to_owned(), "Secret-field".to_owned()))
                    .collect(),
                folder: String::new(),
            });
            v.push(e);
        }
        v[1].host = "site2.com".into();
        v[1].label = "work".into();
        let ix = EntryIndex::new(Wiped(v.clone()), HashMap::new());
        let mut all = String::new();
        for sort in [
            IndexSort::Name,
            IndexSort::Newest,
            IndexSort::Changed,
            IndexSort::Label,
            IndexSort::Username,
            IndexSort::Retired,
        ] {
            for query in ["", "s", "site2.com"] {
                let a = IndexAsk {
                    sort,
                    used: HashMap::from([(login(3).id, 5)]),
                    ..ask(query)
                };
                all += &format!("{:?}", ix.view(a, None));
            }
        }
        all += &format!("{:?}", ix.factors(None));
        all += &format!("{:?}", ix.folders(vec![]));
        assert!(all.contains("site2.com") && all.contains("work"));
        assert!(!all.to_lowercase().contains("secret-"));
        // Nor does a search find one, but a note's own text.
        let found = numbers(&ix.view(ask("secret-"), None).rows);
        assert!(found.iter().all(|i| v[*i as usize].item.is_some()));
        assert!(ix.view(ask("secret-field"), None).rows.is_empty());
    }
}
