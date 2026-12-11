//! Files sealed in chunks (`blob.rs`).

use vulti_core::blob::{
    check_chunk, check_chunk_list, chunk_count, chunk_offset, is_blob_id, open_chunk, open_file,
    sealed_chunk_len, ChunkSealer, FileRef, CHUNK,
};
use vulti_core::error::Error;
use vulti_core::rng::OsRng;

/// Seals `data` and returns the sealed chunks, the list and the entry's file.
fn sealed(data: &[u8]) -> (Vec<Vec<u8>>, Vec<u8>, FileRef) {
    let mut sealer = ChunkSealer::new(&mut OsRng);
    let parts: Vec<&[u8]> = if data.is_empty() {
        vec![data]
    } else {
        data.chunks(CHUNK).collect()
    };
    let chunks: Vec<Vec<u8>> = parts
        .iter()
        .enumerate()
        .map(|(i, p)| sealer.seal(p, i + 1 == parts.len()).unwrap())
        .collect();
    let done = sealer.finish().unwrap();
    let file = FileRef {
        label: "film".into(),
        name: "film.mov".into(),
        size: done.size,
        blob: done.blob_id,
        key: done.key,
        chunk: CHUNK as u32,
        ..FileRef::default()
    };
    (chunks, done.list, file)
}

fn bytes(n: usize) -> Vec<u8> {
    (0..n).map(|i| (i * 31 % 251) as u8).collect()
}

#[test]
fn any_chunk_is_checked_and_opened_alone() {
    let data = bytes(2 * CHUNK + 1000);
    let (chunks, list, file) = sealed(&data);
    assert_eq!(chunks.len(), 3);
    assert_eq!(chunk_count(file.size), 3);
    assert!(is_blob_id(&file.blob));
    assert!(check_chunk_list(&file.blob, file.size, &list));

    // The last chunk first: no other chunk is needed to check or read it.
    for i in [2u64, 0, 1] {
        let c = &chunks[i as usize];
        assert_eq!(sealed_chunk_len(file.size, i), Some(c.len()));
        assert!(check_chunk(&list, file.size, i, c));
        let from = i as usize * CHUNK;
        let to = (from + CHUNK).min(data.len());
        assert_eq!(open_chunk(&file, i, c).unwrap(), &data[from..to]);
    }
    assert_eq!(chunk_offset(2), 2 * (CHUNK as u64 + 16));
    assert_eq!(sealed_chunk_len(file.size, 3), None);
    assert!(!chunks.concat().windows(8).any(|w| w == &data[..8]));
}

#[test]
fn a_wrong_list_or_chunk_is_refused_without_the_key() {
    let (chunks, list, file) = sealed(&bytes(CHUNK + 5));
    let mut bad_list = list.clone();
    bad_list[0] ^= 1;
    assert!(!check_chunk_list(&file.blob, file.size, &bad_list));
    assert!(!check_chunk_list(&file.blob, file.size + 1, &list));
    assert!(!check_chunk_list(&file.blob, file.size, &list[..32]));

    let mut bad = chunks[0].clone();
    bad[7] ^= 1;
    assert!(!check_chunk(&list, file.size, 0, &bad));
    // A chunk in another chunk's place, a short one, and one past the end.
    assert!(!check_chunk(&list, file.size, 1, &chunks[0]));
    assert!(!check_chunk(&list, file.size, 0, &chunks[0][..100]));
    assert!(!check_chunk(&list, file.size, 2, &chunks[1]));
}

#[test]
fn a_chunk_opens_only_at_its_place_in_its_own_file() {
    let data = bytes(3 * CHUNK);
    let (chunks, _, file) = sealed(&data);
    assert_eq!(chunks.len(), 3, "a full last chunk adds no empty one");
    assert_eq!(open_chunk(&file, 1, &chunks[0]), Err(Error::Decrypt));
    let mut bad = chunks[1].clone();
    *bad.last_mut().unwrap() ^= 1;
    assert_eq!(open_chunk(&file, 1, &bad), Err(Error::Decrypt));

    // Cut short at a chunk boundary: the entry then says two chunks, and
    // the second was not sealed as the last.
    let cut = FileRef {
        size: 2 * CHUNK as u64,
        ..file.clone()
    };
    assert_eq!(open_chunk(&cut, 1, &chunks[1]), Err(Error::Decrypt));
    assert!(open_chunk(&cut, 0, &chunks[0]).is_ok());

    // Another file's chunk, and an entry that is not chunked.
    let (other, _, _) = sealed(&data);
    assert_eq!(open_chunk(&file, 0, &other[0]), Err(Error::Decrypt));
    let whole = FileRef {
        chunk: 0,
        ..file.clone()
    };
    assert_eq!(open_chunk(&whole, 0, &chunks[0]), Err(Error::Decrypt));
    assert_eq!(open_file(&file, &chunks.concat()), Err(Error::Decrypt));
}

#[test]
fn the_sealer_takes_chunks_only_in_their_shape() {
    let (chunks, list, file) = sealed(&[]);
    assert_eq!((chunks.len(), chunks[0].len(), list.len()), (1, 16, 32));
    assert_eq!(open_chunk(&file, 0, &chunks[0]).unwrap(), b"");

    let mut s = ChunkSealer::new(&mut OsRng);
    assert_eq!(s.seal(&bytes(10), false), Err(Error::Malformed));
    assert_eq!(s.seal(&bytes(CHUNK + 1), true), Err(Error::Malformed));
    s.seal(&bytes(CHUNK), false).unwrap();
    assert_eq!(s.seal(&[], true), Err(Error::Malformed));
    s.seal(&bytes(1), true).unwrap();
    assert_eq!(s.seal(&bytes(1), true), Err(Error::Malformed));
    assert!(ChunkSealer::new(&mut OsRng).finish().is_err());
}

#[test]
fn an_entry_without_the_field_is_one_piece() {
    let old = r#"{"label":"a","name":"a.pdf","mime":"","size":1,"blob":"00","key":"00"}"#;
    let f: FileRef = serde_json::from_str(old).unwrap();
    assert_eq!(f.chunk, 0);
    assert!(!serde_json::to_string(&f).unwrap().contains("chunk"));
    let (_, _, file) = sealed(b"x");
    let back: FileRef = serde_json::from_str(&serde_json::to_string(&file).unwrap()).unwrap();
    assert_eq!(back, file);
}
