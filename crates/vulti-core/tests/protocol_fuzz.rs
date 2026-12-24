//! Damaged and made-up messages into every parser of the pairing, sharing,
//! signing and co-signer code: nothing panics, and nothing is accepted but
//! what was sent. Repeatable: `VULTI_FUZZ_SEED`; `VULTI_FUZZ_CASES` inputs
//! for each parser (1,000 without it).

mod common;

use curve25519_dalek::Scalar;
use std::collections::BTreeMap;
use std::convert::Infallible;
use vulti_core::cosign::{
    enroll_finish, enroll_part, open_part, prove_holds, seal_part, verify_holds, EnrollPart,
    HoldsShare,
};
use vulti_core::frost::{
    aggregate, commit, cosign, open_kept, public_key, seal_kept, sign_share, RootShare,
};
use vulti_core::pairing::{Initiator, Offer, Pin, Purpose, Responder, Session, SoftwareIdentity};
use vulti_core::pq_identity::{PqIdentity, PqPublic};
use vulti_core::quick::SoftwareDeviceKey;
use vulti_core::rng::OsRng;
use vulti_core::sharing::{
    dkg_deal, dkg_deal_on, dkg_finalize, reshare_deal, reshare_finalize, Dealing, KeyShare,
    PublicShares,
};
use vulti_core::ssh::{ed25519_blob, Signable};
use vulti_core::{Ed25519, EdPublic};

const THREADS: u64 = 6;

/// SplitMix64: for choosing damage, and for the keys of the handshakes run
/// in bulk here. Not for anything else.
#[derive(Clone)]
struct Mix(u64);

impl Mix {
    fn next(&mut self) -> u64 {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^ (z >> 31)
    }
    fn below(&mut self, n: usize) -> usize {
        (self.next() % n.max(1) as u64) as usize
    }
}

impl rand_core::TryRng for Mix {
    type Error = Infallible;
    fn try_next_u32(&mut self) -> Result<u32, Infallible> {
        Ok(self.next() as u32)
    }
    fn try_next_u64(&mut self) -> Result<u64, Infallible> {
        Ok(self.next())
    }
    fn try_fill_bytes(&mut self, dst: &mut [u8]) -> Result<(), Infallible> {
        for part in dst.chunks_mut(8) {
            let n = part.len();
            part.copy_from_slice(&self.next().to_le_bytes()[..n]);
        }
        Ok(())
    }
}

impl rand_core::TryCryptoRng for Mix {}

/// `good`, damaged in one to three ways; now and then nothing like it.
fn damage(r: &mut Mix, good: &[u8]) -> Vec<u8> {
    let mut b = good.to_vec();
    if r.below(16) == 0 {
        b = (0..r.below(good.len() * 2 + 2))
            .map(|_| r.next() as u8)
            .collect();
        return b;
    }
    for _ in 0..1 + r.below(3) {
        let at = r.below(b.len());
        match r.below(9) {
            0 | 1 if !b.is_empty() => b[at] ^= 1 << r.below(8),
            2 if !b.is_empty() => b[at] = [0, 1, 0x7F, 0x80, 0xFF, b'"', b'\\', b'9'][r.below(8)],
            3 => b.truncate(at),
            4 => b.extend((0..r.below(40)).map(|_| r.next() as u8)),
            5 if !b.is_empty() => {
                // A stretch of one value, as an all-zero key would be.
                let end = (at + 1 + r.below(100)).min(b.len());
                b[at..end].fill([0, 0xFF][r.below(2)]);
            }
            6 if !b.is_empty() => {
                // A stretch again, somewhere else: fields twice.
                let end = (at + 1 + r.below(120)).min(b.len());
                let part = b[at..end].to_vec();
                let to = r.below(b.len());
                b.splice(to..to, part);
            }
            7 if !b.is_empty() => {
                let end = (at + 1 + r.below(60)).min(b.len());
                b.drain(at..end);
            }
            _ => {
                // The largest numbers where a number is.
                let digits = b.iter().position(|c| c.is_ascii_digit());
                if let Some(d) = digits {
                    let big = ["4294967295", "255", "0", "-1", "1e99"][r.below(5)];
                    b.splice(d..d + 1, big.bytes());
                }
            }
        }
    }
    b
}

fn env(name: &str, or: u64) -> u64 {
    std::env::var(name).map_or(or, |v| v.parse().unwrap())
}

/// `one` for every input, on several threads; says how many it took.
fn many(name: &str, one: impl Fn(&mut Mix) -> bool + Sync) {
    let cases = env("VULTI_FUZZ_CASES", 1_000);
    let seed = env("VULTI_FUZZ_SEED", 7);
    let taken: u64 = std::thread::scope(|s| {
        let running: Vec<_> = (0..THREADS)
            .map(|t| {
                let one = &one;
                s.spawn(move || {
                    let mut r = Mix(seed ^ (t + 1).wrapping_mul(0xA24B_AED4_963E_E407));
                    let n = cases / THREADS + u64::from(t < cases % THREADS);
                    (0..n).filter(|_| one(&mut r)).count() as u64
                })
            })
            .collect();
        running.into_iter().map(|h| h.join().unwrap()).sum()
    });
    println!("fuzz {name}: {cases} inputs, {taken} accepted");
}

fn pairing() -> (SoftwareIdentity, SoftwareIdentity, [Pin; 1], [Pin; 1]) {
    let (a, b) = (
        SoftwareIdentity::generate(&mut OsRng),
        SoftwareIdentity::generate(&mut OsRng),
    );
    let (pa, pb) = (
        [Pin::from_identity(&a).unwrap()],
        [Pin::from_identity(&b).unwrap()],
    );
    (a, b, pa, pb)
}

#[test]
fn an_offer() {
    let (a, ..) = pairing();
    let init = Initiator::new(Purpose::Pair, &a, &mut OsRng).unwrap();
    let (bytes, qr) = (init.offer().to_bytes(), init.offer().to_qr());
    many("Offer::from_bytes", |r| {
        let b = damage(r, &bytes);
        let Ok(offer) = Offer::from_bytes(&b) else {
            return false;
        };
        assert_eq!(offer.to_bytes(), b, "one way to write an offer");
        true
    });
    many("Offer::from_qr", |r| {
        let text = String::from_utf8_lossy(&damage(r, qr.as_bytes())).into_owned();
        let Ok(offer) = Offer::from_qr(&text) else {
            return false;
        };
        assert!(text.to_uppercase().contains(&offer.to_qr()));
        true
    });
}

#[test]
fn a_response() {
    let (a, b, pa, pb) = pairing();
    // An initiator is used up by one response, so each input gets the same
    // one again, made from the same numbers.
    let make = || Initiator::new(Purpose::Unlock, &a, &mut Mix(99)).unwrap();
    let (good, _) = Responder::respond(make().offer(), &b, Some(&pa), &mut OsRng).unwrap();
    many("Initiator::finish", |r| {
        let response = damage(r, &good);
        let done = make().finish(&a, &response, Some(&pb), r);
        assert_eq!(done.is_ok(), response == good);
        done.is_ok()
    });
}

#[test]
fn a_finish() {
    let (a, b, pa, pb) = pairing();
    let init = Initiator::new(Purpose::Unlock, &a, &mut OsRng).unwrap();
    let offer = init.offer().clone();
    let make = || Responder::respond(&offer, &b, Some(&pa), &mut Mix(98)).unwrap();
    let (response, _) = make();
    let (good, _) = init.finish(&a, &response, Some(&pb), &mut OsRng).unwrap();
    many("Responder::complete", |r| {
        let finish = damage(r, &good);
        let done = make().1.complete(&finish);
        assert_eq!(done.is_ok(), finish == good);
        done.is_ok()
    });
}

#[test]
fn a_session_message() {
    let (a, b, pa, pb) = pairing();
    let open = || -> (Session, Session) {
        let init = Initiator::new(Purpose::Sync, &a, &mut OsRng).unwrap();
        let (response, waiting) =
            Responder::respond(init.offer(), &b, Some(&pa), &mut OsRng).unwrap();
        let (finish, sa) = init.finish(&a, &response, Some(&pb), &mut OsRng).unwrap();
        (sa, waiting.complete(&finish).unwrap())
    };
    let sessions: Vec<_> = (0..THREADS)
        .map(|_| std::sync::Mutex::new(open()))
        .collect();
    many("Session::open", |r| {
        let mut pair = sessions[r.below(sessions.len())].lock().unwrap();
        let (from, to) = &mut *pair;
        let good = from.seal(b"{\"t\":\"unlock_request\"}").unwrap();
        let bad = damage(r, &good);
        let taken = to.open(&bad).is_ok();
        assert_eq!(taken, bad == good);
        // What was refused moved nothing: the real one still opens.
        assert!(taken || to.open(&good).is_ok());
        taken
    });
}

#[test]
fn an_ml_dsa_signature() {
    let me = PqIdentity::generate(&mut OsRng);
    let good = me.sign(b"message", &mut OsRng).unwrap();
    let public = me.public();
    many("PqPublic::verify, signature", |r| {
        let mut sig = damage(r, &good);
        sig.resize(good.len(), 0);
        let ok = public.verify(b"message", &sig).is_ok();
        assert_eq!(ok, sig == good);
        ok
    });
    many("PqPublic::verify, key", |r| {
        let mut key = damage(r, &public.0);
        key.resize(public.0.len(), 0);
        let key = PqPublic::from_bytes(&key).unwrap();
        let ok = key.verify(b"message", &good).is_ok();
        assert_eq!(ok, key == public);
        ok
    });
}

// ------------------------------------------------------- dealings and shares

#[test]
fn a_dealing() {
    let ids = [1u8, 2, 3];
    let ctx = b"fuzz";
    let dealt = ids.map(|d| dkg_deal(d, 2, ctx, &mut OsRng).unwrap());
    let dealings: Vec<Dealing> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let shares: BTreeMap<u8, p384::Scalar> = dealt
        .iter()
        .map(|(s, d)| (d.dealer, s.share_for(1).unwrap()))
        .collect();
    let share = dkg_finalize(1, 2, &ids, ctx, &dealings, &shares).unwrap();
    let good = serde_json::to_vec(&dealings[1]).unwrap();
    many("Dealing, in a setup", |r| {
        let Ok(d) = serde_json::from_slice::<Dealing>(&damage(r, &good)) else {
            return false;
        };
        let same = serde_json::to_vec(&d).unwrap() == good;
        let all = [dealings[0].clone(), d, dealings[2].clone()];
        let done = dkg_finalize(1, 2, &ids, ctx, &all, &shares);
        assert_eq!(done.is_ok(), same);
        assert!(done.map_or(true, |s| s.public.group_public == share.public.group_public));
        same
    });

    let old = common::shares();
    let re = [&old[0], &old[1]].map(|s| reshare_deal(s, &[1, 2], 2, &mut OsRng).unwrap());
    let parts = BTreeMap::from([1u8, 2].map(|d| (d, re[d as usize - 1].0.share_for(3).unwrap())));
    let good = serde_json::to_vec(&re[1].1).unwrap();
    many("Dealing, in a reshare", |r| {
        let Ok(d) = serde_json::from_slice::<Dealing>(&damage(r, &good)) else {
            return false;
        };
        let same = d.dealer == 2 && d.commitments == re[1].1.commitments;
        let all = [re[0].1.clone(), d];
        let done = reshare_finalize(3, &old[0].public, &[1, 2], 2, &ids, &all, &parts);
        assert_eq!(done.is_ok(), same);
        same
    });

    let (_, ed) = dkg_deal_on::<Ed25519>(2, 2, ctx, &mut OsRng).unwrap();
    let good = serde_json::to_vec(&ed).unwrap();
    many("Dealing<Ed25519>", |r| {
        serde_json::from_slice::<Dealing<Ed25519>>(&damage(r, &good)).is_ok()
    });
}

#[test]
fn public_shares_from_another_device() {
    let old = common::shares();
    let re = [&old[0], &old[1]].map(|s| reshare_deal(s, &[1, 2], 2, &mut OsRng).unwrap());
    let all = re.each_ref().map(|(_, d)| d.clone());
    let parts = BTreeMap::from([1u8, 2].map(|d| (d, re[d as usize - 1].0.share_for(3).unwrap())));
    let good = serde_json::to_vec(&old[0].public).unwrap();
    many("PublicShares, in a reshare", |r| {
        let Ok(p) = serde_json::from_slice::<PublicShares>(&damage(r, &good)) else {
            return false;
        };
        for at in [0u8, 1, 4, 6, 255] {
            let _ = p.verification_share_at(at);
        }
        let done = reshare_finalize(3, &p, &[1, 2], 2, &[1, 2, 3], &all, &parts);
        // Whatever it says, the key is the one the dealers' shares make.
        done.is_ok_and(|s| {
            assert!(s.public.group_public == old[0].public.group_public);
            true
        })
    });
    let good = serde_json::to_vec(&old[0]).unwrap();
    many("KeyShare", |r| {
        serde_json::from_slice::<KeyShare>(&damage(r, &good)).is_ok()
    });
}

// ------------------------------------------------------------------ signing

fn root() -> [RootShare; 3] {
    let ids = [1u8, 2, 3];
    let dealt = ids.map(|d| dkg_deal_on::<Ed25519>(d, 2, b"fuzz", &mut OsRng).unwrap());
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    ids.map(|me| {
        let shares: BTreeMap<u8, Scalar> = dealt
            .iter()
            .map(|(s, d)| (d.dealer, s.share_for(me).unwrap()))
            .collect();
        dkg_finalize(me, 2, &ids, b"fuzz", &dealings, &shares).unwrap()
    })
}

#[test]
fn a_commitment_and_a_signature_share() {
    const KEY: [u8; 16] = [7; 16];
    let shares = root();
    let public = &shares[0].public;
    let mut data = b"SSHSIG".to_vec();
    for part in [&b"git"[..], b"", b"sha256", &[5; 32]] {
        data.extend_from_slice(&(part.len() as u32).to_be_bytes());
        data.extend_from_slice(part);
    }
    let key = ed25519_blob(&public_key(public, &KEY).unwrap());
    let message = Signable::parse(&data, &key).unwrap();
    let (nonces, mine) = commit(&shares[0], &KEY).unwrap();
    many("frost::cosign, commitment", |r| {
        let c = damage(r, &mine);
        let who = r.next() as u8;
        cosign(&shares[1], &KEY, &message, who, &c).is_ok()
    });
    let theirs = cosign(&shares[1], &KEY, &message, 1, &mine).unwrap();
    let both = BTreeMap::from([(1, mine), (2, theirs.commitment.clone())]);
    let own = sign_share(&shares[0], &KEY, &message, &both, nonces).unwrap();
    many("frost::aggregate, answer", |r| {
        let (mut c, mut s) = (theirs.commitment.clone(), theirs.share.clone());
        if r.below(2) == 0 {
            c = damage(r, &c);
        } else {
            s = damage(r, &s);
        }
        let same = c == theirs.commitment && s == theirs.share;
        let both = BTreeMap::from([(1, both[&1].clone()), (2, c)]);
        let parts = BTreeMap::from([(1, own.clone()), (2, s)]);
        let made = aggregate(public, &KEY, &message, &both, &parts);
        assert_eq!(made.is_ok(), same);
        same
    });
    let good = serde_json::to_vec(&shares[0]).unwrap();
    many("RootShare", |r| {
        serde_json::from_slice::<RootShare>(&damage(r, &good)).is_ok()
    });
    let point = {
        let text = serde_json::to_value(public.group_public).unwrap();
        hex::decode(text.as_str().unwrap()).unwrap()
    };
    many("EdPublic::from_bytes", |r| {
        let b = damage(r, &point);
        let Ok(p) = EdPublic::from_bytes(&b) else {
            return false;
        };
        assert_eq!(p.to_bytes().as_slice(), b, "one way to write a point");
        true
    });

    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let own = device.public_key().unwrap();
    let kept = seal_kept(&own, &good, &mut OsRng).unwrap();
    many("frost::open_kept", |r| {
        let sealed = damage(r, &kept);
        let ok = open_kept(&device, &own, &sealed).is_ok();
        assert_eq!(ok, sealed == kept);
        ok
    });
}

// --------------------------------------------------------------- co-signers

#[test]
fn a_cosigners_parts() {
    let shares = common::shares();
    let public = &shares[0].public;
    let parts = [&shares[0], &shares[1]].map(|s| enroll_part(s, &[1, 2], 6, &[7; 32]).unwrap());
    let good = serde_json::to_vec(&parts[1]).unwrap();
    let honest = enroll_finish(6, public, &parts).unwrap();
    let honest = serde_json::to_value(&honest).unwrap();
    many("EnrollPart", |r| {
        let Ok(p) = serde_json::from_slice::<EnrollPart>(&damage(r, &good)) else {
            return false;
        };
        let (a, b) = (
            serde_json::to_value(&p).unwrap(),
            serde_json::to_value(&parts[1]).unwrap(),
        );
        let x_same = a["x"] == b["x"] && a["epoch"] == b["epoch"];
        let done = enroll_finish(6, public, &[parts[0].clone(), p]);
        // `x` is checked against the verification shares; `k` has no
        // commitment to be checked against (SPEC.md 6.35), and the sender's
        // id is only a label once both are summed.
        if a["from"] == b["from"] {
            assert_eq!(done.is_ok(), x_same);
        }
        let Ok(share) = done else {
            return false;
        };
        let share = serde_json::to_value(&share).unwrap();
        assert!(x_same);
        assert_eq!(share["secret"], honest["secret"]);
        assert_eq!(share["public"], honest["public"]);
        true
    });

    let device = SoftwareDeviceKey::generate(&mut OsRng);
    let own = device.public_key().unwrap();
    let sealed = seal_part(&parts[1], &own, &mut OsRng).unwrap();
    many("cosign::open_part", |r| {
        let b = damage(r, &sealed);
        let ok = open_part(&device, &own, &b).is_ok();
        assert_eq!(ok, b == sealed);
        ok
    });

    let proof = prove_holds(&shares[1], b"context", &mut OsRng).unwrap();
    let good = serde_json::to_vec(&proof).unwrap();
    many("HoldsShare", |r| {
        let Ok(p) = serde_json::from_slice::<HoldsShare>(&damage(r, &good)) else {
            return false;
        };
        let same = serde_json::to_vec(&p).unwrap() == good;
        let ok = verify_holds(public, &p, b"context").is_ok();
        assert_eq!(ok, same);
        ok
    });
}
