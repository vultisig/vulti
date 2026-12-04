//! vulti-relay: the browser's native-messaging host for the Vulti desktop
//! app (Windows, Linux), like `apple/NativeHost/main.swift` on the Mac. It
//! holds no keys and makes no decisions: it relays each frame from the
//! browser (stdin) to the running app over a Unix domain socket, and the
//! app's reply back (stdout), starting the app first if it is not running.
//!
//! Arguments are not read. Chrome passes the caller's origin
//! (`chrome-extension://<id>/`, plus `--parent-window=<n>` on Windows);
//! Firefox passes this host's manifest path and the add-on id. Neither is a
//! check: any local program can start the relay with any arguments. Which
//! extension may start it is the browser's check, against the registered
//! manifest (`allowed_origins` for Chromium browsers, `allowed_extensions`
//! for Firefox: the desktop app's NativeHost.kt). The socket is this
//! account's only (the app's BrowserBridge and PeerCheck).
//!
//! Frames, both sides: a 4-byte length in native byte order, then that many
//! bytes of UTF-8 JSON, at most 1 MiB (docs/SPEC.md 8.4).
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

use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::thread::sleep;
use std::time::{Duration, Instant};

#[cfg(unix)]
use std::os::unix::net::UnixStream;
#[cfg(windows)]
use uds_windows::UnixStream;

const MAX_FRAME: usize = 1 << 20;
const START_WAIT: Duration = Duration::from_secs(20);

/// Reads one frame; `Ok(None)` at a clean end of input.
fn read_frame(r: &mut impl Read) -> io::Result<Option<Vec<u8>>> {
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
    let n = u32::from_ne_bytes(header) as usize;
    if n > MAX_FRAME {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "frame too large",
        ));
    }
    let mut body = vec![0u8; n];
    r.read_exact(&mut body)?;
    Ok(Some(body))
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
fn failure(message: &str) -> Vec<u8> {
    format!("{{\"ok\":false,\"error\":\"{message}\"}}").into_bytes()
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

fn connect_to_app(start: bool) -> Option<UnixStream> {
    let path = socket_path()?;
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

fn main() {
    let mut stdin = io::stdin().lock();
    let mut stdout = io::stdout().lock();
    let mut app: Option<UnixStream> = None;
    // Stops when the browser closes the pipe or sends something that is not a frame.
    while let Ok(Some(message)) = read_frame(&mut stdin) {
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

    #[test]
    fn agent_fills_never_start_the_app() {
        assert!(!starts_app(
            br#"{"type":"agent-fill","host":"example.com"}"#
        ));
        assert!(!starts_app(br#"{"type":"agent-filled","rotation":"r"}"#));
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
            read_frame(&mut r).unwrap().unwrap(),
            b"{\"type\":\"status\"}"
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
    fn failure_is_json() {
        assert_eq!(
            failure("Vulti app closed"),
            b"{\"ok\":false,\"error\":\"Vulti app closed\"}"
        );
    }
}
