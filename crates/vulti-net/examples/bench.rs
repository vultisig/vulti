//! Times the library by itself. Two forms:
//!
//!   bench self [--relay-only] [runs]
//!       a host and a guest in this process, each a fresh start per run
//!   bench host [--relay-only]
//!       prints an address and echoes whatever QR connections send
//!   bench dial <address> [--relay-only] [runs]
//!       a fresh guest per run against a running host
//!
//! Each run prints, in milliseconds: the start until the device has an
//! address (its relay answered), the dial until the stream is open, and
//! the first round trip of a 200-byte frame; then whether the path became
//! direct within 5 seconds.

use std::{
    thread,
    time::{Duration, Instant},
};

use vulti_net::{key_generate, Conn, Kind, Node, Options};

fn ms(t: Instant) -> u128 {
    t.elapsed().as_millis()
}

fn echo(conn: Conn) {
    let mut buf = [0u8; 4096];
    while let Ok(n) = conn.read(&mut buf, Duration::from_secs(30)) {
        if n == 0 || conn.write(&buf[..n]).is_err() {
            break;
        }
    }
}

fn host(options: Options) -> (std::sync::Arc<Node>, String) {
    let t = Instant::now();
    let node = std::sync::Arc::new(Node::start(&key_generate(), options).expect("host start"));
    let address = node.address(Duration::from_secs(20)).expect("host has no relay");
    let relay = address.split_once(',').map_or("", |p| p.1);
    eprintln!("host address after {} ms ({} characters), relay {relay}", ms(t), address.len());
    let accepting = node.clone();
    thread::spawn(move || loop {
        if let Some(conn) = accepting.accept(Kind::Qr, Duration::from_secs(3600)) {
            thread::spawn(move || echo(conn));
        }
    });
    (node, address)
}

fn dial(address: &str, options: Options, runs: usize) {
    println!("run  address_ms  dial_ms  round_trip_ms  second_ms  direct_after");
    for run in 1..=runs {
        let t = Instant::now();
        let node = Node::start(&key_generate(), options).expect("guest start");
        // A guest needs no address of its own to dial, but tailcat's
        // numbers include its server start, so this is timed too.
        // `--cold` dials at once instead: what a guest that has just
        // scanned a code would do.
        let cold = std::env::args().any(|a| a == "--cold");
        let own = if cold { None } else { node.address(Duration::from_secs(20)).map(|_| ms(t)) };
        let start = t;
        let t = Instant::now();
        let conn = match node.dial(address, Kind::Qr, Duration::from_secs(25), None) {
            Ok(c) => c,
            Err(e) => {
                println!("{run:>3}  dial failed: {e}");
                node.close();
                continue;
            }
        };
        let dial_ms = ms(t);
        let frame = [7u8; 200];
        let mut back = [0u8; 200];
        let round = |conn: &Conn, back: &mut [u8; 200]| {
            let t = Instant::now();
            conn.write(&frame).expect("write");
            let mut got = 0;
            while got < back.len() {
                got += conn.read(&mut back[got..], Duration::from_secs(10)).expect("read");
            }
            ms(t)
        };
        let first = round(&conn, &mut back);
        if cold {
            println!("{run:>3}  start to first answer: {} ms", ms(start));
        }
        let second = round(&conn, &mut back);
        assert_eq!(frame, back);
        let t = Instant::now();
        let mut direct = None;
        while t.elapsed() < Duration::from_secs(5) {
            if conn.is_direct() {
                direct = Some(ms(t));
                break;
            }
            thread::sleep(Duration::from_millis(50));
        }
        println!(
            "{run:>3}  {:>10}  {dial_ms:>7}  {first:>13}  {second:>9}  {}",
            own.map_or("none".into(), |m| m.to_string()),
            direct.map_or("relay".into(), |m| format!("{m} ms")),
        );
        conn.close_write();
        drop(conn);
        node.close();
    }
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let options = Options { relay_only: args.iter().any(|a| a == "--relay-only") };
    let plain: Vec<&String> = args.iter().filter(|a| !a.starts_with("--")).collect();
    let runs = |i: usize| plain.get(i).and_then(|s| s.parse().ok()).unwrap_or(5);
    match plain.first().map(|s| s.as_str()) {
        Some("self") => {
            let (_node, address) = host(options);
            dial(&address, options, runs(1));
        }
        Some("host") => {
            let (_node, address) = host(options);
            println!("{address}");
            thread::park();
        }
        Some("dial") => dial(plain.get(1).expect("address"), options, runs(2)),
        _ => eprintln!("usage: bench self|host|dial <address> [--relay-only] [runs]"),
    }
}
