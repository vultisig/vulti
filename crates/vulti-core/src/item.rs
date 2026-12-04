//! Typed items: payment cards, IDs, Wi-Fi networks, secure notes and SSH
//! keys, carried on an ordinary entry as [`crate::vault::Entry::item`].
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
//! the entry's notes. Items are full tier only: they never reach the quick
//! store, cannot be saved by a locked device and are never shared with
//! members (see `SPEC.md` 6.16).

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

pub const CARD: &str = "card";
pub const IDENTITY: &str = "identity";
pub const WIFI: &str = "wifi";
pub const NOTE: &str = "note";
pub const SSH: &str = "ssh";

/// What an item entry carries.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Item {
    /// One of [`CARD`], [`IDENTITY`], [`WIFI`], [`NOTE`], [`SSH`]; any other
    /// value is an item of a kind this version does not know, shown by its
    /// title and notes only.
    pub kind: String,
    /// What the user calls it ("Visa", "Passport", "Home"). May be empty;
    /// see [`Item::display_title`].
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub title: String,
    /// The kind's fields by key (see [`kinds`]). Empty fields may be left
    /// out. Unknown keys are kept.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub fields: BTreeMap<String, String>,
    /// The folder a note sits in on the Files side, as a file's
    /// ([`crate::blob::FileRef::folder`]): names joined by "/", empty for the
    /// top level. Only arranges the explorer. Absent on older records.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub folder: String,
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
}

const fn field(key: &'static str, label: &'static str, hint: &'static str) -> Field {
    Field {
        key,
        label,
        secret: false,
        multiline: false,
        hint,
        choices: &[],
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
    }
}

/// Wi-Fi security values, as stored. `None` is an open network.
const WIFI_SECURITY: &[&str] = &["WPA", "WEP", "None"];

const KINDS: &[Kind] = &[
    Kind {
        kind: CARD,
        name: "Card",
        plural: "Cards",
        fields: &[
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
        fields: &[
            field("document", "Kind", "Passport, driver's licence…"),
            field("name", "Name", "Full name"),
            field("number", "Number", "Document number"),
            field("issuer", "Issuer or country", ""),
            field("issued", "Issued", "YYYY-MM-DD"),
            field("expires", "Expires", "YYYY-MM-DD"),
        ],
    },
    Kind {
        kind: WIFI,
        name: "Wi-Fi",
        plural: "Wi-Fi",
        fields: &[
            field("ssid", "Network name", "SSID"),
            secret("password", "Password", ""),
            Field {
                key: "security",
                label: "Security",
                secret: false,
                multiline: false,
                hint: "",
                choices: WIFI_SECURITY,
            },
        ],
    },
    Kind {
        kind: NOTE,
        name: "Secure note",
        plural: "Notes",
        fields: &[],
    },
    Kind {
        kind: SSH,
        name: "SSH key",
        plural: "SSH keys",
        fields: &[
            Field {
                key: "private_key",
                label: "Private key",
                secret: true,
                multiline: true,
                hint: "-----BEGIN OPENSSH PRIVATE KEY-----",
                choices: &[],
            },
            Field {
                key: "public_key",
                label: "Public key",
                secret: false,
                multiline: true,
                hint: "ssh-ed25519 AAAA…",
                choices: &[],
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

impl Item {
    pub fn field(&self, key: &str) -> &str {
        self.fields.get(key).map(String::as_str).unwrap_or("")
    }

    /// What a row is called: the title; without one the first non-secret
    /// field that has a value (a Wi-Fi network's name, an ID's kind); then
    /// the kind's name.
    pub fn display_title(&self) -> String {
        let title = self.title.trim();
        if !title.is_empty() {
            return title.to_owned();
        }
        let known = kind(&self.kind);
        known
            .and_then(|k| {
                k.fields
                    .iter()
                    .filter(|f| !f.secret)
                    .map(|f| self.field(f.key).trim())
                    .find(|v| !v.is_empty())
            })
            .map(str::to_owned)
            .unwrap_or_else(|| known.map_or("Item", |k| k.name).to_owned())
    }

    /// What search looks in, lowercased: the title, the kind's name and
    /// every non-secret field. Secrets (a card number, a key) are never
    /// searched. Unknown fields are not searched either, since this version
    /// cannot tell whether they are secret.
    pub fn search_text(&self) -> String {
        let mut parts = vec![self.title.clone()];
        if let Some(k) = kind(&self.kind) {
            parts.push(k.name.to_owned());
            parts.extend(
                k.fields
                    .iter()
                    .filter(|f| !f.secret)
                    .map(|f| self.field(f.key).to_owned()),
            );
        }
        parts.retain(|p| !p.trim().is_empty());
        parts.join("\n").to_lowercase()
    }

    /// For a Wi-Fi item: the text of a join-network QR code,
    /// `WIFI:T:<WPA|WEP|nopass>;S:<ssid>;P:<password>;;`, with `\ ; , : "`
    /// escaped. `None` for another kind or a network without a name.
    pub fn wifi_qr(&self) -> Option<String> {
        if self.kind != WIFI || self.field("ssid").is_empty() {
            return None;
        }
        let security = match self.field("security") {
            "WEP" => "WEP",
            "None" => "nopass",
            _ => "WPA",
        };
        let mut out = format!("WIFI:T:{security};S:{};", escape(self.field("ssid")));
        if security != "nopass" {
            out.push_str(&format!("P:{};", escape(self.field("password"))));
        }
        out.push(';');
        Some(out)
    }
}

impl Item {
    /// A Wi-Fi item from a join-network QR code's text (`WIFI:T:WPA;S:<ssid>;
    /// P:<password>;H:true;;`, fields in any order, `\` escapes, `T` any case;
    /// what a router's sticker, Android's and iOS's "Share Wi-Fi" show).
    /// Titled by the network name; `T:SAE` / WPA2 / WPA3 are kept as WPA,
    /// `nopass` or no `T` and no `P` as None. `None` for other text or no
    /// network name.
    pub fn from_wifi_qr(text: &str) -> Option<Item> {
        let body = text.trim();
        let body = body
            .get(..5)
            .filter(|p| p.eq_ignore_ascii_case("WIFI:"))
            .map(|_| &body[5..])?;
        let mut parts: BTreeMap<String, String> = BTreeMap::new();
        let (mut key, mut value, mut in_value, mut chars) =
            (String::new(), String::new(), false, body.chars());
        while let Some(c) = chars.next() {
            match c {
                '\\' if in_value => {
                    if let Some(n) = chars.next() {
                        value.push(n);
                    }
                }
                ':' if !in_value => in_value = true,
                ';' => {
                    if in_value && !key.is_empty() {
                        parts
                            .entry(key.trim().to_ascii_uppercase())
                            .or_insert(std::mem::take(&mut value));
                    }
                    key.clear();
                    value.clear();
                    in_value = false;
                }
                c if in_value => value.push(c),
                c => key.push(c),
            }
        }
        if in_value && !key.is_empty() {
            parts
                .entry(key.trim().to_ascii_uppercase())
                .or_insert(value);
        }
        let ssid = parts.get("S").filter(|s| !s.is_empty())?.clone();
        let password = parts.get("P").cloned().unwrap_or_default();
        let security = match parts.get("T").map(|t| t.to_ascii_uppercase()) {
            Some(t) if t == "WEP" => "WEP",
            Some(t) if t == "NOPASS" || t.is_empty() => "None",
            None if password.is_empty() => "None",
            _ => "WPA",
        };
        let mut fields = BTreeMap::new();
        fields.insert("ssid".to_owned(), ssid.clone());
        if security != "None" && !password.is_empty() {
            fields.insert("password".to_owned(), password);
        }
        fields.insert("security".to_owned(), security.to_owned());
        Some(Item {
            kind: WIFI.to_owned(),
            title: ssid,
            fields,
            folder: String::new(),
        })
    }
}

fn escape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars() {
        if matches!(c, '\\' | ';' | ',' | ':' | '"') {
            out.push('\\');
        }
        out.push(c);
    }
    out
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
    fn a_wifi_qr_reads_back_into_an_item() {
        let home = item(
            WIFI,
            "Home;5G",
            &[
                ("ssid", "Home;5G"),
                ("password", r#"a:b\c,"d"#),
                ("security", "WPA"),
            ],
        );
        let back = Item::from_wifi_qr(&home.wifi_qr().unwrap()).unwrap();
        assert_eq!(back, home);
        let open = Item::from_wifi_qr("WIFI:S:Cafe;T:nopass;;").unwrap();
        assert_eq!(open.field("security"), "None");
        assert_eq!(open.field("password"), "");
        assert_eq!(open.title, "Cafe");
        // Android's and iOS's share codes: any order, lower case, WPA3 and hidden.
        let shared = Item::from_wifi_qr("wifi:P:pw123;S:Office;T:SAE;H:true;;").unwrap();
        assert_eq!(
            (
                shared.field("ssid"),
                shared.field("password"),
                shared.field("security")
            ),
            ("Office", "pw123", "WPA")
        );
        let wep = Item::from_wifi_qr("WIFI:T:wep;S:Old;P:x;;").unwrap();
        assert_eq!(wep.field("security"), "WEP");
        assert!(Item::from_wifi_qr("WIFI:T:WPA;P:x;;").is_none());
        assert!(Item::from_wifi_qr("https://example.com").is_none());
        assert!(Item::from_wifi_qr("").is_none());
    }

    #[test]
    fn wifi_qr_escapes_and_knows_open_networks() {
        let home = item(
            WIFI,
            "",
            &[
                ("ssid", "Home;5G"),
                ("password", "a:b\\c,\"d"),
                ("security", "WPA"),
            ],
        );
        assert_eq!(
            home.wifi_qr().unwrap(),
            r#"WIFI:T:WPA;S:Home\;5G;P:a\:b\\c\,\"d;;"#
        );
        let open = item(WIFI, "Cafe", &[("ssid", "Cafe"), ("security", "None")]);
        assert_eq!(open.wifi_qr().unwrap(), "WIFI:T:nopass;S:Cafe;;");
        let wep = item(
            WIFI,
            "",
            &[("ssid", "Old"), ("password", "x"), ("security", "WEP")],
        );
        assert_eq!(wep.wifi_qr().unwrap(), "WIFI:T:WEP;S:Old;P:x;;");
        // No security set: WPA, the common case.
        assert!(item(WIFI, "", &[("ssid", "N"), ("password", "p")])
            .wifi_qr()
            .unwrap()
            .starts_with("WIFI:T:WPA;"));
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
        assert_eq!(card.display_title(), "A Smith");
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
        assert_eq!(names, [CARD, IDENTITY, WIFI, NOTE, SSH]);
        for k in kinds() {
            let mut keys: Vec<&str> = k.fields.iter().map(|f| f.key).collect();
            keys.sort();
            keys.dedup();
            assert_eq!(keys.len(), k.fields.len(), "{}", k.kind);
        }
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
}
