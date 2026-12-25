//! The limit on locked lookups (Get on the home screen, AutoFill, the
//! browser; docs/APP-UI.md "Get"): someone who can pass the device check on one
//! device must not be able to try site after site against the quick store.
//!
//! Two allowances, each refilled by time: [`MISSES`] for lookups that find
//! nothing, [`FINDS`] for those that find a login. A lookup runs only while
//! both have one left. Nothing resets them: not a find, and not an unlock (one
//! that did would tell a right vault name from a wrong one).
//!
//! The apps keep the state and give the time: a clock that runs on in sleep
//! and starts again at a restart, so changing the date does nothing.

/// How many lookups an allowance holds, and the seconds until it gets one more.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Allowance {
    pub most: f64,
    pub every: f64,
}

pub const MISSES: Allowance = Allowance {
    most: 5.0,
    every: 600.0,
};
pub const FINDS: Allowance = Allowance {
    most: 30.0,
    every: 120.0,
};
/// Refusals go in the activity box at most this often, so tapping Get over and
/// over cannot push the older events out of it.
const LOG_EVERY: f64 = 600.0;

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Limit {
    /// How many of each are left.
    pub misses: f64,
    pub finds: f64,
    /// When they were last brought up to date, in seconds since the start.
    pub at: f64,
    /// When a refusal was last put in the activity box.
    pub logged: Option<f64>,
}

impl Allowance {
    fn after(self, left: f64, seconds: f64) -> f64 {
        (left + seconds / self.every).min(self.most)
    }

    fn wait(self, left: f64) -> f64 {
        if left >= 1.0 {
            0.0
        } else {
            (1.0 - left) * self.every
        }
    }
}

impl Limit {
    /// The allowances as of `now`. A clock that went back is a restart: nothing
    /// is refilled for the time before it. With nothing stored, or what is no
    /// number, they are full.
    pub fn at(stored: Option<Self>, now: f64) -> Self {
        let readable = |s: &Self| [s.misses, s.finds, s.at].iter().all(|n| n.is_finite());
        let Some(mut s) = stored.filter(readable) else {
            return Self {
                misses: MISSES.most,
                finds: FINDS.most,
                at: now,
                logged: None,
            };
        };
        if now >= s.at {
            s.misses = MISSES.after(s.misses, now - s.at);
            s.finds = FINDS.after(s.finds, now - s.at);
        }
        s.at = now;
        s
    }

    /// Seconds until a lookup may run, 0 for now. Asked before the user check.
    pub fn wait(&self) -> u32 {
        let wait = MISSES.wait(self.misses).max(FINDS.wait(self.finds));
        wait.ceil() as u32 // no more than fits
    }

    /// After a lookup that found something, or nothing.
    pub fn used(mut self, found: bool) -> Self {
        let left = if found {
            &mut self.finds
        } else {
            &mut self.misses
        };
        *left = (*left - 1.0).max(0.0);
        self
    }

    /// After a refusal: the state with it noted, if it goes in the activity
    /// box.
    pub fn refused(mut self) -> Option<Self> {
        let lately = |last: f64| self.at >= last && self.at - last < LOG_EVERY;
        if self.logged.is_some_and(lately) {
            return None;
        }
        self.logged = Some(self.at);
        Some(self)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn five_misses_then_one_every_ten_minutes() {
        let mut s = Limit::at(None, 100.0);
        for _ in 0..5 {
            assert_eq!(s.wait(), 0);
            s = s.used(false);
        }
        assert_eq!(s.wait(), 600);
        let later = |s, t| Limit::at(Some(s), t);
        assert_eq!(later(s, 400.0).wait(), 300);
        assert_eq!(later(s, 699.5).wait(), 1);
        assert_eq!(later(s, 700.0).wait(), 0);
        assert_eq!(later(later(s, 700.0).used(false), 700.0).wait(), 600);
        assert_eq!(later(s, 1e9).misses, 5.0, "never more than it holds");
    }

    #[test]
    fn finds_have_their_own_allowance() {
        let mut s = Limit::at(None, 0.0);
        for _ in 0..30 {
            assert_eq!(s.wait(), 0);
            s = s.used(true);
        }
        assert_eq!((s.wait(), s.misses), (120, 5.0));
    }

    #[test]
    fn a_restart_refills_nothing() {
        let mut s = Limit::at(None, 5000.0);
        for _ in 0..5 {
            s = s.used(false);
        }
        let s = Limit::at(Some(s), 3.0);
        assert_eq!((s.wait(), s.at), (600, 3.0));
        assert_eq!(Limit::at(Some(s), 303.0).wait(), 300);
    }

    #[test]
    fn what_is_no_number_does_not_lift_the_limit_for_good() {
        let odd = |misses, at| Limit {
            misses,
            finds: 30.0,
            at,
            logged: None,
        };
        for s in [
            odd(f64::NAN, 0.0),
            odd(0.0, f64::NAN),
            odd(0.0, f64::INFINITY),
        ] {
            let s = Limit::at(Some(s), 9.0);
            assert_eq!((s.misses, s.at), (5.0, 9.0));
            let spent = (0..5).fold(s, |s, _| s.used(false));
            assert_eq!(spent.wait(), 600);
        }
        assert_eq!(Limit::at(Some(odd(-1e300, 0.0)), 9.0).wait(), u32::MAX);
    }

    #[test]
    fn refusals_are_noted_once_in_ten_minutes() {
        let s = Limit::at(None, 1000.0).refused().unwrap();
        assert!(Limit::at(Some(s), 1599.0).refused().is_none());
        assert!(Limit::at(Some(s), 1600.0).refused().is_some());
        assert!(
            Limit::at(Some(s), 5.0).refused().is_some(),
            "after a restart"
        );
    }
}
