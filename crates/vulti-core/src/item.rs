//! Typed items: payment cards, IDs, Wi-Fi networks, secure notes, secret
//! keys (private keys, API keys, seed phrases) and SSH keys, carried on an ordinary entry as [`crate::vault::Entry::item`].
//!
//! An item is a kind, a title and a map of named text fields. The kinds and
//! their fields are defined once here ([`kinds`]) so every app shows the
//! same form, hides the same secrets and searches the same text. The map
//! keeps the format open: a field or kind this version does not know is
//! kept as it is, read back unchanged and never makes a record fail to
//! parse (a record that fails to parse is retired at the next reconcile, so
//! a strict format here would let an older device delete a newer one's
//! items).
//!
//! An item entry has an empty host, username and password, `quick = false`
//! and no file. Its notes are the entry's notes; a secure note's text is
//! the entry's notes. A locked Get finds part of an item (`SPEC.md` 6.24,
//! 6.25): never a card's PIN or whole CVV, an SSH key's private key, or
//! anything of a secret key. A locked device may add an item but not change
//! or remove one (but for a member's Edit of a shared note), and a member is given what a locked Get shows and no
//! more, a bot a secret key only when the owner allows it (6.16, 6.33).

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use zeroize::{Zeroize, Zeroizing};

pub const CARD: &str = "card";
pub const IDENTITY: &str = "identity";
pub const WIFI: &str = "wifi";
pub const NOTE: &str = "note";
pub const SSH: &str = "ssh";
/// A private key, API key or seed phrase (`SPEC.md` 6.16). SSH keys are
/// offered and listed with them ([`Kind::group`]) but keep their own kind,
/// which the SSH agent signs with.
pub const SECRET: &str = "secret";

/// A secret key's types: picked from the + menu, kept in its `type` field
/// (not a row of the form), and its name when it has no title.
pub const SECRET_TYPES: &[&str] = &["Private key", "API key"];

/// What an item entry carries. Its `Debug` shows no value, and every text in
/// it is wiped when it is dropped; a copy handed out (a clone of a field, the
/// JSON, a QR code's text) is the caller's to wipe.
#[derive(Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(from = "Stored")]
pub struct Item {
    /// One of [`CARD`], [`IDENTITY`], [`WIFI`], [`NOTE`], [`SECRET`],
    /// [`SSH`]; any other value is an item of a kind this version does not
    /// know, shown by its title and notes only.
    pub kind: String,
    /// What the user calls it ("Visa", "Passport", "Home"). May be empty;
    /// see [`Item::display_title`].
    #[serde(skip_serializing_if = "String::is_empty")]
    pub title: String,
    /// The kind's fields by key (see [`kinds`]). Empty fields may be left
    /// out. Unknown keys are kept.
    #[serde(skip_serializing_if = "BTreeMap::is_empty")]
    pub fields: BTreeMap<String, String>,
    /// The folder a note sits in on the Files side, as a file's
    /// ([`crate::blob::FileRef::folder`]): names joined by "/", empty for the
    /// top level. Only arranges the explorer. Absent on older records.
    #[serde(skip_serializing_if = "String::is_empty")]
    pub folder: String,
}

/// An item as it is read (an [`Item`]'s fields: keep the two alike), so that what is dropped on the way (of an item
/// that is refused, or a value a repeated key replaces) is wiped.
#[derive(Deserialize)]
struct Stored {
    kind: Text,
    #[serde(default)]
    title: Text,
    #[serde(default)]
    fields: BTreeMap<String, Text>,
    #[serde(default)]
    folder: Text,
}

#[derive(Default)]
struct Text(Zeroizing<String>);

impl<'de> Deserialize<'de> for Text {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        String::deserialize(d).map(|s| Text(Zeroizing::new(s)))
    }
}

impl From<Text> for String {
    fn from(mut t: Text) -> String {
        std::mem::take(&mut *t.0)
    }
}

impl From<Stored> for Item {
    fn from(s: Stored) -> Item {
        Item {
            kind: s.kind.into(),
            title: s.title.into(),
            fields: s.fields.into_iter().map(|(k, v)| (k, v.into())).collect(),
            folder: s.folder.into(),
        }
    }
}

impl Zeroize for Item {
    fn zeroize(&mut self) {
        self.kind.zeroize();
        self.title.zeroize();
        self.folder.zeroize();
        while let Some((mut key, mut value)) = self.fields.pop_first() {
            key.zeroize();
            value.zeroize();
        }
    }
}

impl Drop for Item {
    fn drop(&mut self) {
        self.zeroize();
    }
}

/// The kind and the title's length only: the fields hold card numbers,
/// passwords and keys, and even a title can say more than a log should.
impl std::fmt::Debug for Item {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Item")
            .field("kind", &self.kind)
            .field("title_len", &self.title.len())
            .finish_non_exhaustive()
    }
}

/// One field of a kind, as the forms show it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Field {
    /// The key in [`Item::fields`].
    pub key: &'static str,
    pub label: &'static str,
    /// Hidden until revealed, copied as a secret (cleared from the
    /// clipboard), never searched.
    pub secret: bool,
    /// Several lines (keys).
    pub multiline: bool,
    /// Placeholder text for the form.
    pub hint: &'static str,
    /// When not empty, the value is one of these (the form offers a picker).
    pub choices: &'static [&'static str],
    /// A date, stored as YYYY-MM-DD (the form offers a date picker).
    pub date: bool,
}

/// A kind of item and its fields, in form order.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Kind {
    pub kind: &'static str,
    /// "Card", "ID": the add menu, the filter and the row's type.
    pub name: &'static str,
    /// The filter's plural, "Cards".
    pub plural: &'static str,
    pub fields: &'static [Field],
    /// The kind it is offered and filtered under: its own, or another's
    /// (an SSH key is a type of [`SECRET`] in the + menu and the filter).
    pub group: &'static str,
    /// The form has a Title the user types (a note, a secret key); other
    /// kinds are named from their fields ([`Item::auto_title`]).
    pub titled: bool,
    /// The types the + menu offers under this kind, kept in its `type`
    /// field ([`SECRET_TYPES`]); empty for most kinds.
    pub types: &'static [&'static str],
}

const fn field(key: &'static str, label: &'static str, hint: &'static str) -> Field {
    Field {
        key,
        label,
        secret: false,
        multiline: false,
        hint,
        choices: &[],
        date: false,
    }
}

const fn secret(key: &'static str, label: &'static str, hint: &'static str) -> Field {
    Field {
        key,
        label,
        secret: true,
        multiline: false,
        hint,
        choices: &[],
        date: false,
    }
}

const fn date(key: &'static str, label: &'static str) -> Field {
    Field {
        key,
        label,
        secret: false,
        multiline: false,
        hint: "YYYY-MM-DD",
        choices: &[],
        date: true,
    }
}

/// A card's network field's choices ([`card_network`] picks one from the
/// number).
pub const CARD_NETWORKS: &[&str] = &[
    "Visa",
    "Mastercard",
    "Amex",
    "Discover",
    "UnionPay",
    "JCB",
    "Diners Club",
];

/// The fewest digits a card number has (ISO/IEC 7812: 8 to 19). A shorter
/// one was cut off, or is only the last four.
pub const CARD_DIGITS: usize = 8;

/// The network a card number belongs to, from its first digits; None when
/// they match none of [`CARD_NETWORKS`] (Maestro, RuPay and Mir are not
/// among them). Spaces and dashes are ignored. 62 counts as UnionPay, though
/// Discover carries some of it. The check digit is not looked at: a mistyped
/// number is still that network's.
pub fn card_network(number: &str) -> Option<&'static str> {
    let d = digits(number);
    let n = |len: usize| d.get(..len).and_then(|p| p.parse::<u32>().ok());
    let within = |len: usize, lo: u32, hi: u32| n(len).is_some_and(|v| (lo..=hi).contains(&v));
    if d.starts_with('4') {
        Some("Visa")
    } else if within(2, 51, 55) || within(4, 2221, 2720) {
        Some("Mastercard")
    } else if within(2, 34, 34) || within(2, 37, 37) {
        Some("Amex")
    } else if d.starts_with("6011") || within(2, 65, 65) || within(3, 644, 649) {
        Some("Discover")
    } else if within(2, 62, 62) || within(4, 8100, 8171) {
        Some("UnionPay")
    } else if within(4, 3528, 3589) {
        Some("JCB")
    } else if within(2, 36, 36) || within(3, 300, 305) || within(4, 3095, 3095) || within(2, 38, 39)
    {
        Some("Diners Club")
    } else {
        None
    }
}

/// The digits of a card number, wiped when dropped.
fn digits(number: &str) -> Zeroizing<String> {
    // Room for all of it: a string that grows leaves its old copy behind.
    let mut d = Zeroizing::new(String::with_capacity(number.len()));
    d.extend(number.chars().filter(char::is_ascii_digit));
    d
}

/// The last four digits of a card's number, to tell it by; none of a number
/// under [`CARD_DIGITS`] digits, where four would be most of it. The decimal
/// digits of any script count: this is what the user typed.
pub fn last_four(number: &str) -> String {
    let digits = Zeroizing::new(crate::list_model::digits(number));
    let count = digits.chars().count();
    if count < CARD_DIGITS {
        return String::new();
    }
    digits.chars().skip(count - 4).collect()
}

/// What an item is saved with, but for its fields' values: those stay with
/// the app.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Form {
    pub title: String,
    /// Where a note goes on the Files side; empty for every other kind.
    pub folder: String,
    /// Which of the edited item's fields stay as they are, by their place:
    /// those this version does not know. The kind's own are the form's now.
    pub kept: Vec<usize>,
}

/// An item of `kind` as the form saves it. `keys`: the fields of the item
/// that is edited, none for a new one.
pub fn form<'a>(
    kind: &str,
    title: &str,
    folder: &str,
    keys: impl IntoIterator<Item = &'a str>,
) -> Form {
    let known = self::kind(kind).map_or(&[][..], |k| k.fields);
    let unknown = |(_, key): &(usize, &str)| known.iter().all(|f| f.key != *key);
    Form {
        title: crate::sites::trim(title).to_owned(),
        folder: if kind == NOTE {
            crate::blob::folder_path(folder)
        } else {
            String::new()
        },
        kept: keys
            .into_iter()
            .enumerate()
            .filter(unknown)
            .map(|(i, _)| i)
            .collect(),
    }
}

const KINDS: &[Kind] = &[
    Kind {
        kind: CARD,
        name: "Card",
        plural: "Cards",
        group: CARD,
        titled: false,
        types: &[],
        fields: &[
            field("issuer", "Bank or issuer", "ANZ, Chase…"),
            Field {
                key: "network",
                label: "Network",
                secret: false,
                multiline: false,
                hint: "",
                choices: CARD_NETWORKS,
                date: false,
            },
            field("cardholder", "Cardholder", "Name on card"),
            secret("number", "Number", "Card number"),
            field("expiry", "Expiry", "MM/YY"),
            secret("cvv", "CVV", "Security code"),
            secret("pin", "PIN", "Optional"),
        ],
    },
    Kind {
        kind: IDENTITY,
        name: "ID",
        plural: "IDs",
        group: IDENTITY,
        titled: false,
        types: &[],
        fields: &[
            field("document", "Kind", "Passport, driver's licence…"),
            field("name", "Name", "Full name"),
            date("birth", "Date of birth"),
            field("number", "Number", "Document number"),
            field("issuer", "Issuer or country", ""),
            date("issued", "Issued"),
            date("expires", "Expires"),
        ],
    },
    Kind {
        kind: WIFI,
        name: "Wi-Fi",
        plural: "Wi-Fi",
        group: WIFI,
        titled: false,
        types: &[],
        fields: &[
            field("ssid", "Network name", "SSID"),
            secret("password", "Password", ""),
        ],
    },
    Kind {
        kind: NOTE,
        name: "Secure note",
        plural: "Notes",
        fields: &[],
        group: NOTE,
        titled: true,
        types: &[],
    },
    Kind {
        kind: SECRET,
        name: "Secret key",
        plural: "Secret keys",
        fields: &[
            Field {
                key: "public",
                label: "Public key or address",
                secret: false,
                multiline: true,
                hint: "Optional",
                choices: &[],
                date: false,
            },
            Field {
                key: "secret",
                label: "Private key or mnemonic",
                secret: true,
                multiline: true,
                hint: "The private key, seed phrase or API key",
                choices: &[],
                date: false,
            },
            secret("passphrase", "Passphrase", "Optional"),
        ],
        group: SECRET,
        titled: true,
        types: SECRET_TYPES,
    },
    Kind {
        kind: SSH,
        name: "SSH key",
        plural: "SSH keys",
        group: SECRET,
        titled: false,
        types: &[],
        fields: &[
            Field {
                key: "private_key",
                label: "Private key",
                secret: true,
                multiline: true,
                hint: "-----BEGIN OPENSSH PRIVATE KEY-----",
                choices: &[],
                date: false,
            },
            Field {
                key: "public_key",
                label: "Public key",
                secret: false,
                multiline: true,
                hint: "ssh-ed25519 AAAA…",
                choices: &[],
                date: false,
            },
            secret("passphrase", "Passphrase", "Optional"),
        ],
    },
];

/// Every kind this version knows, in menu order.
pub fn kinds() -> &'static [Kind] {
    KINDS
}

/// The kind named `kind`, if this version knows it.
pub fn kind(kind: &str) -> Option<&'static Kind> {
    KINDS.iter().find(|k| k.kind == kind)
}

/// The field a card or ID keeps its photos in (`SPEC.md` 6.16): the entry
/// ids of the photo file entries taken when it was scanned, comma
/// separated, oldest first. Not one of the kind's fields, so no form shows
/// it, and an older version keeps it as any unknown field.
pub const PHOTOS: &str = "photos";

impl Item {
    pub fn field(&self, key: &str) -> &str {
        self.fields.get(key).map(String::as_str).unwrap_or("")
    }

    /// The entry ids of its photos ([`PHOTOS`]), oldest first.
    pub fn photos(&self) -> Vec<String> {
        self.field(PHOTOS)
            .split(',')
            .map(str::trim)
            .filter(|id| !id.is_empty())
            .map(str::to_owned)
            .collect()
    }

    /// The same item with these photos (none: the field goes).
    pub fn with_photos(mut self, ids: &[String]) -> Self {
        let ids: Vec<&str> = ids
            .iter()
            .map(|id| id.trim())
            .filter(|id| !id.is_empty() && !id.contains(','))
            .collect();
        if ids.is_empty() {
            self.fields.remove(PHOTOS);
        } else {
            self.fields.insert(PHOTOS.to_owned(), ids.join(","));
        }
        self
    }

    /// An ID's name from its own fields: "<first name> <document> <issuer>"
    /// ("AJ Driver's licence NT"), the issuer up to its first comma; empty
    /// when none of them has a value. What a scan names an ID.
    pub fn id_name(&self) -> String {
        let first = self.field("name").split_whitespace().next().unwrap_or("");
        let issuer = self.field("issuer").split(',').next().unwrap_or("").trim();
        [first, self.field("document").trim(), issuer]
            .into_iter()
            .filter(|p| !p.is_empty())
            .collect::<Vec<_>>()
            .join(" ")
    }

    /// The label of a photo kept with this item: an ID's `id_name` (so the
    /// photos of two IDs never share a label, whatever their titles), else
    /// what the row is called; then " photo".
    pub fn photo_label(&self) -> String {
        let id = if self.kind == IDENTITY {
            self.id_name()
        } else {
            String::new()
        };
        format!(
            "{} photo",
            if id.is_empty() {
                self.display_title()
            } else {
                id
            }
        )
    }

    /// What a row is called: the title; without one a name from the
    /// item's own fields ([`Item::auto_title`]).
    pub fn display_title(&self) -> String {
        let title = self.title.trim();
        if !title.is_empty() {
            return title.to_owned();
        }
        self.auto_title()
    }

    /// [`Item::display_title`], and whether it is a word of this module (the
    /// kind's name, a secret key's type, "Item") that an app may translate,
    /// not the user's.
    pub fn called(&self) -> (String, bool) {
        let shown = self.display_title();
        let word = self.title.trim().is_empty()
            && kind(&self.kind)
                .is_none_or(|k| shown == k.name || k.types.contains(&shown.as_str()));
        (shown, word)
    }

    /// The name an item gets when its title is empty, so the user rarely
    /// needs to type one:
    /// - a card: bank, network and last four digits ("ANZ Visa •• 4242"),
    ///   the network read from the number when not picked. The digits, and a
    ///   network read from them, only from [`CARD_DIGITS`] digits on: fewer
    ///   are not a card number, and four would be shown whole;
    /// - an ID: its [`Item::id_name`] ("AJ Passport AUS");
    /// - an SSH key: the comment at the end of its public key
    ///   ("me@laptop"), else its type ("ed25519 key"), and neither when
    ///   the field holds something else;
    /// - otherwise the first non-secret field of one line that has a value
    ///   (a Wi-Fi network's name);
    ///
    /// then the kind's name.
    pub fn auto_title(&self) -> String {
        let own = match self.kind.as_str() {
            CARD => self.card_name(),
            IDENTITY => self.id_name(),
            SSH => self.ssh_name(),
            SECRET => self.field("type").trim().to_owned(),
            _ => String::new(),
        };
        if !own.is_empty() {
            return own;
        }
        let known = kind(&self.kind);
        known
            .and_then(|k| {
                k.fields
                    .iter()
                    .filter(|f| !f.secret && !f.multiline)
                    .map(|f| self.field(f.key).trim())
                    .find(|v| !v.is_empty())
            })
            .map(str::to_owned)
            .unwrap_or_else(|| known.map_or("Item", |k| k.name).to_owned())
    }

    fn card_name(&self) -> String {
        let digits = digits(self.field("number"));
        let last = if digits.len() >= CARD_DIGITS {
            format!("•• {}", &digits[digits.len() - 4..])
        } else {
            String::new()
        };
        [self.field("issuer").trim(), self.network(), last.as_str()]
            .into_iter()
            .filter(|p| !p.is_empty())
            .collect::<Vec<_>>()
            .join(" ")
    }

    /// A card's network: the one picked, else the one its number says
    /// (empty for no such number).
    fn network(&self) -> &str {
        let number = self.field("number");
        match self.field("network").trim() {
            "" if number.bytes().filter(u8::is_ascii_digit).count() >= CARD_DIGITS => {
                card_network(number).unwrap_or("")
            }
            n => n,
        }
    }

    fn ssh_name(&self) -> String {
        // One line of three parts: type, key, comment. Other text pasted here
        // may be the private key, whose lines must not become a name.
        let mut lines = self.field("public_key").lines();
        let line = lines.find(|l| !l.trim().is_empty()).unwrap_or("");
        let mut parts = line.split_whitespace();
        let Some(kind) = parts.next().and_then(ssh_key_type) else {
            return String::new();
        };
        let comment = parts.skip(1).collect::<Vec<_>>().join(" ");
        if comment.is_empty() {
            format!("{kind} key")
        } else {
            comment
        }
    }

    /// What search looks in, lowercased: the title, the kind's name, every
    /// non-secret field, and the words a row is named by that are none of
    /// these: the network read from a card's number, a secret key's type.
    /// Secrets (a card number or its last digits, a key) are never searched.
    /// Unknown fields are not searched either, since this version cannot
    /// tell whether they are secret. Made for each search: never stored.
    pub fn search_text(&self) -> String {
        let mut parts = vec![self.title.as_str()];
        if let Some(k) = kind(&self.kind) {
            parts.push(k.name);
            let shown = k.fields.iter().filter(|f| !f.secret);
            parts.extend(shown.map(|f| self.field(f.key)));
        }
        match self.kind.as_str() {
            CARD if self.field("network").trim().is_empty() => parts.push(self.network()),
            SECRET => parts.push(self.field("type")),
            _ => {}
        }
        parts.retain(|p| !p.trim().is_empty());
        Zeroizing::new(parts.join("\n")).to_lowercase()
    }

    /// For a Wi-Fi item: the text of a join-network QR code,
    /// `WIFI:T:WPA;S:<ssid>;P:<password>;;` (`T:nopass` and no `P` when it
    /// has no password: an open network), with `\ ; , : "` escaped. `None`
    /// for another kind or a network without a name. The text holds the
    /// password: the caller wipes it.
    pub fn wifi_qr(&self) -> Option<String> {
        if self.kind != WIFI || self.field("ssid").is_empty() {
            return None;
        }
        // No type to keep: a password means WPA (WPA2 and WPA3 join from it too), none an open network.
        let security = if self.field("password").is_empty() {
            "nopass"
        } else {
            "WPA"
        };
        let (ssid, password) = (self.field("ssid"), self.field("password"));
        // Room for all of it, every character escaped: no copy is left behind.
        let mut out = String::with_capacity(32 + 2 * (ssid.len() + password.len()));
        out.push_str("WIFI:T:");
        out.push_str(security);
        out.push_str(";S:");
        escape(ssid, &mut out);
        out.push(';');
        if security != "nopass" {
            out.push_str("P:");
            escape(password, &mut out);
            out.push(';');
        }
        out.push(';');
        Some(out)
    }
}

impl Item {
    /// A Wi-Fi item from a join-network QR code's text (`WIFI:T:WPA;S:<ssid>;
    /// P:<password>;H:true;;`; what a router's sticker, Android's and iOS's
    /// "Share Wi-Fi" show). Titled by the network name, with its password;
    /// `None` for other text or no network name.
    ///
    /// - Fields come in any order, their names in any case. Of a repeated
    ///   field the first that is not empty counts.
    /// - `\` takes the next character as it is. At the very end it stands
    ///   for itself.
    /// - A name or password in quotes that are not escaped is what is inside
    ///   them: the format quotes one that could be read as hex (`"ABCD"`).
    ///   One without quotes is always text, never hex.
    /// - `T:nopass` (any case, spaces around it ignored) is an open network
    ///   and drops the password. Anything else (WPA, WEP, SAE, WPA with the
    ///   WPA3 `R:1`, a type left out or empty) keeps the password there is.
    /// - The type and the other fields (hidden, the WPA2-EAP ones) are not
    ///   kept: an item has no place for them.
    pub fn from_wifi_qr(text: &str) -> Option<Item> {
        let body = text.trim();
        let body = body
            .get(..5)
            .filter(|p| p.eq_ignore_ascii_case("WIFI:"))
            .map(|_| &body[5..])?;
        // As long as the text, so they never grow and leave a copy behind.
        let text = || Zeroizing::new(String::with_capacity(body.len()));
        let (mut key, mut value, mut in_value, mut chars) = (text(), text(), false, body.chars());
        // The value began with a quote, and ends with one so far, both not escaped.
        let (mut opened, mut closed) = (false, false);
        let (mut ssid, mut password, mut security) = (
            Zeroizing::default(),
            Zeroizing::default(),
            Zeroizing::default(),
        );
        let mut found = |key: &str, value: &str, quoted: bool| {
            let slot: &mut Zeroizing<String> = match key.trim() {
                "S" | "s" => &mut ssid,
                "P" | "p" => &mut password,
                "T" | "t" => &mut security,
                _ => return,
            };
            if slot.is_empty() {
                *slot = if quoted && value.len() >= 2 {
                    Zeroizing::new(value[1..value.len() - 1].to_owned())
                } else {
                    Zeroizing::new(value.to_owned())
                };
            }
        };
        while let Some(c) = chars.next() {
            match c {
                '\\' if in_value => {
                    value.push(chars.next().unwrap_or('\\'));
                    closed = false;
                }
                ':' if !in_value => in_value = true,
                ';' => {
                    if in_value && !key.is_empty() {
                        found(&key, &value, opened && closed);
                    }
                    key.clear();
                    value.clear();
                    (in_value, opened, closed) = (false, false, false);
                }
                c if in_value => {
                    closed = c == '"';
                    opened |= closed && value.is_empty();
                    value.push(c);
                }
                c => key.push(c),
            }
        }
        if in_value && !key.is_empty() {
            found(&key, &value, opened && closed);
        }
        if ssid.is_empty() {
            return None;
        }
        let open = security.trim().eq_ignore_ascii_case("nopass");
        let mut fields = BTreeMap::new();
        fields.insert("ssid".to_owned(), ssid.to_string());
        if !open && !password.is_empty() {
            fields.insert("password".to_owned(), password.to_string());
        }
        Some(Item {
            kind: WIFI.to_owned(),
            title: ssid.to_string(),
            fields,
            folder: String::new(),
        })
    }
}

/// The short name of the key type a public key starts with: "ed25519" for
/// `ssh-ed25519`, for its security key form (`sk-...@openssh.com`) and its
/// certificate; `None` for any other word.
fn ssh_key_type(word: &str) -> Option<&str> {
    let t = word.split('@').next().unwrap_or("");
    let t = t.strip_suffix("-cert-v01").unwrap_or(t);
    let t = t.strip_prefix("sk-").unwrap_or(t);
    match t.strip_prefix("ssh-") {
        Some(k) => Some(k).filter(|k| !k.is_empty()),
        None => (t == "ecdsa" || t.starts_with("ecdsa-")).then_some("ecdsa"),
    }
}

fn escape(text: &str, out: &mut String) {
    for c in text.chars() {
        if matches!(c, '\\' | ';' | ',' | ':' | '"') {
            out.push('\\');
        }
        out.push(c);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn item(kind: &str, title: &str, fields: &[(&str, &str)]) -> Item {
        Item {
            folder: String::new(),
            kind: kind.into(),
            title: title.into(),
            fields: fields
                .iter()
                .map(|(k, v)| (k.to_string(), v.to_string()))
                .collect(),
        }
    }

    #[test]
    fn a_cards_last_four_tell_it_only_when_there_are_more() {
        assert_eq!(last_four("4111 1111 1111 4242"), "4242");
        assert_eq!(last_four("12-34-56-78"), "5678");
        assert_eq!(last_four("4111 42"), "");
        assert_eq!(last_four("٤١١١ ١١١١ ١١١١ ٤٢٤٢"), "٤٢٤٢");
        assert_eq!(last_four("4111 1111 1111 4242²"), "4242");
    }

    #[test]
    fn a_form_keeps_the_fields_it_does_not_show() {
        let f = form(
            CARD,
            " Visa\n",
            "Taxes",
            ["cvv", "future", "number", "photos"],
        );
        assert_eq!((f.title.as_str(), f.folder.as_str()), ("Visa", ""));
        assert_eq!(f.kept, [1, 3]);
        assert_eq!(form(NOTE, "", " Taxes / 2026/", []).folder, "Taxes/2026");
        assert_eq!(form("later", "x", "", ["a", "b"]).kept, [0, 1]);
    }

    #[test]
    fn a_name_says_whether_it_is_the_users() {
        let called =
            |kind: &str, title: &str, fields: &[(&str, &str)]| item(kind, title, fields).called();
        assert_eq!(called(CARD, "", &[]), ("Card".into(), true));
        assert_eq!(called(CARD, " Card ", &[]), ("Card".into(), false));
        assert_eq!(
            called(SECRET, "", &[("type", "API key")]),
            ("API key".into(), true)
        );
        assert_eq!(
            called(SECRET, "", &[("type", "Mine")]),
            ("Mine".into(), false)
        );
        assert_eq!(called("later", "", &[]), ("Item".into(), true));
    }

    #[test]
    fn an_item_without_a_title_is_named_from_its_own_fields() {
        let named = |kind: &str, fields: &[(&str, &str)]| item(kind, "", fields).display_title();
        assert_eq!(
            named(
                CARD,
                &[
                    ("issuer", "ANZ"),
                    ("number", "4111 1111 1111 4242"),
                    ("cardholder", "JO")
                ]
            ),
            "ANZ Visa •• 4242",
            "the network from the number"
        );
        assert_eq!(
            named(
                CARD,
                &[
                    ("issuer", "Chase"),
                    ("network", "Mastercard"),
                    ("number", "1111 4111")
                ]
            ),
            "Chase Mastercard •• 4111",
            "a picked network wins"
        );
        assert_eq!(named(CARD, &[("cardholder", "JO SMITH")]), "JO SMITH");
        assert_eq!(named(CARD, &[]), "Card");
        assert_eq!(
            named(
                IDENTITY,
                &[
                    ("document", "Passport"),
                    ("name", "Jo Smith"),
                    ("issuer", "AUS")
                ]
            ),
            "Jo Passport AUS"
        );
        assert_eq!(
            named(SSH, &[("public_key", "ssh-ed25519 AAAAC3 me@laptop")]),
            "me@laptop"
        );
        assert_eq!(
            named(SSH, &[("public_key", "ssh-ed25519 AAAAC3")]),
            "ed25519 key"
        );
        assert_eq!(named(SSH, &[]), "SSH key");
        assert_eq!(named(WIFI, &[("ssid", "Home")]), "Home");
        assert_eq!(
            item(CARD, "Visa Gold", &[("issuer", "ANZ")]).display_title(),
            "Visa Gold"
        );
    }

    #[test]
    fn a_card_number_names_its_network() {
        for (number, network) in [
            ("4111 1111 1111 1111", Some("Visa")),
            ("5500 0000 0000 0004", Some("Mastercard")),
            ("2221 0000 0000 0009", Some("Mastercard")),
            ("3782 822463 10005", Some("Amex")),
            ("6011 0000 0000 0004", Some("Discover")),
            ("6200 0000 0000 0005", Some("UnionPay")),
            ("3530 1113 3330 0000", Some("JCB")),
            ("3056 9309 0259 04", Some("Diners Club")),
            ("3095 0000 0000 00", Some("Diners Club")),
            ("3096 0000 0000 00", None),
            ("8100 0000 0000 0000", Some("UnionPay")),
            ("8171 9900 0000 0000", Some("UnionPay")),
            ("8172 0000 0000 0000", None),
            // Maestro is not a choice: no network rather than a wrong one.
            ("5018 0000 0009", None),
            ("6759 0000 0000 0001", None),
            ("6304 0000 0000 0001", None),
            // Mir, just under Mastercard's 2-series.
            ("2200 0000 0000 0000", None),
            ("2220 9900 0000 0000", None),
            ("2720 9900 0000 0000", Some("Mastercard")),
            ("2721 0000 0000 0000", None),
            ("9999", None),
            ("", None),
        ] {
            assert_eq!(card_network(number), network, "{number}");
        }
    }

    #[test]
    fn a_wifi_qr_reads_back_into_an_item() {
        let home = item(
            WIFI,
            "Home;5G",
            &[("ssid", "Home;5G"), ("password", r#"a:b\c,"d"#)],
        );
        let back = Item::from_wifi_qr(&home.wifi_qr().unwrap()).unwrap();
        assert_eq!(back, home);
        let open = Item::from_wifi_qr("WIFI:S:Cafe;T:nopass;P:ignored;;").unwrap();
        assert_eq!(open.fields.keys().collect::<Vec<_>>(), ["ssid"]);
        assert_eq!(open.title, "Cafe");
        // Android's and iOS's share codes: any order, lower case, WPA3 and hidden.
        let shared = Item::from_wifi_qr("wifi:P:pw123;S:Office;T:SAE;H:true;;").unwrap();
        assert_eq!(
            (
                shared.field("ssid"),
                shared.field("password"),
                shared.fields.len()
            ),
            ("Office", "pw123", 2)
        );
        assert!(Item::from_wifi_qr("WIFI:T:WPA;P:x;;").is_none());
        assert!(Item::from_wifi_qr("https://example.com").is_none());
        assert!(Item::from_wifi_qr("").is_none());
    }

    #[test]
    fn photos_are_kept_beside_the_fields() {
        let id = item(IDENTITY, "Passport", &[("number", "X1")]);
        let with = id
            .clone()
            .with_photos(&["a".into(), " ".into(), "b".into()]);
        assert_eq!(with.photos(), ["a", "b"]);
        assert_eq!(with.field(PHOTOS), "a,b");
        // Not a field the form shows or search reads.
        assert!(!kind(IDENTITY)
            .unwrap()
            .fields
            .iter()
            .any(|f| f.key == PHOTOS));
        assert!(!with.search_text().contains("a,b"));
        assert_eq!(with.with_photos(&[]), id);
    }

    #[test]
    fn wifi_qr_escapes_and_knows_open_networks() {
        let home = item(WIFI, "", &[("ssid", "Home;5G"), ("password", "a:b\\c,\"d")]);
        assert_eq!(
            home.wifi_qr().unwrap(),
            r#"WIFI:T:WPA;S:Home\;5G;P:a\:b\\c\,\"d;;"#
        );
        let open = item(WIFI, "Cafe", &[("ssid", "Cafe")]);
        assert_eq!(open.wifi_qr().unwrap(), "WIFI:T:nopass;S:Cafe;;");
        // An older item's stored type is not read: the password decides.
        let old = item(
            WIFI,
            "",
            &[("ssid", "Old"), ("password", "x"), ("security", "WEP")],
        );
        assert_eq!(old.wifi_qr().unwrap(), "WIFI:T:WPA;S:Old;P:x;;");
        assert_eq!(item(WIFI, "No name", &[]).wifi_qr(), None);
        assert_eq!(item(CARD, "Visa", &[("ssid", "x")]).wifi_qr(), None);
    }

    #[test]
    fn titles_and_search_skip_secrets() {
        let card = item(
            CARD,
            "",
            &[
                ("cardholder", "A Smith"),
                ("number", "4111111111111111"),
                ("cvv", "123"),
            ],
        );
        assert_eq!(
            card.display_title(),
            "Visa •• 1111",
            "only the last four of the number"
        );
        let text = card.search_text();
        assert!(text.contains("a smith") && text.contains("card"));
        assert!(!text.contains("4111") && !text.contains("123"));
        assert_eq!(item(WIFI, "", &[("ssid", "Home")]).display_title(), "Home");
        assert_eq!(
            item(SSH, " ", &[("private_key", "secret")]).display_title(),
            "SSH key"
        );
        assert_eq!(item("bank", "", &[("iban", "x")]).display_title(), "Item");
        assert_eq!(
            item("bank", "Savings", &[("iban", "x")]).search_text(),
            "savings"
        );
    }

    #[test]
    fn every_kind_is_listed_once_with_unique_keys() {
        let names: Vec<&str> = kinds().iter().map(|k| k.kind).collect();
        assert_eq!(names, [CARD, IDENTITY, WIFI, NOTE, SECRET, SSH]);
        for k in kinds() {
            // A group is a kind that is its own group.
            assert_eq!(kind(k.group).map(|g| g.group), Some(k.group), "{}", k.kind);
            let mut keys: Vec<&str> = k.fields.iter().map(|f| f.key).collect();
            keys.sort();
            keys.dedup();
            assert_eq!(keys.len(), k.fields.len(), "{}", k.kind);
        }
    }

    #[test]
    fn a_secret_key_is_titled_and_its_type_is_not_a_row() {
        let k = kind(SECRET).unwrap();
        assert!(k.titled && kind(NOTE).unwrap().titled && !kind(SSH).unwrap().titled);
        assert_eq!(k.types, SECRET_TYPES);
        let keys: Vec<&str> = k.fields.iter().map(|f| f.key).collect();
        assert_eq!(keys, ["public", "secret", "passphrase"]);
        let mut it = Item {
            kind: SECRET.into(),
            title: String::new(),
            fields: [("type".to_owned(), "Private key".to_owned())].into(),
            folder: String::new(),
        };
        assert_eq!(it.display_title(), "Private key");
        it.title = "Ledger".into();
        assert_eq!(it.display_title(), "Ledger");
    }

    #[test]
    fn unknown_kinds_and_fields_survive_a_round_trip() {
        let json =
            r#"{"kind":"bank","title":"Savings","fields":{"iban":"DE00","new":"x"},"later":1}"#;
        let i: Item = serde_json::from_str(json).unwrap();
        assert_eq!(i.kind, "bank");
        assert_eq!(i.field("iban"), "DE00");
        let back: Item = serde_json::from_str(&serde_json::to_string(&i).unwrap()).unwrap();
        assert_eq!(back, i);
        // Only a kind is required.
        assert_eq!(
            serde_json::from_str::<Item>(r#"{"kind":"note"}"#).unwrap(),
            item(NOTE, "", &[])
        );
    }

    #[test]
    fn a_notes_folder_is_kept_and_left_out_when_empty() {
        let mut note = item(NOTE, "Plan", &[]);
        assert!(!serde_json::to_string(&note).unwrap().contains("folder"));
        note.folder = "Taxes/2025".into();
        let json = serde_json::to_string(&note).unwrap();
        assert!(json.contains(r#""folder":"Taxes/2025""#));
        assert_eq!(serde_json::from_str::<Item>(&json).unwrap(), note);
    }

    #[test]
    fn debug_shows_no_value() {
        let mut it = item(
            CARD,
            "Holiday card",
            &[("number", "4111111111111111"), ("cvv", "987")],
        );
        it.folder = "Taxes".into();
        assert_eq!(
            format!("{it:?}"),
            r#"Item { kind: "card", title_len: 12, .. }"#
        );
        let pretty = format!("{it:#?}");
        for shown in ["Holiday", "4111", "987", "number", "Taxes"] {
            assert!(!pretty.contains(shown));
        }
    }

    #[test]
    fn a_wifi_qr_follows_the_format() {
        let read = |text: &str| {
            Item::from_wifi_qr(text)
                .map(|i| (i.field("ssid").to_owned(), i.field("password").to_owned()))
        };
        let net = |ssid: &str, password: &str| Some((ssid.to_owned(), password.to_owned()));
        // An open network, however the type is spaced.
        assert_eq!(read("WIFI:T: nopass ;S:a;P:p;;"), net("a", ""));
        // A password is not lost to an empty or missing type.
        assert_eq!(read("WIFI:T:;S:a;P:p;;"), net("a", "p"));
        assert_eq!(read("WIFI:S:a;P:p;;"), net("a", "p"));
        // The first that is not empty counts.
        assert_eq!(read("WIFI:S:;S:b;S:c;P:;P:p;;"), net("b", "p"));
        assert_eq!(read("WIFI:T:;T:nopass;S:a;P:p;;"), net("a", ""));
        assert_eq!(read("WIFI:S:;;"), None);
        // Quotes around a name that could be read as hex; escaped ones are part of it.
        assert_eq!(read(r#"WIFI:S:"ABCD";P:"12\"34";;"#), net("ABCD", "12\"34"));
        assert_eq!(
            read(r#"WIFI:S:\"foo\;bar\\baz\";;"#),
            net(r#""foo;bar\baz""#, "")
        );
        assert_eq!(read(r#"WIFI:S:"a\";P:";;"#), net("\"a\"", "\""));
        assert_eq!(read(r#"WIFI:S:"";S:"b";;"#), net("b", ""));
        assert_eq!(
            read("WIFI:S:ABCD;P:0123456789;;"),
            net("ABCD", "0123456789")
        );
        // A cut-off code.
        assert_eq!(read(r"WIFI:S:a\"), net(r"a\", ""));
        // WPA3 only, WPA2 and WPA3, WEP, WPA3 with the older ones turned off.
        for t in [
            "SAE",
            "WPA2-WPA3",
            "WPA2/WPA3",
            "WPA3",
            "WEP",
            "wpa",
            "WPA;R:1",
        ] {
            assert_eq!(read(&format!("WIFI:T:{t};S:a;P:p;H:true;;")), net("a", "p"));
        }
    }

    #[test]
    fn every_name_and_password_survives_its_qr() {
        const CHARS: &[char] = &[
            '\\', ';', ',', ':', '"', '\\', ';', '"', ' ', 'A', 'b', '0', 'S', 'P', '\n', '\t',
            '\0', 'é', '\u{301}', '\u{a0}', '\u{202e}', '中', '😀', '%', '\'',
        ];
        let mut seed = 1u64;
        let mut below = |n: usize| {
            seed = seed
                .wrapping_mul(6364136223846793005)
                .wrapping_add(1442695040888963407);
            (seed >> 33) as usize % n
        };
        let mut text = |min: usize| -> String {
            (0..min + below(9))
                .map(|_| CHARS[below(CHARS.len())])
                .collect()
        };
        for _ in 0..20_000 {
            let (ssid, password) = (text(1), text(0));
            let qr = item(WIFI, "", &[("ssid", &ssid), ("password", &password)])
                .wifi_qr()
                .unwrap();
            let back = Item::from_wifi_qr(&qr).unwrap();
            assert!(back.title == ssid && back.field("ssid") == ssid);
            assert!(back.field("password") == password);
            assert_eq!(back.fields.contains_key("password"), !password.is_empty());
        }
    }

    #[test]
    fn a_title_never_shows_a_whole_number() {
        for (number, name) in [
            ("4242", "ANZ"),
            ("4242 424", "ANZ"),
            ("4242 4242", "ANZ Visa •• 4242"),
            (" 4-1-1-1 1111 1111 4242 ", "ANZ Visa •• 4242"),
            ("•••• 4242", "ANZ"),
            ("on the back", "ANZ"),
            ("٤٢٤٢ ٤٢٤٢ ٤٢٤٢ ٤٢٤٢", "ANZ"),
        ] {
            let card = item(CARD, "", &[("issuer", "ANZ"), ("number", number)]);
            assert_eq!(card.display_title(), name);
        }
        let only = item(CARD, "", &[("number", "4242")]);
        assert_eq!(only.display_title(), "Card");
    }

    #[test]
    fn a_key_is_never_its_own_name() {
        let ssh = |public: &str| item(SSH, "", &[("public_key", public)]).display_title();
        // A private key pasted into the wrong field.
        let private =
            "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNz\n-----END OPENSSH PRIVATE KEY-----";
        assert_eq!(ssh(private), "SSH key");
        assert_eq!(ssh("---- BEGIN SSH2 PUBLIC KEY ---- AAAA"), "SSH key");
        assert_eq!(ssh("AAAAC3NzaC1lZDI1NTE5"), "SSH key");
        // Several keys, or one broken over lines: the first line names it.
        assert_eq!(ssh("\nssh-rsa AAAA me@a\nssh-rsa BBBB me@b"), "me@a");
        assert_eq!(ssh("ssh-ed25519 AAAA\nBBBB"), "ed25519 key");
        // A security key's and a certificate's type.
        for (kind, name) in [
            ("sk-ssh-ed25519@openssh.com", "ed25519 key"),
            ("sk-ecdsa-sha2-nistp256@openssh.com", "ecdsa key"),
            ("ecdsa-sha2-nistp256", "ecdsa key"),
            ("ssh-rsa-cert-v01@openssh.com", "rsa key"),
            ("ssh-", "SSH key"),
        ] {
            assert_eq!(ssh(&format!("{kind} AAAA")), name);
        }
        // A secret key of no known type: not its public key, which may be long.
        let secret = item(SECRET, "", &[("public", "0xAB\nCD"), ("secret", "s")]);
        assert_eq!(secret.display_title(), "Secret key");
    }

    #[test]
    fn a_row_is_found_by_the_name_it_shows() {
        let number = ("number", "4111 1111 1111 4242");
        let card = item(CARD, "", &[("issuer", "ANZ"), number]);
        assert_eq!(card.display_title(), "ANZ Visa •• 4242");
        assert_eq!(card.search_text(), "card\nanz\nvisa");
        let picked = item(CARD, "", &[("network", "Amex"), number]);
        assert_eq!(picked.search_text(), "card\namex");
        let key = item(SECRET, "", &[("type", "API key"), ("secret", "s3cr3t")]);
        assert_eq!(key.search_text(), "secret key\napi key");
    }

    #[test]
    fn a_photo_label_names_the_id() {
        let mut id = Item {
            kind: IDENTITY.into(),
            title: "Licence".into(),
            fields: BTreeMap::new(),
            folder: String::new(),
        };
        id.fields
            .insert("document".into(), "Driver's licence".into());
        id.fields.insert("name".into(), "Sam Lee".into());
        id.fields.insert("issuer".into(), "NT, AUS".into());
        assert_eq!(id.id_name(), "Sam Driver's licence NT");
        assert_eq!(id.photo_label(), "Sam Driver's licence NT photo");
        id.fields.clear();
        assert_eq!(id.photo_label(), "Licence photo");
        let card = Item {
            kind: CARD.into(),
            title: "Travel card".into(),
            fields: BTreeMap::new(),
            folder: String::new(),
        };
        assert_eq!(card.photo_label(), "Travel card photo");
    }
}
