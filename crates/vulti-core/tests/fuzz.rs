//! Damaged and hostile input to the parsers of the quick tier, passkeys, SSH
//! and backups: nothing panics, and what is taken holds what its reader
//! relies on. Seeded, so a failure repeats; `VULTI_FUZZ` sets the number of
//! inputs for each parser (20,000 when unset).

mod common;

use common::{create, dkg_k, shares, MEMBERS};
use vulti_core::backup::{self, Backup, BackupBlob};
use vulti_core::passkey::{base64url, client_data_json, pick, Passkey};
use vulti_core::quick::{normalize_host, QuickStore};
use vulti_core::rng::OsRng;
use vulti_core::ssh::{self, AgentRequest, Signable};
use vulti_core::sync::VaultLog;

fn cases() -> u64 {
    std::env::var("VULTI_FUZZ")
        .ok()
        .and_then(|n| n.parse().ok())
        .unwrap_or(20_000)
}

/// SplitMix64, seeded.
struct Rng(u64);

impl Rng {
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
    fn bytes(&mut self, most: usize) -> Vec<u8> {
        (0..self.below(most + 1))
            .map(|_| self.next() as u8)
            .collect()
    }
    /// One to four changes to one of `seeds`, or now and then only noise.
    fn damaged(&mut self, seeds: &[Vec<u8>]) -> Vec<u8> {
        if self.below(16) == 0 {
            return self.bytes(200);
        }
        let mut d = seeds[self.below(seeds.len())].clone();
        for _ in 0..=self.below(4) {
            let at = self.below(d.len());
            match self.below(7) {
                0 => d.truncate(at),
                1 => d.extend(self.bytes(9)),
                2 if !d.is_empty() => d[at] ^= 1 << self.below(8),
                3 if !d.is_empty() => d[at] = self.next() as u8,
                // A length field, at its ends.
                4 if d.len() >= at + 4 => {
                    let n = [0, 1, 0x7fff_ffff, 0x8000_0000, 0xffff_fffb, 0xffff_ffff];
                    let n: u32 = n[self.below(n.len())];
                    d[at..at + 4].copy_from_slice(&n.to_be_bytes());
                }
                5 => {
                    d.drain(at..(at + self.below(9)).min(d.len()));
                }
                _ => {
                    let b = self.bytes(9);
                    d.splice(at..at, b);
                }
            }
        }
        d
    }
}

fn put(out: &mut Vec<u8>, s: &[u8]) {
    out.extend_from_slice(&(s.len() as u32).to_be_bytes());
    out.extend_from_slice(s);
}

#[test]
fn hosts() {
    const PARTS: &[&str] = &[
        "0",
        "1",
        "01",
        "08",
        "255",
        "256",
        "0x",
        "0x7f",
        "0X1",
        "0xg",
        "65535",
        "4294967296",
        "a",
        "bank",
        "xn--a",
        "com",
        "co",
        "uk",
        "gob",
        "mx",
        "github",
        "io",
        "-",
        "_",
        "::",
        ":",
        "[",
        "]",
        "%",
        "é",
        "。",
        " ",
        "@",
        "/",
        "\0",
        "99999999999999999999999",
    ];
    let mut rng = Rng(1);
    for _ in 0..cases() {
        let mut h = String::new();
        for i in 0..=rng.below(7) {
            if i > 0 && rng.below(8) > 0 {
                h.push('.');
            }
            h += PARTS[rng.below(PARTS.len())];
        }
        let passkeys = pick(&[], &h, &[]);
        assert!(passkeys.is_empty());
        let _ = QuickStore::find_in_entries(&[], &h);
        let Ok(site) = normalize_host(&h) else {
            continue;
        };
        assert_eq!(normalize_host(&site).as_ref(), Ok(&site), "{h:?}");
        assert!(site.is_ascii() && !site.contains(['/', '@', '%', '[', ' ']));
        if site.contains(':') {
            assert!(site.parse::<std::net::Ipv6Addr>().is_ok(), "{h:?}");
        }
    }
}

#[test]
fn passkeys() {
    let pk = Passkey::create("example.com", b"user", "jo", "Jo", 7, &mut OsRng).unwrap();
    let seeds = [serde_json::to_vec(&pk).unwrap()];
    let mut rng = Rng(2);
    let mut read = 0;
    for i in 0..cases() {
        let data = rng.damaged(&seeds);
        let text = client_data_json("webauthn.get", &data, &String::from_utf8_lossy(&data));
        assert!(serde_json::from_str::<serde_json::Value>(&text).is_ok());
        assert_eq!(base64url(&data).len(), (data.len() * 4).div_ceil(3));
        if let Ok(p) = serde_json::from_slice::<Passkey>(&data) {
            read += 1;
            assert!(
                !format!("{p:?}").contains("private_key: \"")
                    || format!("{p:?}").contains("<redacted>")
            );
            // A signature is slow: one in 32.
            if i % 32 == 0 {
                let _ = p.register(&[1; 32]);
                let _ = p.assert(&[1; 32]);
            }
        }
    }
    assert!(read > 0);
}

#[test]
fn ssh_messages() {
    let key = ssh::ed25519_blob(&[1; 32]);
    let p256 = {
        let pk = Passkey::create("example.com", b"u", "jo", "", 0, &mut OsRng).unwrap();
        ssh::ecdsa_p256_blob(&pk.public_key_spki().unwrap()[26..]).unwrap()
    };
    let login = |key: &[u8], kind: &str, bound: bool| {
        let mut d = Vec::new();
        put(&mut d, &[7; 32]);
        d.push(50);
        put(&mut d, b"git");
        put(&mut d, b"ssh-connection");
        if bound {
            put(&mut d, b"publickey-hostbound-v00@openssh.com");
        } else {
            put(&mut d, b"publickey");
        }
        d.push(1);
        put(&mut d, kind.as_bytes());
        put(&mut d, key);
        if bound {
            put(&mut d, key);
        }
        d
    };
    let mut sig = b"SSHSIG".to_vec();
    for part in [&b"git"[..], b"", b"sha256", &[9; 32]] {
        put(&mut sig, part);
    }
    let mut ask = vec![13];
    put(&mut ask, &key);
    put(&mut ask, &sig);
    ask.extend([0; 4]);
    let seeds = [
        login(&key, ssh::ED25519, false),
        login(&key, ssh::ED25519, true),
        login(&p256, ssh::ECDSA_P256, false),
        sig,
        ask,
        vec![11],
        key.clone(),
        p256.clone(),
        ssh::authorized_key(&key, "jo@laptop").unwrap().into_bytes(),
        ssh::authorized_key(&p256, "").unwrap().into_bytes(),
        // A DER signature: r = 1, s = 1.
        vec![0x30, 6, 2, 1, 1, 2, 1, 1],
    ];
    let mut rng = Rng(3);
    let mut taken = [0u64; 5];
    for _ in 0..cases() {
        let d = rng.damaged(&seeds);
        for k in [&key, &p256] {
            if let Ok(s) = Signable::parse(&d, k) {
                assert_eq!(s.bytes(), d);
                taken[0] += 1;
            }
        }
        let _ = Signable::parse(&seeds[0], &d);
        if let Ok(kind) = ssh::key_type(&d) {
            let line = ssh::authorized_key(&d, &String::from_utf8_lossy(&d)).unwrap();
            assert!(line.starts_with(kind) && line.lines().count() == 1);
            assert_eq!(ssh::authorized_key_blob(&line).unwrap(), d);
            taken[1] += 1;
        }
        if let AgentRequest::Sign { key, data } = ssh::agent_request(&d) {
            assert!(key.len() + data.len() < d.len());
            taken[2] += 1;
        }
        if let Some(n) = ssh::agent_body_length(&d) {
            assert!((1..=ssh::AGENT_MAX_BODY as u32).contains(&n));
        }
        if let Ok(blob) = ssh::authorized_key_blob(&String::from_utf8_lossy(&d)) {
            assert!(ssh::key_type(&blob).is_ok());
            taken[3] += 1;
        }
        taken[4] += u64::from(ssh::ecdsa_p256_signature(&d).is_ok());
    }
    assert!(taken.iter().all(|n| *n > 0), "{taken:?}");
}

#[test]
fn backups() {
    let (s, k) = dkg_k(&MEMBERS);
    let (vault, u) = create(&s, &k);
    let head = u
        .backup_header(
            &vault,
            &shares()[0].public.group_public,
            &VaultLog::default(),
            &[],
            true,
            5,
            &mut OsRng,
        )
        .unwrap();
    let mut rng = Rng(4);
    let blob = vec![1u8; 40];
    let mut opened = 0;
    for i in 0..cases() {
        let d = rng.damaged(std::slice::from_ref(&head));
        let _ = backup::header_len(&d);
        let _ = backup::backup_public(&d);
        if let Ok((a, b)) = backup::split(&d) {
            assert_eq!(a.len() + b.len(), d.len());
        }
        // Opening one is slow: one in 16.
        if i % 16 == 0 {
            opened += u64::from(d != head && u.open_backup(&vault, &d).is_ok());
        }
        let list = Backup {
            created_at: 0,
            log: VaultLog::default(),
            with_files: true,
            blobs: (0..rng.below(3))
                .map(|_| BackupBlob {
                    id: vulti_core::blob::blob_id(&blob),
                    size: [40, 0, 41, u64::MAX, 1 << 32][rng.below(5)],
                })
                .collect(),
        };
        let rest = [blob.clone(), rng.bytes(3)].concat();
        if let Ok(blobs) = backup::read_blobs(&list, &rest) {
            assert!(blobs.iter().map(|(_, b)| b.len()).sum::<usize>() == rest.len());
        }
    }
    assert_eq!(opened, 0, "no changed backup opens");
}
