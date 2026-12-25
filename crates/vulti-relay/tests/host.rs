//! The relay as a browser runs it, against an app played here.
#![cfg(all(unix, debug_assertions))]

use std::io::{Read, Write};
use std::os::unix::net::UnixListener;
use std::process::{Command, Stdio};

const MAX_FRAME: usize = 1 << 20;

fn frame(body: &[u8]) -> Vec<u8> {
    [&(body.len() as u32).to_ne_bytes(), body].concat()
}

fn read_frame(r: &mut impl Read) -> Option<Vec<u8>> {
    let mut n = [0; 4];
    r.read_exact(&mut n).ok()?;
    let mut body = vec![0; u32::from_ne_bytes(n) as usize];
    r.read_exact(&mut body).ok()?;
    Some(body)
}

/// All the relay writes for `input`, with an app that answers each message
/// with its length; and how many connections the app had.
fn relay(input: Vec<u8>) -> (Vec<String>, usize) {
    // Short: a socket's path has about 100 bytes at most.
    let socket = std::env::temp_dir().join(format!("vr-{}.sock", std::process::id()));
    let _ = std::fs::remove_file(&socket);
    let app = UnixListener::bind(&socket).unwrap();
    let mut child = Command::new(env!("CARGO_BIN_EXE_vulti-relay"))
        .arg("chrome-extension://x/")
        .env("VULTI_BROWSER_SOCKET", &socket)
        // Nothing to start, whatever is installed.
        .env("VULTI_APP", "/nonexistent")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    let mut to = child.stdin.take().unwrap();
    // The relay may stop reading before the end.
    let sender = std::thread::spawn(move || to.write_all(&input).is_ok());
    let server = std::thread::spawn(move || {
        let mut connections = 0;
        loop {
            let (mut c, _) = app.accept().unwrap();
            let mut messages = 0;
            while let Some(message) = read_frame(&mut c) {
                messages += 1;
                c.write_all(&frame(message.len().to_string().as_bytes()))
                    .unwrap();
            }
            // The test itself, at the end.
            if messages == 0 {
                return connections;
            }
            connections += 1;
        }
    });
    let mut out = child.stdout.take().unwrap();
    let mut replies = Vec::new();
    while let Some(reply) = read_frame(&mut out) {
        replies.push(String::from_utf8(reply).unwrap());
    }
    assert!(child.wait().unwrap().success());
    sender.join().unwrap();
    drop(std::os::unix::net::UnixStream::connect(&socket).unwrap());
    let connections = server.join().unwrap();
    std::fs::remove_file(&socket).unwrap();
    (replies, connections)
}

#[test]
fn a_message_too_long_is_refused_and_the_next_is_relayed() {
    let refused = r#"{"ok":false,"error":"Message too large"}"#;
    let input = [
        frame(&vec![b'x'; MAX_FRAME]),
        frame(&vec![b'x'; MAX_FRAME + 1]),
        frame(b"{}"),
        // The most Chrome sends in one message.
        frame(&vec![b'x'; 64 << 20]),
        frame(b"[1]"),
        // No frame at all: the relay ends.
        u32::MAX.to_ne_bytes().to_vec(),
        frame(b"[1,2]"),
    ]
    .concat();
    let (replies, connections) = relay(input);
    assert_eq!(replies, ["1048576", refused, "2", refused, "3"]);
    assert_eq!(connections, 1, "the app stays connected");

    // Cut short: nothing to answer.
    let input = [&frame(b"{}")[..], &(2u32 << 20).to_ne_bytes(), b"xx"].concat();
    assert_eq!(relay(input).0, ["2"]);
}
