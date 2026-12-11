//! Spike: the "any network" transport (docs/APP-PROTOCOL.md "Over tailcat")
//! on iroh instead of tailcat. Same shape as the tailcat calls the apps
//! use: one identity per device, an address that names the device and its
//! relay, a listener for QR sessions and one for automatic sync, a dial,
//! and blocking reads and writes. It only carries bytes: the pinned Vulti
//! session runs inside and nothing is trusted because it came this way.
//!
//! Every call blocks the calling thread (the apps already give each
//! tailcat call a thread of its own) and none may be made from inside an
//! async runtime.
//!
//! No address lookup is configured (`presets::Minimal`): nothing is
//! published to or asked of n0's DNS server. A peer is dialed only from
//! the address it handed over itself, which carries its relay.

use std::{str::FromStr, sync::Arc, time::Duration};

use iroh::{
    endpoint::{presets, Connection, RecvStream, SendStream},
    Endpoint, EndpointAddr, EndpointId, RelayMode, RelayUrl, SecretKey,
};
use tokio::{
    runtime::{Handle, Runtime},
    sync::{mpsc, Mutex, Notify},
    time::timeout,
};

#[cfg(target_os = "android")]
mod android;
pub mod ffi;

/// QR sessions: the guest (who dials) speaks first, `hello`. tailcat's
/// port 47823.
pub const ALPN_QR: &[u8] = b"vulti/qr/1";
/// Automatic sync: the host (who accepts) speaks first, `offer`. tailcat's
/// port 47824.
pub const ALPN_SYNC: &[u8] = b"vulti/sync/1";

/// Every address starts with this.
pub const ADDRESS_PREFIX: &str = "vn";

/// A QUIC stream is only seen by the accepting side once the opener has
/// sent something, and in automatic sync the opener does not speak first.
/// So a dialer always sends this one byte when it opens the stream, and
/// the accepting side reads it before handing the connection on.
const PREAMBLE: u8 = 0x56;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Kind {
    Qr,
    Sync,
}

impl Kind {
    fn alpn(self) -> &'static [u8] {
        match self {
            Kind::Qr => ALPN_QR,
            Kind::Sync => ALPN_SYNC,
        }
    }
}

pub type Result<T> = std::result::Result<T, String>;

fn err<E: std::fmt::Debug>(what: &'static str) -> impl FnOnce(E) -> String {
    move |e| format!("{what}: {e:?}")
}

/// A new identity: the 32 bytes a device keeps with its own files.
pub fn key_generate() -> [u8; 32] {
    SecretKey::generate().to_bytes()
}

#[derive(Clone, Copy, Default)]
pub struct Options {
    /// Never use a direct path: everything goes through the relay. For
    /// measuring the worst case; an app leaves it off.
    pub relay_only: bool,
}

/// Stops a dial that is under way (the guest found the host another way).
#[derive(Clone, Default)]
pub struct Cancel(Arc<Notify>);

impl Cancel {
    pub fn new() -> Cancel {
        Cancel::default()
    }

    /// The dial given this fails at once, or as soon as it starts.
    pub fn cancel(&self) {
        self.0.notify_one();
    }
}

/// A device's endpoint: listens for both kinds and dials. It must outlive
/// every `Conn` it made.
pub struct Node {
    rt: Runtime,
    ep: Endpoint,
    qr: Mutex<mpsc::Receiver<Conn>>,
    sync: Mutex<mpsc::Receiver<Conn>>,
}

impl Node {
    /// Starts the endpoint with the identity `key` (`key_generate`). It
    /// returns as soon as the sockets are bound; `address` waits for the
    /// relay.
    pub fn start(key: &[u8; 32], options: Options) -> Result<Node> {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("vulti-net")
            .enable_all()
            .build()
            .map_err(err("runtime"))?;
        let mut builder = Endpoint::builder(presets::Minimal)
            .relay_mode(RelayMode::Default)
            .secret_key(SecretKey::from_bytes(key))
            .alpns(vec![ALPN_QR.to_vec(), ALPN_SYNC.to_vec()]);
        if options.relay_only {
            builder = builder.clear_ip_transports();
        }
        let ep = rt.block_on(builder.bind()).map_err(err("bind"))?;
        let (qr_tx, qr_rx) = mpsc::channel(16);
        let (sync_tx, sync_rx) = mpsc::channel(16);
        rt.spawn(accept_loop(ep.clone(), rt.handle().clone(), qr_tx, sync_tx));
        Ok(Node { rt, ep, qr: Mutex::new(qr_rx), sync: Mutex::new(sync_rx) })
    }

    /// This device's address, once it is connected to a relay: `vn`, its
    /// public key in hex, a comma, and its relay's URL. None when no
    /// relay answered within `wait` (zero: none right now, without
    /// waiting). The key part never changes; the relay part changes when
    /// the device settles on another relay, so ask again before handing
    /// the address out.
    pub fn address(&self, wait: Duration) -> Option<String> {
        self.rt.block_on(async {
            if !wait.is_zero() {
                timeout(wait, self.ep.online()).await.ok()?;
            }
            let relay = self.ep.addr().relay_urls().next()?.clone();
            Some(format!("{ADDRESS_PREFIX}{},{relay}", self.ep.id()))
        })
    }

    /// Opens a connection of `kind` to the device at `address`, or fails
    /// after `wait`, or when `cancel` is used.
    pub fn dial(&self, address: &str, kind: Kind, wait: Duration, cancel: Option<&Cancel>) -> Result<Conn> {
        let addr = parse_address(address)?;
        let rt = self.rt.handle().clone();
        let open = async {
            let conn = self.ep.connect(addr, kind.alpn()).await.map_err(err("connect"))?;
            let (mut send, recv) = conn.open_bi().await.map_err(err("stream"))?;
            send.write_all(&[PREAMBLE]).await.map_err(err("preamble"))?;
            Ok(Conn::new(rt, conn, send, recv))
        };
        let cancelled = async {
            match cancel {
                Some(c) => c.0.notified().await,
                None => std::future::pending().await,
            }
        };
        self.rt.block_on(async {
            tokio::select! {
                r = timeout(wait, open) => r.map_err(|_| "dial: timed out".to_string())?,
                _ = cancelled => Err("dial: cancelled".to_string()),
            }
        })
    }

    /// The next connection of `kind` someone opened to this device, or
    /// None after `wait` or once the node is closed. The caller pins the Vulti session on it: anyone
    /// with the address gets this far.
    pub fn accept(&self, kind: Kind, wait: Duration) -> Option<Conn> {
        let queue = match kind {
            Kind::Qr => &self.qr,
            Kind::Sync => &self.sync,
        };
        self.rt.block_on(async { timeout(wait, queue.lock().await.recv()).await.ok()? })
    }

    pub fn is_closed(&self) -> bool {
        self.ep.is_closed()
    }

    /// Tell the endpoint the device's network changed (Wi-Fi to mobile
    /// data, or the app came back to the foreground): it checks its
    /// sockets and relay again at once instead of waiting to notice.
    pub fn network_changed(&self) {
        self.rt.block_on(self.ep.network_change());
    }

    /// Closes every connection and the endpoint.
    pub fn close(&self) {
        self.rt.block_on(self.ep.close());
    }
}

async fn accept_loop(ep: Endpoint, rt: Handle, qr: mpsc::Sender<Conn>, sync: mpsc::Sender<Conn>) {
    while let Some(incoming) = ep.accept().await {
        let (rt, qr, sync) = (rt.clone(), qr.clone(), sync.clone());
        tokio::spawn(async move {
            // A peer that connects and then says nothing is dropped.
            let opened = timeout(Duration::from_secs(15), async {
                let conn = incoming.await.ok()?;
                let (send, mut recv) = conn.accept_bi().await.ok()?;
                let mut first = [0u8; 1];
                recv.read_exact(&mut first).await.ok()?;
                (first[0] == PREAMBLE).then_some((conn, send, recv))
            })
            .await;
            let Ok(Some((conn, send, recv))) = opened else { return };
            let queue = if conn.alpn() == ALPN_QR { qr } else { sync };
            // A full queue (nobody is accepting this kind) closes it.
            let _ = queue.try_send(Conn::new(rt, conn, send, recv));
        });
    }
}

fn parse_address(address: &str) -> Result<EndpointAddr> {
    let rest = address.strip_prefix(ADDRESS_PREFIX).ok_or("address: no prefix")?;
    let (id, relay) = rest.split_once(',').ok_or("address: no relay")?;
    let id = EndpointId::from_str(id).map_err(err("address key"))?;
    let relay = RelayUrl::from_str(relay).map_err(err("address relay"))?;
    Ok(EndpointAddr::new(id).with_relay_url(relay))
}

/// What a read that ran out of time fails with.
pub const TIMED_OUT: &str = "read: timed out";

/// One connection: a single two-way stream of bytes.
pub struct Conn {
    rt: Handle,
    conn: Connection,
    send: Mutex<SendStream>,
    recv: Mutex<RecvStream>,
}

impl Conn {
    fn new(rt: Handle, conn: Connection, send: SendStream, recv: RecvStream) -> Conn {
        Conn { rt, conn, send: Mutex::new(send), recv: Mutex::new(recv) }
    }

    /// Reads up to `buf.len()` bytes: the number read, or 0 when the
    /// other side has finished writing. `Err(TIMED_OUT)` after `wait`
    /// with nothing (zero: no limit; `close` from another thread ends it).
    pub fn read(&self, buf: &mut [u8], wait: Duration) -> Result<usize> {
        self.rt.block_on(async {
            let mut recv = self.recv.lock().await;
            let r = if wait.is_zero() {
                recv.read(buf).await
            } else {
                timeout(wait, recv.read(buf)).await.map_err(|_| TIMED_OUT.to_string())?
            };
            Ok(r.map_err(err("read"))?.unwrap_or(0))
        })
    }

    pub fn write(&self, data: &[u8]) -> Result<()> {
        self.rt.block_on(async { self.send.lock().await.write_all(data).await.map_err(err("write")) })
    }

    /// No more writes from this side; the other side's read returns 0
    /// once it has everything. Returns when the other side has it all (so
    /// a `close` right after loses nothing), or after 5 seconds.
    pub fn close_write(&self) {
        self.rt.block_on(async {
            let mut send = self.send.lock().await;
            if send.finish().is_ok() {
                let _ = timeout(Duration::from_secs(5), send.stopped()).await;
            }
        });
    }

    pub fn close(&self) {
        self.conn.close(0u32.into(), b"");
    }

    /// The other device's public key, hex: the key part of its address.
    pub fn peer(&self) -> String {
        self.conn.remote_id().to_string()
    }

    /// True when the bytes now go straight between the two devices, false
    /// while they go through the relay.
    pub fn is_direct(&self) -> bool {
        self.conn.paths().iter().any(|p| p.is_selected() && p.is_ip())
    }
}

impl Drop for Conn {
    fn drop(&mut self) {
        self.close();
    }
}
