//! The reader says nothing about a picture, whatever is in the environment:
//! `VULTI_DEBUG` once made a shipped app print where in a picture its key is.

use std::process::Command;
use vulti_core::emergency::{gallery_picture, HiddenKey};

/// What the test below runs, in a process of its own.
#[test]
#[ignore]
fn read_one() {
    let (w, h) = (512, 512);
    HiddenKey::find(&gallery_picture(1, w, h), w, h);
}

#[test]
fn a_read_prints_nothing() {
    let out = Command::new(std::env::current_exe().expect("a path"))
        .args(["--exact", "read_one", "--ignored", "--nocapture"])
        .env("VULTI_DEBUG", "1")
        .output()
        .expect("runs");
    assert!(out.status.success());
    let said = String::from_utf8_lossy(&out.stderr);
    assert!(said.is_empty(), "{} bytes printed: {said}", said.len());
}
