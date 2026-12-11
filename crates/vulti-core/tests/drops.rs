//! Drop tickets (`drop.rs`).

use vulti_core::blob::{open_chunk, ChunkSealer, FileRef, CHUNK};
use vulti_core::drop::DropTicket;
use vulti_core::error::Error;
use vulti_core::quick::SoftwareDeviceKey;
use vulti_core::rng::OsRng;
use vulti_core::share::open_with_device;

fn ticket(name: &str, data: &[u8]) -> (Vec<u8>, DropTicket) {
    let mut sealer = ChunkSealer::new(&mut OsRng);
    let chunk = sealer.seal(data, true).unwrap();
    let done = sealer.finish().unwrap();
    let file = FileRef {
        name: name.into(),
        mime: "video/quicktime".into(),
        size: done.size,
        blob: done.blob_id,
        key: done.key,
        chunk: CHUNK as u32,
        ..FileRef::default()
    };
    (
        chunk,
        DropTicket {
            file,
            from: "dev@mbp".into(),
            at: 1_800_000_000,
        },
    )
}

#[test]
fn a_ticket_opens_only_on_the_device_it_was_sealed_to() {
    let phone = SoftwareDeviceKey::generate(&mut OsRng);
    let public = phone.public_key().unwrap();
    let (chunk, t) = ticket("film.mov", b"moving pictures");
    // Sealing takes the public key only: a locked device can drop.
    let sealed = t.seal(&public, &mut OsRng).unwrap();
    assert!(!sealed.windows(8).any(|w| w == b"film.mov"));

    let got = DropTicket::open(&phone, &public, &t.file.blob, &sealed).unwrap();
    assert_eq!(got, t);
    assert_eq!(open_chunk(&got.file, 0, &chunk).unwrap(), b"moving pictures");

    let other = SoftwareDeviceKey::generate(&mut OsRng);
    assert!(DropTicket::open(&other, &other.public_key().unwrap(), &t.file.blob, &sealed).is_err());
    // Not a share package or a note, and not another drop's ticket.
    assert!(open_with_device(&phone, &public, &sealed).is_err());
    let (_, t2) = ticket("other.mov", b"x");
    assert_eq!(
        DropTicket::open(&phone, &public, &t2.file.blob, &sealed),
        Err(Error::Malformed)
    );
}

#[test]
fn a_ticket_hides_the_length_of_the_name_and_takes_chunked_files_only() {
    let phone = SoftwareDeviceKey::generate(&mut OsRng);
    let public = phone.public_key().unwrap();
    let (_, short) = ticket("a", b"x");
    let (_, long) = ticket(&"long name ".repeat(12), b"x");
    assert_eq!(
        short.seal(&public, &mut OsRng).unwrap().len(),
        long.seal(&public, &mut OsRng).unwrap().len()
    );

    let mut whole = short.clone();
    whole.file.chunk = 0;
    assert_eq!(whole.seal(&public, &mut OsRng), Err(Error::Malformed));
    let mut bad_id = short.clone();
    bad_id.file.blob = "../../etc/passwd".into();
    assert_eq!(bad_id.seal(&public, &mut OsRng), Err(Error::Malformed));
    let mut bad_key = short;
    bad_key.file.key = "zz".into();
    assert_eq!(bad_key.seal(&public, &mut OsRng), Err(Error::Malformed));
}
