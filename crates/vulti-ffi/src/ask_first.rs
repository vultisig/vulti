//! Ask first (SPEC.md 6.33): a bot knows which logins it may ask for, and
//! how healthy each password is, and gets their passwords only for a time
//! the owner allows (`seal_login_grant`). A shared secret key goes to a
//! bot the same way, always: its name and type, and its secret only in a
//! grant.

use crate::{
    from_blob, member_share, password_health, photo_ids, share_kind, shared_logins, to_blob,
    Adapter, DeviceKeyProvider, Entry, Result, SharedState, VultiError,
};
use std::collections::HashMap;
use std::sync::Arc;
use vulti_core::rng::OsRng;
use vulti_core::PublicKey;

/// At most this many ask-first logins in one package.
pub(crate) const MAX_ASK_FIRST: usize = 4096;
/// At most this many logins in one ask, and so in one grant.
pub const MAX_ASK_LOGINS: usize = 50;

/// A login a bot on Ask first may ask for: what it is, never its password.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record, serde::Serialize, serde::Deserialize)]
pub struct AskFirstLogin {
    pub id: String,
    pub host: String,
    pub username: String,
    /// It has a one-time code the owner keeps (`Entry.owner_code`).
    #[serde(default)]
    pub owner_code: bool,
    /// Set while its password wants changing (as Password health counts it).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub health: Option<AskHealth>,
    /// "" for a login; "secret" for a secret key, which has no host or
    /// username but its `title` and `key_type`.
    #[uniffi(default = "")]
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub kind: String,
    /// A secret key's title.
    #[uniffi(default = "")]
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub title: String,
    /// A secret key's type: "API key" or "Private key" ("" if not set).
    #[uniffi(default = "")]
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub key_type: String,
}

/// `AskFirstLogin.kind` of a secret key.
pub const SECRET_KIND: &str = "secret";

/// The shared secret keys of a member's choice (`member_share` of `state`
/// already applied, or the default), as (id, title, type), by id: what a
/// bot is told of them. Never their secret.
pub(crate) fn shared_secret_names(
    state: SharedState,
    entries: Vec<Entry>,
) -> Vec<(String, String, String)> {
    shared_secrets(&state, &entries)
        .into_iter()
        .map(|e| {
            let it = e.item.clone().unwrap_or_else(|| crate::Item {
                kind: SECRET_KIND.into(),
                title: String::new(),
                fields: HashMap::new(),
                folder: String::new(),
            });
            (
                e.id.clone(),
                it.title,
                it.fields.get("type").cloned().unwrap_or_default(),
            )
        })
        .collect()
}

/// The ids of what `state` shares: `shared_logins`' entries and the secret
/// keys (which go to bots as ask first, never whole). What the apps mark as
/// shared.
#[uniffi::export]
pub fn shared_ids(state: SharedState, entries: Vec<Entry>) -> Vec<String> {
    let mut ids: Vec<String> = shared_secrets(&state, &entries)
        .into_iter()
        .map(|e| e.id.clone())
        .collect();
    ids.extend(shared_logins(state, entries).into_iter().map(|e| e.id));
    ids.sort();
    ids.dedup();
    ids
}

/// The secret keys in `state`'s choice, live, sorted by id.
fn shared_secrets<'a>(state: &SharedState, entries: &'a [Entry]) -> Vec<&'a Entry> {
    let photos = photo_ids(entries);
    let whole = state.kinds.iter().any(|k| k == SECRET_KIND);
    let mut out: Vec<&Entry> = entries
        .iter()
        .filter(|e| e.retired_at == 0 && share_kind(e, &photos) == Some(SECRET_KIND))
        .filter(|e| whole || state.ids.contains(&e.id))
        .collect();
    out.sort_by(|a, b| a.id.cmp(&b.id));
    out.dedup_by(|a, b| a.id == b.id);
    out
}

/// Why an ask-first login's password wants changing.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record, serde::Serialize, serde::Deserialize)]
pub struct AskHealth {
    /// Any of "breached", "reused", "weak", "old", in that order.
    pub why: Vec<String>,
    /// How many other logins in the vault have the same password.
    #[serde(default)]
    pub reused: u32,
    /// The same number for this member's logins that share one password,
    /// numbered afresh in each package; 0 when none of its others shares it.
    #[serde(default)]
    pub group: u32,
    /// Weak: the reason line ("" if not weak).
    #[serde(default)]
    pub weak: String,
    /// Unix seconds the password last changed (0: not known).
    #[serde(default)]
    pub changed: u64,
}

/// What one member's package carries: `logins` whole, `ask_first` cut down.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct MemberLogins {
    pub logins: Vec<Entry>,
    pub ask_first: Vec<AskFirstLogin>,
}

fn is_login(e: &Entry) -> bool {
    e.item.is_none() && e.file.is_none()
}

/// What member `member_id` gets, for its package: `shared_logins` of
/// `member_share`, and for a bot on Ask first (`SharedMember.agent` and
/// `ask`) its logins not in `open_ids` moved to `ask_first`, without
/// password or notes, each with its health from the whole vault
/// (`entries`, `now`, `ranges` as for `password_health`). Every member that
/// is not a bot on Ask first gets everything in `logins`, as before.
#[uniffi::export]
pub fn member_logins(
    state: SharedState,
    entries: Vec<Entry>,
    member_id: String,
    now: u64,
    ranges: HashMap<String, String>,
) -> MemberLogins {
    let member = state.members.iter().find(|m| m.id == member_id).cloned();
    let chosen = member_share(state, member_id);
    // A bot's shared secret keys: always ask first, on either choice.
    let keys: Vec<AskFirstLogin> = if member.as_ref().is_some_and(|m| m.agent) {
        shared_secret_names(chosen.clone(), entries.clone())
            .into_iter()
            .map(|(id, title, key_type)| AskFirstLogin {
                id,
                host: String::new(),
                username: String::new(),
                owner_code: false,
                health: None,
                kind: SECRET_KIND.into(),
                title,
                key_type,
            })
            .collect()
    } else {
        Vec::new()
    };
    let shared = shared_logins(chosen, entries.clone());
    let Some(m) = member.filter(|m| m.agent && m.ask) else {
        return MemberLogins {
            logins: shared,
            ask_first: keys.into_iter().take(MAX_ASK_FIRST).collect(),
        };
    };
    let (asked, logins): (Vec<Entry>, Vec<Entry>) = shared
        .into_iter()
        .partition(|e| is_login(e) && !m.open_ids.contains(&e.id));

    let health = password_health(entries.clone(), now, ranges, Vec::new());
    let by_id: HashMap<&str, &crate::LoginHealth> =
        health.logins.iter().map(|h| (h.id.as_str(), h)).collect();
    let originals: HashMap<&str, &Entry> = entries.iter().map(|e| (e.id.as_str(), e)).collect();
    // Groups: passwords two or more of this member's logins share.
    let mut count: HashMap<&str, u32> = HashMap::new();
    for e in asked.iter().chain(logins.iter().filter(|e| is_login(e))) {
        if !e.password.is_empty() {
            *count.entry(e.password.as_str()).or_default() += 1;
        }
    }
    let mut groups: HashMap<&str, u32> = HashMap::new();
    let mut ask_first = Vec::new();
    for e in asked.iter().take(MAX_ASK_FIRST) {
        let h = by_id.get(e.id.as_str()).and_then(|h| {
            let mut why = Vec::new();
            if h.breaches > 0 {
                why.push("breached".to_owned());
            }
            if h.reused > 1 {
                why.push("reused".to_owned());
            }
            if h.weak.is_some() {
                why.push("weak".to_owned());
            }
            if h.old {
                why.push("old".to_owned());
            }
            if why.is_empty() {
                return None;
            }
            let group = if count.get(e.password.as_str()).copied().unwrap_or(0) > 1 {
                let next = groups.len() as u32 + 1;
                *groups.entry(e.password.as_str()).or_insert(next)
            } else {
                0
            };
            let original = originals.get(e.id.as_str());
            Some(AskHealth {
                why,
                reused: h.reused.saturating_sub(1),
                group,
                weak: h.weak.clone().unwrap_or_default(),
                changed: original.map_or(0, |o| {
                    o.password_history
                        .first()
                        .map_or(o.updated_at, |p| p.replaced_at)
                }),
            })
        });
        ask_first.push(AskFirstLogin {
            id: e.id.clone(),
            host: e.host.clone(),
            username: e.username.clone(),
            owner_code: e.owner_code,
            health: h,
            kind: String::new(),
            title: String::new(),
            key_type: String::new(),
        });
    }
    let room = MAX_ASK_FIRST.saturating_sub(ask_first.len());
    ask_first.extend(keys.into_iter().take(room));
    MemberLogins { logins, ask_first }
}

/// One login a grant lets a bot use, or one secret key (`kind` "secret":
/// `password` is its secret, `title`, `key_type`, `passphrase` and
/// `public` its other fields; no host, username or notes).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record, serde::Serialize, serde::Deserialize)]
pub struct GrantLogin {
    pub id: String,
    pub host: String,
    pub username: String,
    pub password: String,
    #[serde(default)]
    pub notes: String,
    #[uniffi(default = "")]
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub kind: String,
    #[uniffi(default = "")]
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub title: String,
    #[uniffi(default = "")]
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub key_type: String,
    #[uniffi(default = "")]
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub passphrase: String,
    #[uniffi(default = "")]
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub public: String,
}

/// A grant as the owner's sharing record keeps it (`SharedMember.grants`):
/// which entries, never what is in them.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record, serde::Serialize, serde::Deserialize)]
pub struct MemberGrant {
    /// The ask it answered.
    pub id: String,
    /// The logins and secret keys allowed.
    pub ids: Vec<String>,
    /// How many of `ids` are secret keys.
    #[serde(default)]
    pub keys: u32,
    /// "use" or "change".
    pub purpose: String,
    /// Unix seconds it was allowed, and when it ends.
    pub at: u64,
    pub until: u64,
    /// End access: over before `until`.
    #[uniffi(default = false)]
    #[serde(default)]
    pub ended: bool,
}

/// What member `member_id`'s grants running at `now` give, with the vault's
/// values of now: each one's entries that are still ask first for it. A
/// session with the member sends one again when it differs, so a password
/// changed meanwhile reaches the bot. One with nothing left is left out.
#[uniffi::export]
pub fn running_grants(
    state: SharedState,
    entries: Vec<Entry>,
    member_id: String,
    now: u64,
) -> Vec<LoginGrant> {
    let Some(m) = state
        .members
        .iter()
        .find(|m| m.id == member_id && m.agent)
        .cloned()
    else {
        return Vec::new();
    };
    let live: Vec<&MemberGrant> = m
        .grants
        .iter()
        .filter(|g| !g.ended && g.until > now)
        .collect();
    if live.is_empty() {
        return Vec::new();
    }
    let shared = shared_ids(member_share(state, member_id), entries.clone());
    let asked: HashMap<&str, GrantLogin> = entries
        .iter()
        .filter(|e| shared.binary_search(&e.id).is_ok())
        .filter(|e| !is_login(e) || (m.ask && !m.open_ids.contains(&e.id)))
        .filter_map(|e| Some((e.id.as_str(), grant_item(e.clone())?)))
        .collect();
    live.into_iter()
        .map(|g| LoginGrant {
            id: g.id.clone(),
            member: m.id.clone(),
            until: g.until,
            purpose: g.purpose.clone(),
            logins: g
                .ids
                .iter()
                .filter_map(|id| asked.get(id.as_str()).cloned())
                .collect(),
        })
        .filter(|g| !g.logins.is_empty())
        .collect()
}

/// What a grant gives of `entry`: a login's password and notes, or a
/// secret key's fields. `None` for anything else (it cannot be granted).
#[uniffi::export]
pub fn grant_item(entry: Entry) -> Option<GrantLogin> {
    if entry.deleted || entry.retired_at != 0 || entry.file.is_some() {
        return None;
    }
    match entry.item {
        None if !entry.password.is_empty() => Some(GrantLogin {
            id: entry.id,
            host: entry.host,
            username: entry.username,
            password: entry.password,
            notes: entry.notes,
            kind: String::new(),
            title: String::new(),
            key_type: String::new(),
            passphrase: String::new(),
            public: String::new(),
        }),
        Some(it) if it.kind == SECRET_KIND => {
            let f = |k: &str| it.fields.get(k).cloned().unwrap_or_default();
            Some(GrantLogin {
                id: entry.id,
                host: String::new(),
                username: String::new(),
                password: f("secret"),
                notes: String::new(),
                kind: SECRET_KIND.into(),
                title: it.title.clone(),
                key_type: f("type"),
                passphrase: f("passphrase"),
                public: f("public"),
            })
        }
        _ => None,
    }
}

/// What the owner allowed a bot, until when (SPEC.md 6.33).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record, serde::Serialize, serde::Deserialize)]
pub struct LoginGrant {
    /// The ask it answers.
    pub id: String,
    /// The member it is for.
    pub member: String,
    /// Unix seconds it ends.
    pub until: u64,
    /// "use" or "change".
    pub purpose: String,
    pub logins: Vec<GrantLogin>,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct GrantNote {
    /// Always "login_grant": a share package never opens as a grant.
    t: String,
    v: u8,
    #[serde(flatten)]
    grant: LoginGrant,
}

const GRANT_TAG: &str = "login_grant";

/// Seal a grant to the bot's device key (`SharedMember.key`), so the owner's
/// other devices can carry it on and read nothing.
#[uniffi::export]
pub fn seal_login_grant(member_key: Vec<u8>, grant: LoginGrant) -> Result<Vec<u8>> {
    let recipient = PublicKey::from_sec1_bytes(&member_key).map_err(|_| VultiError::Malformed {
        reason: "bad member key".into(),
    })?;
    if grant.logins.is_empty() || grant.logins.len() > MAX_ASK_LOGINS {
        return Err(VultiError::Malformed {
            reason: "a grant holds 1 to 50 logins".into(),
        });
    }
    let plain = to_blob(&GrantNote {
        t: GRANT_TAG.to_owned(),
        v: 1,
        grant,
    })?;
    Ok(vulti_core::share::seal_to_device(
        &recipient, &plain, &mut OsRng,
    )?)
}

/// Open a grant sealed to this device's key. `own_key` is its public half.
#[uniffi::export]
pub fn open_login_grant(
    key: Arc<dyn DeviceKeyProvider>,
    own_key: Vec<u8>,
    sealed: Vec<u8>,
) -> Result<LoginGrant> {
    let own = PublicKey::from_sec1_bytes(&own_key).map_err(|_| VultiError::Malformed {
        reason: "bad member key".into(),
    })?;
    let plain = vulti_core::share::open_with_device(&Adapter(key.as_ref()), &own, &sealed)?;
    let note: GrantNote = from_blob(&plain)?;
    if note.t != GRANT_TAG || note.v != 1 || note.grant.logins.len() > MAX_ASK_LOGINS {
        return Err(VultiError::Malformed {
            reason: "not a login grant".into(),
        });
    }
    Ok(note.grant)
}

/// What a locked device keeps of one bot, to answer its asks (SPEC.md 6.33):
/// the logins it has ask first that Get finds on a locked device too, as a
/// grant gives them. `key` and `name` are kept in here, under the same seal
/// as the passwords, so that nothing beside them can point an Allow at
/// another key.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record, serde::Serialize, serde::Deserialize)]
pub struct LockedBot {
    pub id: String,
    pub name: String,
    /// The bot's device key (`SharedMember.key`): grants are sealed to it.
    pub key: Vec<u8>,
    pub logins: Vec<GrantLogin>,
}

/// The bots of the unlocked vault as a locked device keeps them. Only
/// logins in quick access (`Entry.quick`): one that a locked Get does not
/// find is not given while locked either. Never a secret key, which a
/// locked device does not hold, and never a one-time code.
#[uniffi::export]
pub fn locked_bots(state: SharedState, entries: Vec<Entry>) -> Vec<LockedBot> {
    state
        .members
        .iter()
        .filter(|m| m.agent && m.ask)
        .map(|m| LockedBot {
            id: m.id.clone(),
            name: m.name.clone(),
            key: m.key.clone(),
            logins: {
                let shared = shared_ids(member_share(state.clone(), m.id.clone()), entries.clone());
                entries
                    .iter()
                    .filter(|e| is_login(e) && e.quick && !m.open_ids.contains(&e.id))
                    .filter(|e| shared.binary_search(&e.id).is_ok())
                    .filter_map(|e| grant_item(e.clone()))
                    .take(MAX_ASK_FIRST)
                    .collect()
            },
        })
        .filter(|b| !b.logins.is_empty())
        .collect()
}

#[derive(serde::Serialize, serde::Deserialize)]
struct LockedBotsNote {
    /// Always "locked_bots".
    t: String,
    v: u8,
    /// The vault they are of.
    mark: String,
    bots: Vec<LockedBot>,
}

const LOCKED_BOTS_TAG: &str = "locked_bots";

/// Seal `bots` of the vault with `mark` to a device's own quick key
/// (`device_key`: its public half). Needs no user check.
#[uniffi::export]
pub fn seal_locked_bots(
    device_key: Vec<u8>,
    mark: String,
    bots: Vec<LockedBot>,
) -> Result<Vec<u8>> {
    let recipient = PublicKey::from_sec1_bytes(&device_key).map_err(|_| VultiError::Malformed {
        reason: "bad device key".into(),
    })?;
    let plain = to_blob(&LockedBotsNote {
        t: LOCKED_BOTS_TAG.to_owned(),
        v: 1,
        mark,
        bots,
    })?;
    Ok(vulti_core::share::seal_to_device(
        &recipient, &plain, &mut OsRng,
    )?)
}

/// Open what `seal_locked_bots` made for the vault with `mark`. One
/// device-key operation: call it under a user check. Fails for another
/// vault's.
#[uniffi::export]
pub fn open_locked_bots(
    key: Arc<dyn DeviceKeyProvider>,
    own_key: Vec<u8>,
    mark: String,
    sealed: Vec<u8>,
) -> Result<Vec<LockedBot>> {
    let own = PublicKey::from_sec1_bytes(&own_key).map_err(|_| VultiError::Malformed {
        reason: "bad device key".into(),
    })?;
    let plain = vulti_core::share::open_with_device(&Adapter(key.as_ref()), &own, &sealed)?;
    let note: LockedBotsNote = from_blob(&plain)?;
    if note.t != LOCKED_BOTS_TAG || note.v != 1 || note.mark != mark {
        return Err(VultiError::Malformed {
            reason: "not this vault's bots".into(),
        });
    }
    Ok(note.bots)
}
