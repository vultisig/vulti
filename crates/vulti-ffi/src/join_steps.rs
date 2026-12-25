//! The steps of a joining run and the names in it (`vulti_core::join_steps`).

use std::collections::HashMap;
use vulti_core::join_steps::{self as join, Detail, State, Title};

/// A device's name as another device sent it, trimmed and cut to 64
/// characters; none when nothing is left.
#[uniffi::export]
pub fn device_name(sent: String) -> Option<String> {
    join::device_name(&sent).map(str::to_owned)
}

/// The `"names"` of a message by device id, 1 to 3, each as `device_name`;
/// anything else is dropped.
#[uniffi::export]
pub fn device_names(sent: HashMap<String, String>) -> HashMap<u8, String> {
    let sent = sent.iter().map(|(k, v)| (k.as_str(), v.as_str()));
    let names = join::device_names(sent).into_iter();
    names.map(|(id, name)| (id, name.to_owned())).collect()
}

/// Who has joined a run so far.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct JoinRun {
    pub joined: Vec<u8>,
    /// Devices that have a name before they join.
    pub known: Vec<u8>,
    /// Add device: the new device.
    pub newcomer: Option<u8>,
    /// The new device has its key pieces.
    pub complete: bool,
    /// The devices taking part, in order; when empty, 1 to `devices`.
    pub members: Vec<u8>,
    pub devices: u8,
    /// The new device: the parts of the vault it has, and how many there are.
    pub received: Option<JoinParts>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct JoinParts {
    pub got: u32,
    pub of: u32,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum JoinState {
    Done,
    /// The step under way: the first that is not done.
    Now,
    Next,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum JoinTitle {
    /// The device's name.
    Name,
    /// "New device".
    New,
    /// "First device", "Second device" or "Third device": 0, 1 or 2.
    Place { place: u8 },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum JoinDetail {
    Joined,
    Added,
    Waiting,
    /// "Receiving the vault, part 2 of 5".
    Receiving {
        got: u32,
        of: u32,
    },
    KeyPieces,
    Nothing,
}

/// One step: a device. The apps have the words.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct JoinStep {
    pub device: u8,
    pub state: JoinState,
    pub title: JoinTitle,
    pub detail: JoinDetail,
}

/// The run as steps, one for each device, a new device last.
#[uniffi::export]
pub fn join_steps(run: JoinRun) -> Vec<JoinStep> {
    let run = join::Run {
        joined: run.joined.into_iter().collect(),
        known: run.known.into_iter().collect(),
        newcomer: run.newcomer,
        complete: run.complete,
        members: run.members,
        devices: run.devices,
        received: run.received.map(|p| (p.got, p.of)),
    };
    let step = |s: join::Step| JoinStep {
        device: s.device,
        state: match s.state {
            State::Done => JoinState::Done,
            State::Now => JoinState::Now,
            State::Next => JoinState::Next,
        },
        title: match s.title {
            Title::Name => JoinTitle::Name,
            Title::New => JoinTitle::New,
            Title::Place(place) => JoinTitle::Place { place },
        },
        detail: match s.detail {
            Detail::Joined => JoinDetail::Joined,
            Detail::Added => JoinDetail::Added,
            Detail::Waiting => JoinDetail::Waiting,
            Detail::Receiving(got, of) => JoinDetail::Receiving { got, of },
            Detail::KeyPieces => JoinDetail::KeyPieces,
            Detail::Nothing => JoinDetail::Nothing,
        },
    };
    run.steps().into_iter().map(step).collect()
}
