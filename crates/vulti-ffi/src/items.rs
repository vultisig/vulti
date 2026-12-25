//! What an item is called and saved as (`vulti_core::item`). A field's value
//! never comes back from here: it stays with the app.

use crate::password_import::Wiped;
use crate::Item;
use vulti_core::item;
use zeroize::Zeroizing;

/// What an item's row is called.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ItemName {
    pub text: String,
    /// `text` is a word of the core (a kind's name, a secret key's type), to
    /// be shown in the app's language; else it is the user's own.
    pub word: bool,
}

/// What an item's row is called: `item_title`, and whether to translate it.
#[uniffi::export]
pub fn item_name(item: Wiped<Item>) -> ItemName {
    let (text, word) = item::Item::from(item.0).called();
    ItemName { text, word }
}

/// The last four digits of a card's number, to tell it by; empty for a number
/// under eight digits, where four would be most of it.
#[uniffi::export]
pub fn card_last_four(number: String) -> String {
    // A text argument is the buffer it came in: wiping it leaves no copy.
    item::last_four(&Zeroizing::new(number))
}

/// What an item is saved with, but for its fields' values.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ItemDraft {
    /// Without spaces at its ends.
    pub title: String,
    /// Where a note goes on the Files side; empty for every other kind.
    pub folder: String,
    /// Which of `keys`, by their place, stay as they are: the fields this
    /// version does not know.
    pub kept: Vec<u32>,
}

/// An item of `kind` as its form saves it. `keys`: the fields the edited item
/// has, none for a new one. The form's own fields replace the rest, and an
/// empty one is left out.
#[uniffi::export]
pub fn item_draft(kind: String, title: String, folder: String, keys: Vec<String>) -> ItemDraft {
    let f = item::form(&kind, &title, &folder, keys.iter().map(String::as_str));
    ItemDraft {
        title: f.title,
        folder: f.folder,
        kept: f.kept.into_iter().map(|i| i as u32).collect(),
    }
}
