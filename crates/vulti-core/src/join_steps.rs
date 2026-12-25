//! The steps of a run that pairs the vault's devices (setup, Add device, Export
//! emergency key, Rename vault), as the joining screens list them
//! (docs/APP-UI.md "Joining"), and the names devices send each other in it. The
//! apps have the words.

use crate::sites::trim;
use std::collections::{BTreeMap, BTreeSet};

/// A name another device sent is cut after so many characters, so that it
/// cannot flood a screen.
const LONGEST_NAME: usize = 64;

/// A device's name as it was received, without the spaces at its ends; none
/// when nothing is left. It is cut by character (code point), never within one.
pub fn device_name(sent: &str) -> Option<&str> {
    let name = trim(sent);
    let end = name.char_indices().nth(LONGEST_NAME);
    let name = &name[..end.map_or(name.len(), |(i, _)| i)];
    (!name.is_empty()).then_some(name)
}

/// The `"names"` of a message, by device: `{"1": "Mac", ...}`. Only the ids 1
/// to 3, written so; each name cleaned ([`device_name`]).
pub fn device_names<'a>(
    names: impl IntoIterator<Item = (&'a str, &'a str)>,
) -> BTreeMap<u8, &'a str> {
    let id = |s: &str| match s {
        "1" => Some(1),
        "2" => Some(2),
        "3" => Some(3),
        _ => None,
    };
    let named = |(k, name)| Some((id(k)?, device_name(name)?));
    names.into_iter().filter_map(named).collect()
}

/// Who has joined a run so far.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Run {
    /// The devices that have joined.
    pub joined: BTreeSet<u8>,
    /// Devices named before they join: the vault's own, in a run that needs
    /// all of them. Never in Add device, whose lost device is not named.
    pub known: BTreeSet<u8>,
    /// Add device: the new device.
    pub newcomer: Option<u8>,
    /// Its key pieces are handed out.
    pub complete: bool,
    /// The devices taking part, in order; when empty, 1 to `devices`.
    pub members: Vec<u8>,
    pub devices: u8,
    /// How the vault's records are coming in at the new device: so many parts
    /// of so many.
    pub received: Option<(u32, u32)>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum State {
    Done,
    /// The step under way: the first that is not done.
    Now,
    Next,
}

/// What a step is called.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Title {
    /// By the device's name.
    Name,
    /// "New device".
    New,
    /// By its place: 0 for "First device", 1 and 2 for the next ones.
    Place(u8),
}

/// The line under it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Detail {
    Joined,
    /// The new device, done.
    Added,
    Waiting,
    /// The vault is coming in: so many parts of so many.
    Receiving(u32, u32),
    /// Joined, its key pieces not handed out yet.
    KeyPieces,
    /// Not its turn yet.
    Nothing,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Step {
    pub device: u8,
    pub state: State,
    pub title: Title,
    pub detail: Detail,
}

impl Run {
    /// One step for each device, a new device last. A device is done once it
    /// has joined, the new one once its key pieces are handed out.
    pub fn steps(&self) -> Vec<Step> {
        let all: Vec<u8> = (1..=self.devices).collect();
        let members = if self.members.is_empty() {
            &all
        } else {
            &self.members
        };
        let others = members.iter().filter(|id| Some(**id) != self.newcomer);
        let mut under_way = false;
        others
            .chain(&self.newcomer)
            .enumerate()
            .map(|(place, &device)| {
                let new = Some(device) == self.newcomer;
                let joined = self.joined.contains(&device);
                let state = match (joined && (!new || self.complete), under_way) {
                    (true, _) => State::Done,
                    (false, false) => State::Now,
                    (false, true) => State::Next,
                };
                under_way |= state != State::Done;
                Step {
                    device,
                    state,
                    title: if joined || self.known.contains(&device) {
                        Title::Name
                    } else if new {
                        Title::New
                    } else {
                        Title::Place(place.min(2) as u8)
                    },
                    detail: match (state, self.received) {
                        (State::Done, _) if new => Detail::Added,
                        (State::Done, _) => Detail::Joined,
                        (State::Next, _) => Detail::Nothing,
                        (State::Now, _) if !joined => Detail::Waiting,
                        (State::Now, Some((got, of))) if new => Detail::Receiving(got, of),
                        (State::Now, _) => Detail::KeyPieces,
                    },
                }
            })
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(joined: &[u8], devices: u8) -> Run {
        Run {
            joined: joined.iter().copied().collect(),
            devices,
            ..Run::default()
        }
    }

    fn step(device: u8, state: State, title: Title, detail: Detail) -> Step {
        Step {
            device,
            state,
            title,
            detail,
        }
    }

    #[test]
    fn setup_goes_device_by_device() {
        assert_eq!(
            run(&[1], 3).steps(),
            [
                step(1, State::Done, Title::Name, Detail::Joined),
                step(2, State::Now, Title::Place(1), Detail::Waiting),
                step(3, State::Next, Title::Place(2), Detail::Nothing),
            ]
        );
        assert_eq!(run(&[1], 2).steps().len(), 2);
        assert!(run(&[1, 2, 3], 3)
            .steps()
            .iter()
            .all(|s| s.state == State::Done));
        assert!(run(&[], 0).steps().is_empty());
    }

    #[test]
    fn a_new_device_is_last_and_done_when_it_has_its_key_pieces() {
        let mut add = run(&[1, 3], 3);
        add.newcomer = Some(2);
        let last = |r: &Run| r.steps()[2];
        assert_eq!(last(&add), step(2, State::Now, Title::New, Detail::Waiting));
        add.joined.insert(2);
        assert_eq!(
            last(&add),
            step(2, State::Now, Title::Name, Detail::KeyPieces)
        );
        add.received = Some((2, 5));
        assert_eq!(last(&add).detail, Detail::Receiving(2, 5));
        add.complete = true;
        assert_eq!(last(&add), step(2, State::Done, Title::Name, Detail::Added));
    }

    #[test]
    fn a_run_of_all_devices_names_those_it_waits_for() {
        let mut all = run(&[3], 2);
        all.members = vec![1, 3];
        all.known = [1, 3].into();
        assert_eq!(
            all.steps(),
            [
                step(1, State::Now, Title::Name, Detail::Waiting),
                step(3, State::Done, Title::Name, Detail::Joined),
            ]
        );
    }

    #[test]
    fn names_are_cleaned_and_only_the_vaults_ids_count() {
        assert_eq!(device_name(" Mac \n"), Some("Mac"));
        assert_eq!(device_name(" \u{200B}\t"), None);
        let phones = "📱".repeat(70);
        assert_eq!(device_name(&phones).map(|n| n.chars().count()), Some(64));
        let sent = [
            ("1", " Mac "),
            ("2", " "),
            ("3", "Pixel"),
            ("4", "x"),
            ("+1", "y"),
            ("01", "z"),
            ("", "w"),
        ];
        assert_eq!(device_names(sent), [(1, "Mac"), (3, "Pixel")].into());
    }
}
