//! The list of members a locked device keeps, so that it lets them in while
//! locked (docs/APP-PROTOCOL.md "A member, while locked"). It comes from
//! whichever unlocked device it met, and one of those may not have heard yet
//! of a member added or removed on another. So each member has the time it
//! last changed, and each removed one the time it was removed, as in the
//! sharing record, and two lists join into one: whichever comes last.

use std::collections::BTreeMap;

use super::{SharedNote, SharedState};

/// The most members one list has.
const MAX_MEMBERS: usize = 64;
/// The most removed ones a list has: the latest.
const MAX_GONE: usize = 256;

/// One member as a locked device keeps it: public keys only, never a name.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ListedMember {
    pub id: String,
    pub identity: Vec<u8>,
    pub key: Vec<u8>,
    pub bot: bool,
    /// When it was added, or its key last changed. 0: the list did not say.
    pub at: u64,
}

/// A member the owner removed, and when.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct GoneMember {
    pub id: String,
    pub at: u64,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct MemberList {
    pub members: Vec<ListedMember>,
    /// Empty from a version that does not send it.
    pub gone: Vec<GoneMember>,
    /// The list came with its times. False: from 26.9 or earlier.
    pub dated: bool,
}

/// The phone members of the unlocked vault, for `join_member_lists`.
#[uniffi::export]
pub fn member_list(state: SharedState) -> MemberList {
    let note = SharedNote::read(&state.base).unwrap_or_default();
    let members = state
        .members
        .iter()
        .filter(|m| m.kind == "phone")
        .map(|m| ListedMember {
            id: m.id.clone(),
            identity: m.identity.clone(),
            key: m.key.clone(),
            bot: m.agent,
            at: note
                .members
                .iter()
                .find(|n| n.id == m.id)
                .map_or(0, |n| n.at),
        })
        .collect();
    bounded(members, note.gone)
}

/// What a locked device keeps, having `kept`, when it hears `heard`: every
/// member either has, by its later version, without those removed since.
/// `heard` may be the older of the two. One without times
/// (`MemberList.dated`) takes the place of `kept`, but brings back nobody
/// `kept` knows was removed.
#[uniffi::export]
pub fn join_member_lists(kept: MemberList, heard: MemberList) -> MemberList {
    let mut gone: BTreeMap<String, u64> = BTreeMap::new();
    for g in kept.gone.into_iter().chain(heard.gone) {
        let at = gone.entry(g.id).or_insert(g.at);
        *at = (*at).max(g.at);
    }
    let mut members: Vec<ListedMember> = Vec::new();
    if !heard.dated {
        for mut m in heard.members {
            let known = kept.members.iter().find(|k| k.id == m.id);
            if known.is_none() && gone.contains_key(&m.id) {
                continue;
            }
            m.at = known.filter(|k| k.key == m.key).map_or(0, |k| k.at);
            members.push(m);
        }
        let mut list = bounded(members, gone);
        list.dated = kept.dated;
        return list;
    }
    // Without its times, `kept` says nothing of who is newer.
    let ours = if kept.dated { kept.members } else { Vec::new() };
    for m in heard.members.into_iter().chain(ours) {
        match members.iter_mut().find(|k| k.id == m.id) {
            None => members.push(m),
            Some(k) if m.at > k.at => *k = m,
            Some(_) => {}
        }
    }
    members.retain(|m| gone.get(&m.id).is_none_or(|at| m.at > *at));
    bounded(members, gone)
}

/// In one order, so that the same list is written the same.
fn bounded(mut members: Vec<ListedMember>, gone: BTreeMap<String, u64>) -> MemberList {
    members.sort_by(|a, b| a.id.cmp(&b.id));
    members.truncate(MAX_MEMBERS);
    let mut gone: Vec<GoneMember> = gone
        .into_iter()
        .map(|(id, at)| GoneMember { id, at })
        .collect();
    gone.sort_by(|a, b| b.at.cmp(&a.at).then_with(|| a.id.cmp(&b.id)));
    gone.truncate(MAX_GONE);
    MemberList {
        members,
        gone,
        dated: true,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn member(id: &str, at: u64) -> ListedMember {
        ListedMember {
            id: id.into(),
            identity: vec![1],
            key: vec![at as u8],
            bot: false,
            at,
        }
    }

    fn list(members: &[(&str, u64)], gone: &[(&str, u64)]) -> MemberList {
        MemberList {
            members: members.iter().map(|(id, at)| member(id, *at)).collect(),
            gone: gone
                .iter()
                .map(|(id, at)| GoneMember {
                    id: (*id).into(),
                    at: *at,
                })
                .collect(),
            dated: true,
        }
    }

    fn undated(members: &[(&str, u64)]) -> MemberList {
        MemberList {
            dated: false,
            ..list(members, &[])
        }
    }

    fn ids(l: &MemberList) -> Vec<&str> {
        l.members.iter().map(|m| m.id.as_str()).collect()
    }

    #[test]
    fn an_older_list_neither_brings_back_nor_drops_a_member() {
        // One device removed "bot" and added "new"; another has not heard.
        let newer = list(&[("new", 9), ("pat", 1)], &[("bot", 8)]);
        let older = list(&[("bot", 5), ("pat", 1)], &[]);
        for (a, b) in [(&newer, &older), (&older, &newer)] {
            let joined = join_member_lists(a.clone(), b.clone());
            assert_eq!(ids(&joined), ["new", "pat"]);
            assert_eq!(joined, newer);
        }
    }

    #[test]
    fn a_member_added_again_or_with_a_new_key_is_the_later_one() {
        let removed = list(&[], &[("pat", 5)]);
        let again = list(&[("pat", 7)], &[("pat", 5)]);
        let old = list(&[("pat", 3)], &[]);
        for (a, b) in [
            (&removed, &again),
            (&again, &removed),
            (&again, &old),
            (&old, &again),
        ] {
            assert_eq!(join_member_lists(a.clone(), b.clone()), again);
        }
    }

    #[test]
    fn a_list_without_times_replaces_but_brings_back_nobody() {
        let kept = list(&[("new", 9), ("pat", 1)], &[("bot", 8)]);
        let heard = undated(&[("bot", 0), ("pat", 1)]);
        let joined = join_member_lists(kept, heard);
        assert_eq!(ids(&joined), ["pat"]);
        assert_eq!(joined.members[0].at, 1);
        assert_eq!(joined.gone.len(), 1);
        // And what an earlier version kept gives way to the first list with times.
        let first = join_member_lists(undated(&[("x", 0)]), list(&[("pat", 1)], &[]));
        assert_eq!(ids(&first), ["pat"]);
    }

    #[test]
    fn a_list_is_bounded() {
        let gone: Vec<(String, u64)> = (0..400).map(|i| (format!("g{i}"), i)).collect();
        let gone: Vec<(&str, u64)> = gone.iter().map(|(id, at)| (id.as_str(), *at)).collect();
        let joined = join_member_lists(list(&[], &gone), list(&[], &[]));
        assert_eq!(joined.gone.len(), MAX_GONE);
        assert_eq!(joined.gone[0].at, 399);
    }
}
