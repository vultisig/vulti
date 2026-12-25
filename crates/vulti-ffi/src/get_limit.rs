//! The limit on locked lookups (`vulti_core::get_limit`). The app keeps the
//! state, as it always has, and gives the time.

use vulti_core::get_limit::Limit;

/// What is left of the two allowances. `at` and `logged` are seconds since the
/// device started, counting sleep.
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct GetLimit {
    pub misses: f64,
    pub finds: f64,
    pub at: f64,
    /// When a refusal was last put in the activity box.
    pub logged: Option<f64>,
}

impl From<GetLimit> for Limit {
    fn from(s: GetLimit) -> Self {
        Self {
            misses: s.misses,
            finds: s.finds,
            at: s.at,
            logged: s.logged,
        }
    }
}

impl From<Limit> for GetLimit {
    fn from(s: Limit) -> Self {
        Self {
            misses: s.misses,
            finds: s.finds,
            at: s.at,
            logged: s.logged,
        }
    }
}

/// Whether a lookup may run now.
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct GetTurn {
    /// To be kept, whatever the answer: so a restart cannot be used to refill.
    pub state: GetLimit,
    /// Seconds until it may; 0 for now.
    pub wait: u32,
}

/// Asked before the user check. `stored`: what was kept, or none.
#[uniffi::export]
pub fn get_turn(stored: Option<GetLimit>, now: f64) -> GetTurn {
    let state = Limit::at(stored.map(Into::into), now);
    GetTurn {
        state: state.into(),
        wait: state.wait(),
    }
}

/// The state to keep after a lookup that found something, or nothing.
#[uniffi::export]
pub fn get_used(stored: Option<GetLimit>, now: f64, found: bool) -> GetLimit {
    Limit::at(stored.map(Into::into), now).used(found).into()
}

/// After a refusal: the state to keep if it goes in the activity box, or none
/// if one did in the last 10 minutes.
#[uniffi::export]
pub fn get_refused(stored: Option<GetLimit>, now: f64) -> Option<GetLimit> {
    let state = Limit::at(stored.map(Into::into), now);
    state.refused().map(Into::into)
}
