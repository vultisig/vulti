//! DEV-ONLY native messaging host for the Vulti browser extension.
//!
//! It speaks the real extension protocol so the extension can be developed
//! end to end, but it is NOT the product: the device key is a plain file with
//! no biometric gate and no hardware protection. In the shipping Mac app this
//! role is played by the app itself, with the key in the Secure Enclave.
//!
//! Protocol (Chrome/Safari native messaging: 4-byte native-endian length,
//! then UTF-8 JSON):
//!   {"type":"status"}                           → {"ok":true,"dev":true}
//!   {"type":"query","host":H}                   → {"ok":true,"credentials":[..]}
//!   {"type":"agent-sites","hosts":[H..]}       → {"ok":true,"sites":[S|null..]}
//!   {"type":"save","host":H,"username":U,"password":P} → {"ok":true}
//! Errors: {"ok":false,"error":"..."}.

use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::BTreeMap;
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};
use vulti_core::quick::{normalize_host, QuickStore, SoftwareDeviceKey};
use vulti_core::rng::OsRng;
use vulti_core::sharing::{dkg_deal, dkg_finalize};
use vulti_core::sync::VaultLog;
use vulti_core::vault::{Credential, Entry, VaultPublic};

const MAX_MESSAGE: usize = 1 << 20;

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "lowercase")]
enum Request {
    Status,
    #[serde(rename = "agent-sites")]
    Sites {
        hosts: Vec<String>,
    },
    Query {
        host: String,
    },
    Save {
        host: String,
        username: String,
        password: String,
    },
}

type AnyResult<T> = Result<T, Box<dyn std::error::Error>>;

struct State {
    dir: PathBuf,
    device: SoftwareDeviceKey,
    vault: VaultPublic,
}

fn write_private(path: &Path, data: &[u8]) -> io::Result<()> {
    let tmp = path.with_extension("tmp");
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create(true).truncate(true);
    // Elsewhere (Windows) the file has its folder's rights: a dev tool only.
    #[cfg(unix)]
    std::os::unix::fs::OpenOptionsExt::mode(&mut options, 0o600);
    let mut f = options.open(&tmp)?;
    f.write_all(data)?;
    f.sync_all()?;
    std::fs::rename(tmp, path)
}

/// Stand-in for device pairing: run the 3-device DKG locally to get a vault
/// public key, then throw the shares away. The dev vault can be written to
/// but never fully unlocked.
fn create_dev_vault() -> AnyResult<VaultPublic> {
    let members = [1u8, 2, 3];
    let ctx = b"vulti-host-dev";
    let dealt = members
        .iter()
        .map(|&m| dkg_deal(m, 2, ctx, &mut OsRng))
        .collect::<Result<Vec<_>, _>>()?;
    let dealings: Vec<_> = dealt.iter().map(|(_, d)| d.clone()).collect();
    let mut shares = BTreeMap::new();
    for ((secret, _), dealer) in dealt.iter().zip(members) {
        shares.insert(dealer, secret.share_for(1)?);
    }
    let share = dkg_finalize(1, 2, &members, ctx, &dealings, &shares)?;
    let k = <p256::Scalar as p256::elliptic_curve::Field>::random(&mut OsRng);
    Ok(VaultPublic::create(&share.public.group_public, &k, &mut OsRng)?.0)
}

impl State {
    fn load() -> AnyResult<Self> {
        let dir = match std::env::var_os("VULTI_DEV_DIR") {
            Some(d) => PathBuf::from(d),
            None => {
                PathBuf::from(std::env::var_os("HOME").ok_or("HOME not set")?).join(".vulti-dev")
            }
        };
        std::fs::create_dir_all(&dir)?;
        let key_path = dir.join("device.key");
        let vault_path = dir.join("vault_public.json");
        let device = match std::fs::read_to_string(&key_path) {
            Ok(hex_key) => {
                let bytes: [u8; 32] = hex::decode(hex_key.trim())?
                    .try_into()
                    .map_err(|_| "bad device key")?;
                SoftwareDeviceKey::from_bytes(bytes)?
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                let key = SoftwareDeviceKey::generate(&mut OsRng);
                write_private(&key_path, hex::encode(key.to_bytes()).as_bytes())?;
                key
            }
            Err(e) => return Err(e.into()),
        };
        let vault = match std::fs::read(&vault_path) {
            Ok(bytes) => serde_json::from_slice(&bytes)?,
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                let vault = create_dev_vault()?;
                write_private(&vault_path, &serde_json::to_vec(&vault)?)?;
                vault
            }
            Err(e) => return Err(e.into()),
        };
        Ok(Self { dir, device, vault })
    }

    fn read_json<T: serde::de::DeserializeOwned + Default>(&self, name: &str) -> AnyResult<T> {
        match std::fs::read(self.dir.join(name)) {
            Ok(bytes) => Ok(serde_json::from_slice(&bytes)?),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(T::default()),
            Err(e) => Err(e.into()),
        }
    }

    fn handle(&self, req: Request) -> AnyResult<Value> {
        match req {
            Request::Status => Ok(json!({"ok": true, "dev": true})),
            // The site of each host, by the public suffix list: null for no host name.
            Request::Sites { hosts } => {
                let sites: Vec<_> = hosts.iter().map(|h| normalize_host(h).ok()).collect();
                Ok(json!({"ok": true, "sites": sites}))
            }
            Request::Query { host } => {
                let store: QuickStore = self.read_json("quick.json")?;
                let creds = store.get(&self.device, &host)?.unwrap_or_default();
                Ok(json!({"ok": true, "credentials": creds}))
            }
            Request::Save {
                host,
                username,
                password,
            } => {
                if password.is_empty() {
                    return Err("empty password".into());
                }
                let host = normalize_host(&host)?;
                let mut id = [0u8; 16];
                rand_core::Rng::fill_bytes(&mut OsRng, &mut id);
                let now = SystemTime::now().duration_since(UNIX_EPOCH)?.as_secs();
                let entry = Entry {
                    id: hex::encode(id),
                    host: host.clone(),
                    username: username.clone(),
                    password: password.clone(),
                    quick: true,
                    created_at: now,
                    updated_at: now,
                    ..Entry::default()
                };
                // Full tier: sealed to the vault key and added to the vault
                // log. It syncs as ciphertext and is merged at the next
                // two-device unlock.
                let mut log: VaultLog = self.read_json("log.json")?;
                log.add(&self.vault.seal_entry(&entry, &mut OsRng)?);
                write_private(&self.dir.join("log.json"), &serde_json::to_vec(&log)?)?;
                // Quick tier: usable on this device straight away.
                let mut store: QuickStore = self.read_json("quick.json")?;
                store.upsert(
                    &self.device,
                    &host,
                    Credential {
                        username,
                        password,
                        ..Credential::default()
                    },
                    &mut OsRng,
                )?;
                write_private(&self.dir.join("quick.json"), &serde_json::to_vec(&store)?)?;
                Ok(json!({"ok": true}))
            }
        }
    }
}

fn read_message(input: &mut impl Read) -> io::Result<Option<Vec<u8>>> {
    let mut len = [0u8; 4];
    match input.read_exact(&mut len) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(e) => return Err(e),
    }
    let len = u32::from_ne_bytes(len) as usize;
    if len > MAX_MESSAGE {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "message too large",
        ));
    }
    let mut buf = vec![0u8; len];
    input.read_exact(&mut buf)?;
    Ok(Some(buf))
}

fn write_message(output: &mut impl Write, value: &Value) -> io::Result<()> {
    let bytes = serde_json::to_vec(value)?;
    output.write_all(&(bytes.len() as u32).to_ne_bytes())?;
    output.write_all(&bytes)?;
    output.flush()
}

fn main() -> AnyResult<()> {
    let state = State::load();
    let mut stdin = io::stdin().lock();
    let mut stdout = io::stdout().lock();
    while let Some(raw) = read_message(&mut stdin)? {
        let reply = match (&state, serde_json::from_slice::<Request>(&raw)) {
            (Err(e), _) => json!({"ok": false, "error": format!("host setup failed: {e}")}),
            (_, Err(_)) => json!({"ok": false, "error": "unrecognised request"}),
            (Ok(state), Ok(req)) => state
                .handle(req)
                .unwrap_or_else(|e| json!({"ok": false, "error": e.to_string()})),
        };
        write_message(&mut stdout, &reply)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sites_go_by_the_public_suffix_list() {
        let state = State {
            dir: PathBuf::new(),
            device: SoftwareDeviceKey::generate(&mut OsRng),
            vault: create_dev_vault().unwrap(),
        };
        let ask = r#"{"type":"agent-sites","hosts":["a.gob.mx","www.bbc.co.uk","x.github.io","10.0.1.10","a_b.com",""]}"#;
        let reply = state.handle(serde_json::from_str(ask).unwrap()).unwrap();
        assert_eq!(
            reply,
            json!({"ok": true, "sites": ["a.gob.mx", "bbc.co.uk", "x.github.io", "10.0.1.10", null, null]})
        );
    }
}
