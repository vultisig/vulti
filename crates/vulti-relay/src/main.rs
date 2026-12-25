//! vulti-relay: the browser's native-messaging host for the Vulti desktop
//! app (Windows, Linux), like `apple/NativeHost/main.swift` on the Mac. It
//! holds no keys and makes no decisions, and wipes each message from its memory
//! once it is relayed: it relays each frame from the
//! browser (stdin) to the running app over a Unix domain socket, and the
//! app's reply back (stdout), starting the app first if it is not running.
//!
//! `vulti-relay mcp` is the local agent's MCP server (docs/SPEC.md 6.22), as
//! `apple/MCP/main.swift` on the Mac: an MCP client starts it over stdio,
//! each JSON-RPC line goes to the app as one frame over `agent.sock` (beside
//! `browser.sock`), and the app's reply frame comes back as one line; an
//! empty reply (a notification's) writes nothing. A line over 1 MiB is refused
//! with an error, and the next one is read as usual. Lines and replies are
//! bytes to the relay: whether they are UTF-8 is the app's to say. It starts
//! the app too.
//!
//! Otherwise arguments are not read. Chrome passes the caller's origin
//! (`chrome-extension://<id>/`, plus `--parent-window=<n>` on Windows);
//! Firefox passes this host's manifest path and the add-on id. Neither is a
//! check: any local program can start the relay with any arguments. Which
//! extension may start it is the browser's check, against the registered
//! manifest (`allowed_origins` for Chromium browsers, `allowed_extensions`
//! for Firefox: the desktop app's NativeHost.kt). The socket is this
//! account's only (the app's BrowserBridge and PeerCheck).
//!
//! Frames, both sides: a 4-byte length in native byte order, then that many
//! bytes of UTF-8 JSON, at most 1 MiB (docs/SPEC.md 8.4). A longer one from the
//! browser is refused, and the next one is read as usual.
//!
//! The socket (the app's `Platform.browserSocket`):
//! - Linux: `$XDG_RUNTIME_DIR/vulti/browser.sock`; without XDG_RUNTIME_DIR,
//!   `browser.sock` in the app's data folder (`$XDG_DATA_HOME/vulti`, else
//!   `~/.local/share/vulti`).
//! - Windows: `%LOCALAPPDATA%\Vulti\browser.sock` (AF_UNIX, Windows 10 1803+).
//! - macOS (development only): `~/Library/Application Support/Vulti-Desktop/browser.sock`.
//! - Debug builds only: `VULTI_BROWSER_SOCKET` overrides it (tests).
//!
//! Starting the app: the relay ships inside the app's resources folder
//! (jpackage: `<install>/lib/app/resources` on Linux, `<install>\app\resources`
//! on Windows). It looks in its own folder and up to four folders above it
//! for the launcher: `bin/Vulti` or `Vulti` (Linux), `Vulti.exe` (Windows).
//! Debug builds only: `VULTI_APP` names the launcher instead. Then it retries
//! the socket for up to 20 seconds.

mod json;
mod lines;

use std::fs::File;
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::thread::sleep;
use std::time::{Duration, Instant};

use lines::{Got, Lines};
use zeroize::Zeroizing;

/// A message, wiped when it is dropped.
type Bytes = Zeroizing<Vec<u8>>;

#[cfg(unix)]
use std::os::unix::net::UnixStream;
#[cfg(windows)]
use uds_windows::UnixStream;

const MAX_FRAME: usize = 1 << 20;
/// The most Chrome sends to a native host in one message: a longer length is no frame.
const MAX_CHROME: usize = 64 << 20;
const START_WAIT: Duration = Duration::from_secs(20);

/// Reads a frame's length; `Ok(None)` at a clean end of input.
fn read_length(r: &mut impl Read) -> io::Result<Option<usize>> {
    let mut header = [0u8; 4];
    let mut got = 0;
    while got < 4 {
        match r.read(&mut header[got..]) {
            Ok(0) if got == 0 => return Ok(None),
            Ok(0) => return Err(io::ErrorKind::UnexpectedEof.into()),
            Ok(n) => got += n,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
            Err(e) => return Err(e),
        }
    }
    Ok(Some(u32::from_ne_bytes(header) as usize))
}

/// Reads the `n` bytes of a frame. It has room for a newline after it: memory
/// that grows leaves a copy behind.
fn read_body(r: &mut impl Read, n: usize) -> io::Result<Bytes> {
    if n > MAX_FRAME {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "frame too large",
        ));
    }
    let mut body = Zeroizing::new(Vec::with_capacity(n + 1));
    body.resize(n, 0);
    r.read_exact(&mut body)?;
    Ok(body)
}

/// Reads one frame; `Ok(None)` at a clean end of input.
fn read_frame(r: &mut impl Read) -> io::Result<Option<Bytes>> {
    match read_length(r)? {
        Some(n) => read_body(r, n).map(Some),
        None => Ok(None),
    }
}

/// Reads the `left` bytes of a frame too long to keep, so that the one after it is found.
fn skip_body(r: &mut impl Read, mut left: usize) -> io::Result<()> {
    let mut piece = Zeroizing::new(vec![0u8; 1 << 16]);
    while left > 0 {
        let n = left.min(piece.len());
        r.read_exact(&mut piece[..n])?;
        left -= n;
    }
    Ok(())
}

fn write_frame(w: &mut impl Write, body: &[u8]) -> io::Result<()> {
    if body.len() > MAX_FRAME {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "frame too large",
        ));
    }
    w.write_all(&(body.len() as u32).to_ne_bytes())?;
    w.write_all(body)?;
    w.flush()
}

/// `{"ok":false,"error":...}`; the messages are fixed strings without quotes.
fn failure(message: &str) -> Bytes {
    Zeroizing::new(format!("{{\"ok\":false,\"error\":\"{message}\"}}").into_bytes())
}

fn env_path(name: &str) -> Option<PathBuf> {
    std::env::var_os(name)
        .filter(|v| !v.is_empty())
        .map(PathBuf::from)
}

fn socket_path() -> Option<PathBuf> {
    #[cfg(debug_assertions)]
    if let Some(p) = env_path("VULTI_BROWSER_SOCKET") {
        return Some(p);
    }
    default_socket_path()
}

#[cfg(target_os = "linux")]
fn default_socket_path() -> Option<PathBuf> {
    if let Some(run) = env_path("XDG_RUNTIME_DIR") {
        return Some(run.join("vulti").join("browser.sock"));
    }
    let data = env_path("XDG_DATA_HOME")
        .or_else(|| env_path("HOME").map(|h| h.join(".local").join("share")))?;
    Some(data.join("vulti").join("browser.sock"))
}

#[cfg(windows)]
fn default_socket_path() -> Option<PathBuf> {
    Some(env_path("LOCALAPPDATA")?.join("Vulti").join("browser.sock"))
}

#[cfg(target_os = "macos")]
fn default_socket_path() -> Option<PathBuf> {
    Some(env_path("HOME")?.join("Library/Application Support/Vulti-Desktop/browser.sock"))
}

#[cfg(not(any(target_os = "linux", target_os = "macos", windows)))]
fn default_socket_path() -> Option<PathBuf> {
    None
}

/// The app's launcher near this executable (see the module comment).
fn launcher() -> Option<PathBuf> {
    #[cfg(debug_assertions)]
    if let Some(p) = env_path("VULTI_APP") {
        return Some(p);
    }
    let exe = std::env::current_exe().ok()?.canonicalize().ok()?;
    let names: &[&str] = if cfg!(windows) {
        &["Vulti.exe"]
    } else {
        &["bin/Vulti", "Vulti"]
    };
    let mut dir: Option<&Path> = exe.parent();
    for _ in 0..5 {
        let d = dir?;
        for n in names {
            let candidate = d.join(n);
            if candidate.is_file() && candidate != exe {
                return Some(candidate);
            }
        }
        dir = d.parent();
    }
    None
}

/// Starts the app in the background, detached from the browser.
fn start_app(app: &Path) -> bool {
    let mut cmd = Command::new(app);
    cmd.stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    #[cfg(unix)]
    {
        use std::os::unix::process::CommandExt;
        // Its own process group, so the browser closing this host does not take the app with it.
        cmd.process_group(0);
    }
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const DETACHED_PROCESS: u32 = 0x0000_0008;
        const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
        const CREATE_BREAKAWAY_FROM_JOB: u32 = 0x0100_0000;
        // Chrome and Firefox run native hosts in a job object that is closed with
        // them: break away from it where the job allows that (Firefox's sets
        // JOB_OBJECT_LIMIT_BREAKAWAY_OK, subprocess_worker_win.js), else start inside it.
        cmd.creation_flags(DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP | CREATE_BREAKAWAY_FROM_JOB);
        if cmd.spawn().is_ok() {
            return true;
        }
        cmd.creation_flags(DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP);
    }
    cmd.spawn().is_ok()
}

/// Connects to the app, starting it if needed.
/// The extension asks for an agent fill on every page with a password
/// field (docs/SPEC.md 6.22): never a reason to start the app. A plain
/// byte search (the relay parses no JSON); it only decides whether to start
/// the app, which the app's answer does not depend on.
fn starts_app(message: &[u8]) -> bool {
    // Nor does the popup's poll for a member's asked code (6.30): the ask
    // itself was made with the app running.
    let has = |needle: &[u8]| message.windows(needle.len()).any(|w| w == needle);
    !has(br#""type":"agent-"#) && !has(br#""type":"code-ask-status""#)
}

/// The agent's socket: `agent.sock` beside the browser's (debug builds: `VULTI_AGENT_SOCKET`).
fn agent_socket_path() -> Option<PathBuf> {
    #[cfg(debug_assertions)]
    if let Some(p) = env_path("VULTI_AGENT_SOCKET") {
        return Some(p);
    }
    Some(default_socket_path()?.with_file_name("agent.sock"))
}

fn connect_to_app(start: bool) -> Option<UnixStream> {
    connect_or_start(socket_path()?, start)
}

fn connect_or_start(path: PathBuf, start: bool) -> Option<UnixStream> {
    if let Ok(s) = UnixStream::connect(&path) {
        return Some(s);
    }
    if !start {
        return None;
    }
    let app = launcher()?;
    if !start_app(&app) {
        return None;
    }
    let deadline = Instant::now() + START_WAIT;
    while Instant::now() < deadline {
        sleep(Duration::from_millis(200));
        if let Ok(s) = UnixStream::connect(&path) {
            return Some(s);
        }
    }
    None
}

/// `message` is one of the relay's own, without quotes.
fn mcp_error(id: &str, code: i32, message: &str) -> Bytes {
    let parts = [
        r#"{"jsonrpc":"2.0","id":"#,
        id,
        r#","error":{"code":"#,
        &code.to_string(),
        r#","message":""#,
        message,
        r#""}}"#,
    ];
    // Room for all of it, as in `read_frame`.
    let room = parts.iter().map(|p| p.len()).sum::<usize>() + 1;
    let mut error = Zeroizing::new(Vec::with_capacity(room));
    parts
        .iter()
        .for_each(|p| error.extend_from_slice(p.as_bytes()));
    error
}

/// A JSON-RPC error for request `line`, or `None` for a notification.
fn mcp_failure(line: &[u8], message: &str) -> Option<Bytes> {
    Some(mcp_error(json::request_id(line)?, -32000, message))
}

/// The refusal of a line over 1 MiB, as vulti-mcp on the Mac words it: by its
/// id wherever in the line that is, null when it has none.
fn mcp_too_long(id: Option<&str>) -> Bytes {
    let id = id.unwrap_or("null");
    mcp_error(id, -32600, "Message too large: 1 MiB at most")
}

/// `text` as a line of its own, in one piece.
fn write_line(out: &mut impl Write, mut text: Bytes) -> io::Result<()> {
    text.push(b'\n');
    out.write_all(&text)?;
    out.flush()
}

/// Told to the client after the first message on a later connection to the
/// app (it relaunched, maybe updated, with new tools): it reads the list
/// again. Not after `initialize`, which a new client sends first.
const LIST_CHANGED: &str = r#"{"jsonrpc":"2.0","method":"notifications/tools/list_changed"}"#;

fn list_changed() -> Bytes {
    Zeroizing::new(LIST_CHANGED.into())
}

/// A line of nothing: not a message.
fn is_blank(line: &[u8]) -> bool {
    line.iter().all(|c| matches!(c, b' ' | b'\t' | b'\r'))
}

/// `vulti-relay mcp`: lines from the MCP client to the app's agent socket, replies back as lines.
fn mcp(input: impl Read, mut out: impl Write, mut connect: impl FnMut() -> Option<UnixStream>) {
    let mut app: Option<UnixStream> = None;
    let mut connections = 0u32;
    let mut lines = Lines::new(input);
    loop {
        let line = match lines.read() {
            Got::Line(line) => line,
            // Not the app's to answer, and no reason to leave it.
            Got::TooLong(line) => {
                if write_line(&mut out, mcp_too_long(line.id())).is_err() {
                    return;
                }
                continue;
            }
            Got::End => return,
        };
        if is_blank(line) {
            continue;
        }
        let mut again = false;
        if app.is_none() {
            app = connect();
            if app.is_some() {
                connections += 1;
                again = connections > 1;
            }
        }
        let reply = match app.as_mut() {
            None => mcp_failure(line, "The Vulti app did not start"),
            Some(s) => match write_frame(s, line).and_then(|_| read_frame(s)) {
                Ok(Some(reply)) if reply.is_empty() => None,
                Ok(Some(reply)) => Some(reply),
                _ => {
                    app = None;
                    mcp_failure(line, "The Vulti app closed")
                }
            },
        };
        let told = again && app.is_some() && !json::is_member(line, "method", "initialize");
        for r in reply.into_iter().chain(told.then(list_changed)) {
            if write_line(&mut out, r).is_err() {
                return;
            }
        }
    }
}

/// Stdin and stdout with no memory of their own between: std's keep what went
/// through them, and nothing can wipe that.
#[cfg(unix)]
fn stdio() -> io::Result<(File, File)> {
    use std::os::fd::AsFd;
    Ok((
        io::stdin().as_fd().try_clone_to_owned()?.into(),
        io::stdout().as_fd().try_clone_to_owned()?.into(),
    ))
}

#[cfg(windows)]
fn stdio() -> io::Result<(File, File)> {
    use std::os::windows::io::AsHandle;
    Ok((
        io::stdin().as_handle().try_clone_to_owned()?.into(),
        io::stdout().as_handle().try_clone_to_owned()?.into(),
    ))
}

fn main() {
    let Ok((mut stdin, mut stdout)) = stdio() else {
        return;
    };
    if std::env::args().nth(1).as_deref() == Some("mcp") {
        mcp(stdin, stdout, || {
            connect_or_start(agent_socket_path()?, true)
        });
        return;
    }
    let mut app: Option<UnixStream> = None;
    // Stops when the browser closes the pipe or sends something that is not a frame.
    while let Ok(Some(n)) = read_length(&mut stdin) {
        if n > MAX_FRAME && n <= MAX_CHROME {
            // Not the app's to answer, and no reason to leave it.
            if skip_body(&mut stdin, n).is_err()
                || write_frame(&mut stdout, &failure("Message too large")).is_err()
            {
                break;
            }
            continue;
        }
        let Ok(message) = read_body(&mut stdin, n) else {
            break;
        };
        if app.is_none() {
            app = connect_to_app(starts_app(&message));
        }
        let reply = match app.as_mut() {
            None => failure("Vulti app did not start"),
            Some(s) => match write_frame(s, &message).and_then(|_| read_frame(s)) {
                Ok(Some(reply)) => reply,
                _ => {
                    app = None;
                    failure("Vulti app closed")
                }
            },
        };
        if write_frame(&mut stdout, &reply).is_err() {
            break;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// What this thread has allocated: how much at once, at most, and what
    /// it gave back with `SECRET` still in it.
    mod memory {
        use std::alloc::{GlobalAlloc, Layout, System};
        use std::cell::Cell;

        thread_local! {
            static NOW: Cell<isize> = const { Cell::new(0) };
            static MOST: Cell<isize> = const { Cell::new(0) };
            static LEFT: Cell<Option<usize>> = const { Cell::new(None) };
        }

        pub const SECRET: &str = "hunter2-hunter2";

        struct Watched;

        // SAFETY: the system's allocator does it all; the counts are plain cells.
        unsafe impl GlobalAlloc for Watched {
            unsafe fn alloc(&self, l: Layout) -> *mut u8 {
                NOW.set(NOW.get() + l.size() as isize);
                MOST.set(MOST.get().max(NOW.get()));
                // Zeroed, so that `dealloc` may read all of it.
                unsafe { System.alloc_zeroed(l) }
            }
            unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
                NOW.set(NOW.get() - l.size() as isize);
                if let Some(left) = LEFT.get() {
                    let was = unsafe { std::slice::from_raw_parts(p, l.size()) };
                    let has = was.windows(SECRET.len()).any(|w| w == SECRET.as_bytes());
                    LEFT.set(Some(left + has as usize));
                }
                unsafe { System.dealloc(p, l) }
            }
        }

        #[global_allocator]
        static WATCHED: Watched = Watched;

        /// How many pieces of memory were given back with the secret in them while `f` ran.
        pub fn left(f: impl FnOnce()) -> usize {
            LEFT.set(Some(0));
            f();
            LEFT.take().unwrap()
        }

        /// The most that was allocated at once while `f` ran, beyond what was before.
        pub fn most(f: impl FnOnce()) -> usize {
            let before = NOW.get();
            MOST.set(before);
            f();
            (MOST.get() - before) as usize
        }
    }

    #[test]
    fn a_line_of_any_length_takes_no_more_memory_than_one_that_fits() {
        let long = |start: &'static str, end: &'static str| {
            start
                .as_bytes()
                .chain(io::repeat(b'x').take(64 << 20))
                .chain(end.as_bytes())
        };
        let input = long(r#"{"p":""#, "\",\"id\":7}\n")
            .chain(long(r#"{"id":"a","p":""#, "\"}\n"))
            .chain(&b"{\"id\":8}"[..]);
        let mut out = Vec::with_capacity(4096);
        let most = memory::most(|| mcp(input, &mut out, || None));
        let ids: Vec<_> = String::from_utf8(out)
            .unwrap()
            .lines()
            .map(|l| json::request_id(l.as_bytes()).unwrap().to_owned())
            .collect();
        assert_eq!(ids, ["7", "\"a\"", "8"]);
        assert!(most < MAX_FRAME + (256 << 10), "{most} bytes");
    }

    #[test]
    fn agent_fills_never_start_the_app() {
        assert!(!starts_app(
            br#"{"type":"agent-fill","host":"example.com"}"#
        ));
        assert!(!starts_app(br#"{"type":"agent-filled","rotation":"r"}"#));
        // Which hosts are one site: asked as pages load.
        assert!(!starts_app(
            br#"{"type":"agent-sites","hosts":["a.b.com"]}"#
        ));
        assert!(starts_app(br#"{"type":"query","host":"example.com"}"#));
        assert!(starts_app(br#"{"type":"status"}"#));
    }

    #[test]
    fn frames_round_trip_in_native_order() {
        let mut buf = Vec::new();
        write_frame(&mut buf, b"{\"type\":\"status\"}").unwrap();
        assert_eq!(&buf[..4], &17u32.to_ne_bytes());
        let mut r = &buf[..];
        assert_eq!(
            read_frame(&mut r).unwrap().unwrap()[..],
            b"{\"type\":\"status\"}"[..]
        );
        assert!(read_frame(&mut r).unwrap().is_none());
    }

    #[test]
    fn oversized_and_cut_frames_are_refused() {
        let big = ((MAX_FRAME + 1) as u32).to_ne_bytes();
        assert!(read_frame(&mut &big[..]).is_err());
        let cut = [5u8, 0, 0, 0, b'{'];
        assert!(read_frame(&mut &cut[..]).is_err());
        assert!(write_frame(&mut Vec::new(), &vec![0u8; MAX_FRAME + 1]).is_err());
    }

    #[test]
    fn mcp_failures_answer_requests_only() {
        let e: serde_json::Value = serde_json::from_slice(
            &mcp_failure(
                br#"{"jsonrpc":"2.0","id":7,"method":"tools/list"}"#,
                "The Vulti app did not start",
            )
            .unwrap(),
        )
        .unwrap();
        assert_eq!(
            e,
            serde_json::json!({"jsonrpc": "2.0", "id": 7, "error": {"code": -32000, "message": "The Vulti app did not start"}})
        );
        assert!(mcp_failure(
            br#"{"jsonrpc":"2.0","method":"notifications/initialized"}"#,
            "x"
        )
        .is_none());
        assert!(mcp_failure(b"not json", "x").is_none());
    }

    #[test]
    fn mcp_failures_echo_the_id_as_sent() {
        for id in [
            "-1e999",
            "123456789012345678901234567890",
            "0.1000",
            r#""a\u0041""#,
            "[1, 2]",
        ] {
            let e =
                mcp_failure(format!(r#"{{"method":"x","id": {id} }}"#).as_bytes(), "x").unwrap();
            assert!(
                e.starts_with(format!(r#"{{"jsonrpc":"2.0","id":{id},"#).as_bytes()),
                "{id}"
            );
        }
    }

    #[test]
    fn mcp_with_no_app_answers_each_request_with_an_error() {
        let input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}\n\n{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n";
        let mut out = Vec::new();
        mcp(input.as_bytes(), &mut out, || None);
        let text = String::from_utf8(out).unwrap();
        assert_eq!(text.lines().count(), 1);
        assert!(text.contains("\"id\":1") && text.contains("did not start"));
    }

    #[cfg(unix)]
    #[test]
    fn mcp_lines_go_as_frames_and_replies_come_back_as_lines() {
        let (mut app, relay) = UnixStream::pair().unwrap();
        let server = std::thread::spawn(move || {
            let first = read_frame(&mut app).unwrap().unwrap();
            assert_eq!(first[..], br#"{"id":1,"method":"ping"}"#[..]);
            write_frame(&mut app, br#"{"id":1,"result":{}}"#).unwrap();
            let second = read_frame(&mut app).unwrap().unwrap();
            assert_eq!(second[..], br#"{"method":"notifications/initialized"}"#[..]);
            write_frame(&mut app, b"").unwrap();
        });
        let mut relay = Some(relay);
        let mut out = Vec::new();
        mcp(
            "{\"id\":1,\"method\":\"ping\"}\n{\"method\":\"notifications/initialized\"}\n"
                .as_bytes(),
            &mut out,
            || relay.take(),
        );
        server.join().unwrap();
        assert_eq!(
            String::from_utf8(out).unwrap(),
            "{\"id\":1,\"result\":{}}\n"
        );
    }

    #[cfg(unix)]
    #[test]
    fn a_line_too_long_is_refused_by_its_id_and_the_app_stays() {
        let long = |start: &str, end: &str, n: usize| {
            format!("{start}{}{end}", "x".repeat(n - start.len() - end.len()))
        };
        let most = long(r#"{"p":""#, r#"","id":1}"#, MAX_FRAME);
        let input = [
            most.clone(),
            long(r#"{"p":""#, r#"","id":2.50}"#, MAX_FRAME + 1),
            long(r#"{"p":""#, r#"","x":{"id":3}}"#, MAX_FRAME + 1),
            long("", "", MAX_FRAME + 1),
            r#"{"id":4}"#.to_owned(),
        ]
        .join("\r\n");
        let (mut app, relay) = UnixStream::pair().unwrap();
        let server = std::thread::spawn(move || {
            assert_eq!(read_frame(&mut app).unwrap().unwrap()[..], *most.as_bytes());
            write_frame(&mut app, b"first").unwrap();
            // The next frame on the same connection is the next line that fits.
            let next = read_frame(&mut app).unwrap();
            write_frame(&mut app, b"last").ok();
            next
        });
        let mut relay = Some(relay);
        let mut out = Vec::new();
        mcp(input.as_bytes(), &mut out, || relay.take());
        assert_eq!(server.join().unwrap().unwrap()[..], br#"{"id":4}"#[..]);
        let refused = |id: &str| {
            format!(
                r#"{{"jsonrpc":"2.0","id":{id},"error":{{"code":-32600,"message":"Message too large: 1 MiB at most"}}}}"#
            )
        };
        let text = String::from_utf8(out).unwrap();
        assert_eq!(
            text.lines().collect::<Vec<_>>(),
            [
                "first",
                &refused("2.50"),
                &refused("null"),
                &refused("null"),
                "last"
            ]
        );
    }

    #[cfg(unix)]
    #[test]
    fn nothing_relayed_is_left_in_memory_given_back() {
        use memory::SECRET;
        assert_eq!(memory::left(|| drop(SECRET.to_owned())), 1, "it is seen");

        let long = "x".repeat(MAX_FRAME);
        let input = [
            // Answered, answered with the secret, and cut off by the app.
            format!(r#"{{"id":1,"p":"{SECRET}"}}"#),
            r#"{"id":2}"#.to_owned(),
            format!(r#"{{"id":"{SECRET}"}}"#),
            // Too long, its id the secret.
            format!(r#"{{"id":"{SECRET}","p":"{long}"}}"#),
            format!(r#"{{"p":"{long}{SECRET}","id":"{SECRET}"}}"#),
            // No app any more.
            format!(r#"{{"id":"{SECRET}","p":3}}"#),
        ]
        .join("\n");
        let (mut app, relay) = UnixStream::pair().unwrap();
        let server = std::thread::spawn(move || {
            read_frame(&mut app).unwrap().unwrap();
            write_frame(&mut app, b"{}").unwrap();
            read_frame(&mut app).unwrap().unwrap();
            write_frame(&mut app, SECRET.repeat(1000).as_bytes()).unwrap();
            read_frame(&mut app).unwrap().unwrap();
        });
        let mut relay = Some(relay);
        // The client's own copy: not looked at.
        let mut out = Vec::with_capacity(1 << 20);
        let left = memory::left(|| mcp(input.as_bytes(), &mut out, || relay.take()));
        server.join().unwrap();
        assert_eq!(out.iter().filter(|c| **c == b'\n').count(), 6);
        assert_eq!(left, 0);

        // A frame, whole and cut short.
        let mut frame = Vec::new();
        write_frame(&mut frame, SECRET.as_bytes()).unwrap();
        let left = memory::left(|| {
            drop(read_frame(&mut &frame[..]));
            drop(read_frame(
                &mut &[&[99, 0, 0, 0], SECRET.as_bytes()].concat()[..],
            ));
        });
        // One is what the test sends.
        assert_eq!(left, 1);
    }

    #[cfg(unix)]
    #[test]
    fn a_line_that_is_not_utf8_is_the_apps_to_answer_and_the_next_is_read() {
        let (mut app, relay) = UnixStream::pair().unwrap();
        let server = std::thread::spawn(move || {
            let mut got = Vec::new();
            while let Ok(Some(line)) = read_frame(&mut app) {
                got.push(line.to_vec());
                write_frame(&mut app, b"\"\xfe\"").unwrap();
            }
            got
        });
        let input = b"{\"id\":1,\"x\":\"\xff\"}\n\xff\n{\"id\":2}\n";
        let mut relay = Some(relay);
        let mut out = Vec::new();
        mcp(&input[..], &mut out, || relay.take());
        // Not taken, if the relay gave up before: the app must not wait for it.
        drop(relay);
        assert_eq!(
            server.join().unwrap(),
            [&b"{\"id\":1,\"x\":\"\xff\"}"[..], b"\xff", b"{\"id\":2}"]
        );
        // The reply goes back as it came.
        assert_eq!(out, b"\"\xfe\"\n\"\xfe\"\n\"\xfe\"\n");

        // Without the app: an error to what has an id that is UTF-8.
        let input = b"{\"id\":1,\"x\":\"\xff\"}\n\xff\n{\"id\":\"\xff\"}\n{\"id\":2}\n";
        let mut out = Vec::new();
        mcp(&input[..], &mut out, || None);
        let ids: Vec<_> = String::from_utf8(out)
            .unwrap()
            .lines()
            .map(|l| l[..l.find(",\"error").unwrap()].to_owned())
            .collect();
        assert_eq!(
            ids,
            [r#"{"jsonrpc":"2.0","id":1"#, r#"{"jsonrpc":"2.0","id":2"#]
        );
    }

    #[cfg(unix)]
    #[test]
    fn a_new_connection_tells_the_client_the_tools_may_have_changed() {
        // The first app answers initialize, then closes (it relaunched);
        // the second answers a call, which comes back with the notice.
        let (mut first, a) = UnixStream::pair().unwrap();
        let (mut second, b) = UnixStream::pair().unwrap();
        let s1 = std::thread::spawn(move || {
            read_frame(&mut first).unwrap().unwrap();
            write_frame(&mut first, br#"{"id":1,"result":{}}"#).unwrap();
        });
        let s2 = std::thread::spawn(move || {
            read_frame(&mut second).unwrap().unwrap();
            write_frame(&mut second, br#"{"id":3,"result":{}}"#).unwrap();
        });
        let mut apps = vec![b, a];
        let mut out = Vec::new();
        mcp(
            "{\"id\":1,\"method\":\"initialize\"}\n{\"id\":2,\"method\":\"tools/call\"}\n{\"id\":3,\"method\":\"tools/call\"}\n"
                .as_bytes(),
            &mut out,
            || apps.pop(),
        );
        s1.join().unwrap();
        s2.join().unwrap();
        let text = String::from_utf8(out).unwrap();
        let lines: Vec<&str> = text.lines().collect();
        assert_eq!(lines.len(), 4, "{text}");
        assert_eq!(lines[0], r#"{"id":1,"result":{}}"#);
        assert!(lines[1].contains("\"id\":2") && lines[1].contains("closed"));
        assert_eq!(lines[2], r#"{"id":3,"result":{}}"#);
        assert_eq!(lines[3], LIST_CHANGED);
    }

    #[test]
    fn failure_is_json() {
        assert_eq!(
            failure("Vulti app closed")[..],
            b"{\"ok\":false,\"error\":\"Vulti app closed\"}"[..]
        );
    }
}
