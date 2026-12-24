//! Every order in which someone between honest devices can deliver, repeat,
//! swap and turn back their messages: two pairings at once, a session's
//! messages, and two signatures at once of a key two devices sign with.
//! Nothing is altered here (`protocol_fuzz.rs` does that).

use curve25519_dalek::Scalar;
use ed25519_dalek::{Signature, VerifyingKey};
use std::collections::{BTreeMap, BTreeSet};
use vulti_core::frost::{aggregate, commit, cosign, public_key, sign_share, Nonces, RootShare};
use vulti_core::pairing::{
    IdentityKey, Initiator, Offer, Purpose, Responder, Session, SoftwareIdentity,
};
use vulti_core::rng::OsRng;
use vulti_core::sharing::{dkg_deal_on, dkg_finalize};
use vulti_core::ssh::{ed25519_blob, Signable};
use vulti_core::Ed25519;

// ------------------------------------------------------------------ pairing

/// One delivery. Two devices show a code each (A 0 and 1) and a third
/// answers twice (B 0 and 1); each is given one message, once.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
enum Step {
    /// B's `usize`th answer is to this offer.
    Answer(usize, usize),
    /// A's `usize`th handshake is given this message as the response.
    Finish(usize, Msg),
    /// B's `usize`th answer is given this message as the finish.
    Complete(usize, Msg),
}

/// A message someone sent, by who sent it and in which handshake.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
enum Msg {
    Offer(usize),
    Response(usize),
    Finish(usize),
}

/// What one order of deliveries led to.
#[derive(Default)]
struct Seen {
    opened: usize,
    refused: usize,
}

struct Pairings<'a> {
    a: [&'a SoftwareIdentity; 2],
    b: &'a SoftwareIdentity,
    waiting_a: [Option<Initiator>; 2],
    waiting_b: [Option<Responder>; 2],
    sent: BTreeMap<Msg, Vec<u8>>,
    /// Which offer B's answer was to, and which message A took.
    answered: [Option<usize>; 2],
    took: [Option<Msg>; 2],
    open_a: [Option<Session>; 2],
    open_b: [Option<Session>; 2],
}

impl<'a> Pairings<'a> {
    fn new(a: [&'a SoftwareIdentity; 2], b: &'a SoftwareIdentity) -> Self {
        let waiting_a = a.map(|id| Some(Initiator::new(Purpose::Pair, id, &mut OsRng).unwrap()));
        let sent = (0..2)
            .map(|i| {
                let offer = waiting_a[i].as_ref().unwrap().offer().to_bytes();
                (Msg::Offer(i), offer)
            })
            .collect();
        Self {
            a,
            b,
            waiting_a,
            waiting_b: [None, None],
            sent,
            answered: [None; 2],
            took: [None; 2],
            open_a: [None, None],
            open_b: [None, None],
        }
    }

    /// Whether a delivery is accepted, checked against what an honest
    /// peer's own transcript allows.
    fn step(&mut self, step: Step) -> bool {
        match step {
            Step::Answer(j, offer) => {
                let offer_bytes = &self.sent[&Msg::Offer(offer)];
                let offer_read = Offer::from_bytes(offer_bytes).unwrap();
                let (response, waiting) =
                    Responder::respond(&offer_read, self.b, None, &mut OsRng).unwrap();
                self.sent.insert(Msg::Response(j), response);
                self.waiting_b[j] = Some(waiting);
                self.answered[j] = Some(offer);
                true
            }
            Step::Finish(i, msg) => {
                // Taken: whatever comes of it, this handshake is over.
                let waiting = self.waiting_a[i].take().expect("given one message");
                self.took[i] = Some(msg);
                let done = waiting.finish(self.a[i], &self.sent[&msg], None, &mut OsRng);
                let right = matches!(msg, Msg::Response(j) if self.answered[j] == Some(i));
                assert_eq!(done.is_ok(), right, "{step:?}");
                let Ok((finish, session)) = done else {
                    return false;
                };
                self.sent.insert(Msg::Finish(i), finish);
                self.open_a[i] = Some(session);
                true
            }
            Step::Complete(j, msg) => {
                let waiting = self.waiting_b[j].take().expect("given one message");
                let done = waiting.complete(&self.sent[&msg]);
                // Only the finish of the very handshake this answer is in.
                let right = matches!(msg, Msg::Finish(i)
                    if self.answered[j] == Some(i) && self.took[i] == Some(Msg::Response(j)));
                assert_eq!(done.is_ok(), right, "{step:?}");
                let ok = done.is_ok();
                self.open_b[j] = done.ok();
                ok
            }
        }
    }

    /// The deliveries possible now.
    fn next(&self) -> Vec<Step> {
        let mut out = vec![];
        for j in 0..2 {
            // The second answer after the first: the two are alike.
            if self.answered[j].is_none() && (j == 0 || self.answered[0].is_some()) {
                out.extend((0..2).map(|offer| Step::Answer(j, offer)));
            }
            if self.waiting_b[j].is_some() {
                out.extend(self.sent.keys().map(|m| Step::Complete(j, *m)));
            }
        }
        for i in 0..2 {
            if self.waiting_a[i].is_some() {
                out.extend(self.sent.keys().map(|m| Step::Finish(i, *m)));
            }
        }
        out
    }

    /// At the end: each open session talks to exactly the one the other
    /// side opened in the same handshake, and to no other.
    fn check(&mut self, seen: &mut Seen) {
        for i in 0..2 {
            for j in 0..2 {
                let (Some(a), Some(b)) = (&mut self.open_a[i], &mut self.open_b[j]) else {
                    continue;
                };
                let same = self.answered[j] == Some(i) && self.took[i] == Some(Msg::Response(j));
                if same {
                    assert_eq!((a.session_id, &a.code), (b.session_id, &b.code));
                    assert_eq!(a.purpose, b.purpose);
                    assert!(a.peer == self.b.public_key().unwrap());
                    assert!(b.peer == self.a[i].public_key().unwrap());
                    assert!(a.peer_pq == self.b.pq().unwrap().public());
                    assert!(b.peer_pq == self.a[i].pq().unwrap().public());
                    let c = a.seal(b"to b").unwrap();
                    assert_eq!(b.open(&c).unwrap(), b"to b");
                    let c = b.seal(b"to a").unwrap();
                    assert_eq!(a.open(&c).unwrap(), b"to a");
                } else {
                    // Both open, so B's answer was to another offer: its
                    // session id, the AEAD's associated data, differs.
                    assert_ne!(a.session_id, b.session_id);
                }
            }
        }
        seen.opened += self.open_a.iter().chain(&self.open_b).flatten().count();
    }
}

/// Runs `path` from the start, then every way on from there.
fn every_order(ids: ([&SoftwareIdentity; 2], &SoftwareIdentity), depth: usize) -> (usize, Seen) {
    let mut seen = Seen::default();
    let mut runs = 0;
    let mut paths: Vec<Vec<Step>> = vec![vec![]];
    while let Some(path) = paths.pop() {
        let mut p = Pairings::new(ids.0, ids.1);
        let refused = path.iter().filter(|s| !p.step(**s)).count();
        let next = p.next();
        if next.is_empty() || path.len() == depth {
            runs += 1;
            seen.refused += refused;
            p.check(&mut seen);
            continue;
        }
        for step in next {
            // Two deliveries that touch different handshakes and make no
            // message the other uses give the same in either order: keep one.
            if path
                .last()
                .is_some_and(|last| swaps(*last, step) && step < *last)
            {
                continue;
            }
            let mut on = path.clone();
            on.push(step);
            paths.push(on);
        }
    }
    (runs, seen)
}

/// Whether `later`, which came right after `first`, could have come before
/// it with the same result.
fn swaps(first: Step, later: Step) -> bool {
    let makes = |s: Step| match s {
        Step::Answer(j, _) => Some(Msg::Response(j)),
        Step::Finish(i, _) => Some(Msg::Finish(i)),
        Step::Complete(..) => None,
    };
    let takes = |s: Step| match s {
        Step::Answer(_, offer) => Msg::Offer(offer),
        Step::Finish(_, m) | Step::Complete(_, m) => m,
    };
    let place = |s: Step| match s {
        Step::Answer(j, _) | Step::Complete(j, _) => (true, j),
        Step::Finish(i, _) => (false, i),
    };
    let both_answers = matches!((first, later), (Step::Answer(..), Step::Answer(..)));
    !both_answers && place(first) != place(later) && makes(first) != Some(takes(later))
}

#[test]
fn no_order_of_deliveries_opens_a_pairing_the_other_side_did_not_make() {
    let ids = [0; 3].map(|_| SoftwareIdentity::generate(&mut OsRng));
    // Six deliveries at most: two answers, two finishes, two completions.
    let depth = std::env::var("VULTI_MODEL_DEPTH").map_or(6, |d| d.parse().unwrap());
    let (runs, seen) = every_order(([&ids[0], &ids[1]], &ids[2]), depth);
    println!(
        "pairing: {runs} orders of {depth} deliveries, {} sessions opened, {} deliveries refused",
        seen.opened, seen.refused
    );
    assert!(seen.opened > 0 && seen.refused > 0);
}

#[test]
fn a_session_takes_each_message_once_and_in_order() {
    let (mac, phone) = (
        SoftwareIdentity::generate(&mut OsRng),
        SoftwareIdentity::generate(&mut OsRng),
    );
    let init = Initiator::new(Purpose::Sync, &mac, &mut OsRng).unwrap();
    let (response, waiting) = Responder::respond(init.offer(), &phone, None, &mut OsRng).unwrap();
    let (finish, mut m) = init.finish(&mac, &response, None, &mut OsRng).unwrap();
    let mut p = waiting.complete(&finish).unwrap();
    // Every order of eight deliveries of one message in four: three from
    // the Mac and one of the phone's own, turned back. All in one session:
    // each round starts where the last left the count.
    let mut rounds = 0u32;
    for order in 0..4u32.pow(8) {
        let sent: Vec<Vec<u8>> = (0..3u8).map(|n| m.seal(&[n]).unwrap()).collect();
        let own = p.seal(b"own").unwrap();
        let mut taken = 0;
        for at in 0..8 {
            match (order >> (2 * at)) & 3 {
                3 => assert!(p.open(&own).is_err()),
                n if n == taken => {
                    assert_eq!(p.open(&sent[n as usize]).unwrap(), [n as u8]);
                    taken += 1;
                }
                n => assert!(p.open(&sent[n as usize]).is_err()),
            }
        }
        // The rest in order: a refused message moved nothing.
        for n in taken..3 {
            assert_eq!(p.open(&sent[n as usize]).unwrap(), [n as u8]);
        }
        assert_eq!(m.open(&own).unwrap(), b"own");
        rounds += 1;
    }
    println!("session: {rounds} orders of 8 deliveries");
}

// ------------------------------------------------------------------ signing

const KEY: [u8; 16] = [7; 16];

fn root() -> BTreeMap<u8, RootShare> {
    let ids = [1u8, 2, 3];
    let dealt = ids.map(|d| dkg_deal_on::<Ed25519>(d, 2, b"model", &mut OsRng).unwrap());
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    ids.iter()
        .map(|&me| {
            let shares: BTreeMap<u8, Scalar> = dealt
                .iter()
                .map(|(s, d)| (d.dealer, s.share_for(me).unwrap()))
                .collect();
            (
                me,
                dkg_finalize(me, 2, &ids, b"model", &dealings, &shares).unwrap(),
            )
        })
        .collect()
}

/// The data of a git commit's signature, over the hash `n n n ...`.
fn request(n: u8) -> Vec<u8> {
    let mut d = b"SSHSIG".to_vec();
    for part in [&b"git"[..], b"", b"sha256", &[n; 32]] {
        d.extend_from_slice(&(part.len() as u32).to_be_bytes());
        d.extend_from_slice(part);
    }
    d
}

/// What a co-signer was asked, by whom it was told: the whole of the ask.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Ask {
    to: u8,
    said_from: u8,
    commitment: usize,
    message: usize,
}

struct Asker {
    id: u8,
    message: usize,
    commitment: Vec<u8>,
    nonces: Option<Nonces>,
}

#[test]
fn no_order_of_asks_and_answers_signs_what_two_devices_did_not() {
    let shares = root();
    let public = &shares[&1].public;
    let key = public_key(public, &KEY).unwrap();
    let verifier = VerifyingKey::from_bytes(&key).unwrap();
    let data = [request(1), request(2)];
    let messages = [0, 1].map(|n| Signable::parse(&data[n], &ed25519_blob(&key)).unwrap());

    // Device 1 asks for message 0 and device 1 or 2 for message 1. Every
    // ask someone in between can make of the two commitments, to each
    // device, from anyone.
    let mut asks = vec![];
    for to in [1u8, 2, 3] {
        for said_from in [1u8, 2, 3] {
            for commitment in 0..2 {
                for message in 0..2 {
                    asks.push(Ask {
                        to,
                        said_from,
                        commitment,
                        message,
                    });
                }
            }
        }
    }
    let mut commitments_seen = BTreeSet::new();
    let (mut runs, mut signed, mut refused) = (0, 0, 0);
    for second in [1u8, 2] {
        for first_ask in &asks {
            for second_ask in &asks {
                // Which device each answer is said to be from.
                for said in [1u8, 2, 3] {
                    let mut askers = [(1u8, 0usize), (second, 1)].map(|(id, message)| {
                        let (nonces, commitment) = commit(&shares[&id], &KEY).unwrap();
                        assert!(commitments_seen.insert(commitment.clone()), "a nonce again");
                        Asker {
                            id,
                            message,
                            commitment,
                            nonces: Some(nonces),
                        }
                    });
                    runs += 1;
                    for (n, ask) in [first_ask, second_ask].into_iter().enumerate() {
                        let answer = cosign(
                            &shares[&ask.to],
                            &KEY,
                            &messages[ask.message],
                            ask.said_from,
                            &askers[ask.commitment].commitment,
                        );
                        assert_eq!(answer.is_err(), ask.to == ask.said_from);
                        let Ok(answer) = answer else {
                            refused += 1;
                            continue;
                        };
                        assert!(
                            commitments_seen.insert(answer.commitment.clone()),
                            "a nonce again"
                        );
                        let me = &mut askers[n];
                        let message = &messages[me.message];
                        // Moved: they cannot sign a second time.
                        let nonces = me.nonces.take().unwrap();
                        let both = BTreeMap::from([
                            (me.id, me.commitment.clone()),
                            (said, answer.commitment.clone()),
                        ]);
                        let made = sign_share(&shares[&me.id], &KEY, message, &both, nonces)
                            .and_then(|own| {
                                let parts = BTreeMap::from([
                                    (me.id, own.clone()),
                                    (said, answer.share.clone()),
                                ]);
                                aggregate(public, &KEY, message, &both, &parts)
                            });
                        // One way to a signature: another device was asked
                        // for this message with this commitment, by this
                        // device, and the answer is taken as its own.
                        let right = ask.commitment == n
                            && ask.message == me.message
                            && ask.said_from == me.id
                            && said == ask.to
                            && ask.to != me.id;
                        assert_eq!(made.is_ok(), right, "{ask:?} said {said}");
                        if let Ok(signature) = made {
                            let signature = Signature::from_bytes(&signature);
                            assert!(verifier
                                .verify_strict(&data[me.message], &signature)
                                .is_ok());
                            assert!(verifier
                                .verify_strict(&data[1 - me.message], &signature)
                                .is_err());
                            signed += 1;
                        } else {
                            refused += 1;
                        }
                    }
                }
            }
        }
    }
    println!(
        "signing: {runs} runs, {signed} signatures, {refused} refused, {} nonces, none twice",
        commitments_seen.len()
    );
    assert!(signed > 0 && refused > 0);
}

#[test]
fn answers_to_someone_in_between_do_not_add_up_to_a_signature() {
    // Two devices each co-sign for someone who says it is the other, and
    // who has only the commitments it was sent before.
    let shares = root();
    let public = &shares[&1].public;
    let key = public_key(public, &KEY).unwrap();
    let data = request(1);
    let message = Signable::parse(&data, &ed25519_blob(&key)).unwrap();
    let (_, start) = commit(&shares[&1], &KEY).unwrap();
    let mut known = vec![(2u8, start)];
    let mut answers = vec![];
    for round in 0..6 {
        let to = if round % 2 == 0 { 2u8 } else { 3 };
        for (_, commitment) in known.clone() {
            let a = cosign(&shares[&to], &KEY, &message, 5 - to, &commitment).unwrap();
            known.push((to, a.commitment.clone()));
            answers.push((to, a));
        }
        if known.len() > 40 {
            break;
        }
    }
    let mut tried = 0;
    for (_, two) in answers.iter().filter(|(id, _)| *id == 2) {
        for (_, three) in answers.iter().filter(|(id, _)| *id == 3) {
            let both = BTreeMap::from([(2, two.commitment.clone()), (3, three.commitment.clone())]);
            let parts = BTreeMap::from([(2, two.share.clone()), (3, three.share.clone())]);
            assert!(aggregate(public, &KEY, &message, &both, &parts).is_err());
            tried += 1;
        }
    }
    println!("signing: {tried} pairs of answers, no signature");
    assert!(tried > 100);
}
