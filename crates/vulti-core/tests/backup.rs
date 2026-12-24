//! Encrypted backups (`vulti_core::backup`).

mod common;

use common::{create, dkg_k, login, reshare, save, shares, unlock, MEMBERS};
use vulti_core::backup::{self, BackupBlob, PREAMBLE_LEN};
use vulti_core::blob::{open_file, seal_file, FileRef};
use vulti_core::rng::OsRng;
use vulti_core::sync::VaultLog;
use vulti_core::vault::{UnlockedVault, VaultPublic};
use vulti_core::Error;

thread_local! {
    /// Any threshold key: these tests restore into a vault that is open,
    /// never on a new device, so the public part is not used.
    static ANY_P: p384::PublicKey = shares()[0].public.group_public;
}

fn entries(
    vault: &VaultPublic,
    u: &UnlockedVault,
    log: &mut VaultLog,
    now: u64,
) -> Vec<(String, String)> {
    u.reconcile(vault, log, now, &mut OsRng)
        .unwrap()
        .entries
        .into_iter()
        .map(|e| (e.id, e.password))
        .collect()
}

/// A backup file of `log`, with these blobs after the header.
fn file(
    vault: &VaultPublic,
    u: &UnlockedVault,
    log: &VaultLog,
    blobs: &[(String, Vec<u8>)],
    now: u64,
) -> Vec<u8> {
    let list: Vec<BackupBlob> = blobs
        .iter()
        .map(|(id, b)| BackupBlob {
            id: id.clone(),
            size: b.len() as u64,
        })
        .collect();
    let mut out = u
        .backup_header(
            vault,
            &ANY_P.with(|p| *p),
            log,
            &list,
            true,
            now,
            &mut OsRng,
        )
        .unwrap();
    for (_, b) in blobs {
        out.extend_from_slice(b);
    }
    out
}

#[test]
fn restore_merges_without_overwriting_newer_edits() {
    let (s, k) = dkg_k(&MEMBERS);
    let (vault, u) = create(&s, &k);
    let mut log = VaultLog::default();
    save(
        &vault,
        &u,
        &mut log,
        &login("a", "a.com", "me", "a-old", 10),
    );
    save(
        &vault,
        &u,
        &mut log,
        &login("b", "b.com", "me", "b-old", 10),
    );
    save(&vault, &u, &mut log, &login("c", "c.com", "me", "c", 10));
    u.reconcile(&vault, &mut log, 11, &mut OsRng).unwrap();
    let backup_file = file(&vault, &u, &log, &[], 12);

    // After the backup: a is edited, b is deleted, d is new.
    save(
        &vault,
        &u,
        &mut log,
        &login("a", "a.com", "me", "a-new", 20),
    );
    let mut gone = login("b", "", "", "", 20);
    gone.deleted = true;
    save(&vault, &u, &mut log, &gone);
    save(&vault, &u, &mut log, &login("d", "d.com", "me", "d", 20));
    let before = entries(&vault, &u, &mut log, 21);

    let (head, rest) = backup::split(&backup_file).unwrap();
    assert!(rest.is_empty());
    let opened = u.open_backup(&vault, head).unwrap();
    assert_eq!(opened.created_at, 12);
    u.restore_backup(&vault, &mut log, &opened).unwrap();
    let after = entries(&vault, &u, &mut log, 22);
    assert_eq!(
        after, before,
        "the newer edit, the delete and the new entry all stand"
    );
    assert_eq!(
        after,
        vec![
            ("a".into(), "a-new".into()),
            ("c".into(), "c".into()),
            ("d".into(), "d".into())
        ]
    );

    // Restoring again changes nothing.
    let again = u.restore_backup(&vault, &mut log, &opened).unwrap();
    assert_eq!((again.records_added, again.records_retired), (0, 0));
}

#[test]
fn restore_brings_back_a_lost_log_and_its_files_after_a_reshare() {
    let (s, k) = dkg_k(&MEMBERS);
    let (vault, u) = create(&s, &k);
    let mut log = VaultLog::default();
    save(&vault, &u, &mut log, &login("a", "a.com", "me", "pw", 10));
    let data = b"the file".to_vec();
    let (blob, id, key) = seal_file(&data, &mut OsRng).unwrap();
    let mut f = login("f", "", "", "", 10);
    f.quick = false;
    f.file = Some(FileRef {
        label: "doc".into(),
        name: "doc.txt".into(),
        mime: "text/plain".into(),
        size: data.len() as u64,
        blob: id.clone(),
        key,
        folder: String::new(),
    });
    save(&vault, &u, &mut log, &f);
    let got = u.reconcile(&vault, &mut log, 11, &mut OsRng).unwrap();
    assert_eq!(got.blobs, vec![id.clone()]);
    let backup_file = file(&vault, &u, &log, &[(id.clone(), blob)], 12);
    drop(u);

    // Device 3 is lost and replaced; the new device has an empty log and no blobs.
    let new = reshare(&[&s[0], &s[1]], &common::MEMBERS);
    // The new device and one survivor unlock; the backup opens.
    let u = unlock(&vault, &new[&3], &new[&1]);
    let mut fresh = VaultLog::default();
    let (head, rest) = backup::split(&backup_file).unwrap();
    let opened = u.open_backup(&vault, head).unwrap();
    assert!(opened.with_files);
    assert_eq!(opened.blob_bytes(), rest.len() as u64);
    let applied = u.restore_backup(&vault, &mut fresh, &opened).unwrap();
    assert_eq!(applied.records_added, 2);
    let got = u.reconcile(&vault, &mut fresh, 13, &mut OsRng).unwrap();
    assert_eq!(got.entries.len(), 2);
    let blobs = backup::read_blobs(&opened, rest).unwrap();
    assert_eq!(blobs.len(), 1);
    assert_eq!(blobs[0].0, id);
    let file = got.entries.iter().find_map(|e| e.file.clone()).unwrap();
    assert_eq!(open_file(&file, blobs[0].1).unwrap(), data);

    // A file cut short, or with a blob changed, is refused.
    assert!(backup::read_blobs(&opened, &rest[..rest.len() - 1]).is_err());
    let mut changed = rest.to_vec();
    changed[0] ^= 1;
    assert_eq!(
        backup::read_blobs(&opened, &changed).unwrap_err(),
        Error::Decrypt
    );
}

#[test]
fn a_backup_reveals_nothing_and_opens_only_in_its_own_vault() {
    let (s, k) = dkg_k(&MEMBERS);
    let (vault, u) = create(&s, &k);
    let mut log = VaultLog::default();
    save(
        &vault,
        &u,
        &mut log,
        &login("a", "secret-site.com", "alice", "hunter2-password", 10),
    );
    let backup_file = file(&vault, &u, &log, &[], 12);
    let text = String::from_utf8_lossy(&backup_file);
    for plain in ["secret-site", "alice", "hunter2", "records", "retired"] {
        assert!(!text.contains(plain), "{plain} is in the file");
    }
    assert_eq!(&backup_file[..8], b"VULTIBAK");

    // Another vault (its own unlocked session), or this vault's decoy, cannot open it.
    let (t, k) = dkg_k(&MEMBERS);
    let (other, ou) = create(&t, &k);
    assert_eq!(
        ou.open_backup(&other, &backup_file).unwrap_err(),
        Error::OtherVault
    );
    // Claiming to be the right vault does not help without its key.
    assert_eq!(
        ou.open_backup(&vault, &backup_file).unwrap_err(),
        Error::OtherVault
    );
    let decoy = u
        .create_decoy(&s[0].public.group_public, &mut OsRng)
        .unwrap();
    let du = u.open_decoy(&decoy).unwrap();
    assert_eq!(
        du.open_backup(&decoy, &backup_file).unwrap_err(),
        Error::OtherVault
    );
    // Nor can it be restored into another vault's log.
    let mut other_log = VaultLog::default();
    assert!(ou
        .restore_backup(
            &vault,
            &mut other_log,
            &u.open_backup(&vault, &backup_file).unwrap()
        )
        .is_err());
    // Writing one needs this vault's own session.
    assert_eq!(
        ou.backup_header(&vault, &ANY_P.with(|p| *p), &log, &[], true, 1, &mut OsRng)
            .unwrap_err(),
        Error::OtherVault
    );

    // Any two devices of the vault open it.
    let u23 = unlock(&vault, &s[1], &s[2]);
    assert_eq!(u23.open_backup(&vault, &backup_file).unwrap().log, log);
}

#[test]
fn damaged_or_foreign_files_are_refused() {
    let (s, k) = dkg_k(&MEMBERS);
    let (vault, u) = create(&s, &k);
    let mut log = VaultLog::default();
    save(&vault, &u, &mut log, &login("a", "a.com", "me", "pw", 10));
    let good = file(&vault, &u, &log, &[], 12);
    assert!(u.open_backup(&vault, &good).is_ok());

    // Any changed byte in the public part (version 2) or the header.
    for at in [PREAMBLE_LEN + 4 + 10, PREAMBLE_LEN + 300, good.len() - 1] {
        let mut bad = good.clone();
        bad[at] ^= 0x20;
        assert_eq!(
            u.open_backup(&vault, &bad).unwrap_err(),
            Error::OtherVault,
            "byte {at}"
        );
    }
    // Not a backup at all.
    assert_eq!(
        backup::header_len(b"Title,URL,Username,Password\r\n").unwrap_err(),
        Error::NotBackup
    );
    assert_eq!(
        u.open_backup(&vault, b"short").unwrap_err(),
        Error::NotBackup
    );
    // A later version.
    let mut later = good.clone();
    later[11] = 3;
    assert_eq!(
        u.open_backup(&vault, &later).unwrap_err(),
        Error::BackupVersion
    );
    // A length that does not match.
    assert_eq!(
        u.open_backup(&vault, &good[..good.len() - 1]).unwrap_err(),
        Error::NotBackup
    );
    let mut longer = good.clone();
    longer.push(0);
    assert_eq!(
        u.open_backup(&vault, &longer).unwrap_err(),
        Error::NotBackup
    );
    // Blob lists that are not blobs.
    for bad in [
        BackupBlob {
            id: "nope".into(),
            size: 1,
        },
        BackupBlob {
            id: "a".repeat(64),
            size: 0,
        },
        BackupBlob {
            id: "a".repeat(64),
            size: u64::MAX,
        },
    ] {
        assert!(u
            .backup_header(
                &vault,
                &ANY_P.with(|p| *p),
                &log,
                &[bad],
                true,
                1,
                &mut OsRng
            )
            .is_err());
    }
    let twice = BackupBlob {
        id: "a".repeat(64),
        size: 3,
    };
    assert!(u
        .backup_header(
            &vault,
            &ANY_P.with(|p| *p),
            &log,
            &[twice.clone(), twice],
            true,
            1,
            &mut OsRng
        )
        .is_err());
}

#[test]
fn files_can_be_left_out() {
    let (s, k) = dkg_k(&MEMBERS);
    let (vault, u) = create(&s, &k);
    let log = VaultLog::default();
    let head = u
        .backup_header(&vault, &ANY_P.with(|p| *p), &log, &[], false, 5, &mut OsRng)
        .unwrap();
    let opened = u.open_backup(&vault, &head).unwrap();
    assert!(!opened.with_files);
    assert!(opened.blobs.is_empty());
    assert_eq!(backup::read_blobs(&opened, &[]).unwrap().len(), 0);
}

/// A log beyond what a reader takes: the file it made said "backup saved"
/// and no version could restore it. (By hand: 2 GB of memory.)
#[test]
#[ignore = "takes 2 GB of memory"]
fn a_backup_too_large_to_restore_is_not_written() {
    let (s, k) = dkg_k(&MEMBERS);
    let (vault, u) = create(&s, &k);
    let mut log = VaultLog::default();
    log.add(&vec![7u8; 140 << 20]);
    match u.backup_header(&vault, &ANY_P.with(|p| *p), &log, &[], true, 1, &mut OsRng) {
        Err(e) => assert_eq!(e, Error::Malformed),
        Ok(head) => {
            let read = backup::header_len(&head);
            panic!("written, {} bytes, and reads as {read:?}", head.len());
        }
    }
}
