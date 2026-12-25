//! What a payment card's front says (`vulti_core::card_scan`). The number does
//! not come back: only where it is in the lines the app sent.

use crate::password_import::Wiped;
use vulti_core::card_scan;
use zeroize::Zeroizing;

/// What was read off the front of a card.
#[derive(uniffi::Record)]
pub struct CardFront {
    pub cardholder: Option<String>,
    pub number: Option<CardNumberPlace>,
    /// MM/YY.
    pub expiry: Option<String>,
}

/// Where the number is among the digits (0 to 9) of all the lines, one after
/// the other: after `skip` of them, `count` long.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct CardNumberPlace {
    pub skip: u32,
    pub count: u32,
}

/// The cardholder, the number and the expiry in the lines of text read off the
/// front of a card. Never the CVV.
#[uniffi::export]
pub fn read_card_front(lines: Wiped<Vec<String>>) -> CardFront {
    let found = card_scan::read(&Zeroizing::new(lines.0));
    CardFront {
        cardholder: found.cardholder,
        number: found.number.map(|(skip, count)| CardNumberPlace {
            skip: skip as u32,
            count: count as u32,
        }),
        expiry: found.expiry,
    }
}
