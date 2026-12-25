//! SSH: the formats Vulti's SSH agent speaks, and what it may sign
//! (docs/SPEC.md 6.31).
//!
//! * **Keys.** Two kinds: `ssh-ed25519`, a key two devices sign with
//!   together ([`crate::frost`]), and `ecdsa-sha2-nistp256`, a key in one
//!   device's hardware (Secure Enclave, TPM). This module makes their public
//!   key blobs (RFC 4253 6.6, RFC 5656 3.1, RFC 8709 4), the
//!   `authorized_keys` line, and the signature blobs.
//! * **What may be signed.** [`Signable::parse`] accepts two shapes and
//!   nothing else: the data of a public-key sign-in (RFC 4252 7, and
//!   OpenSSH's host-bound form), which must name the very key that signs it;
//!   and an `SSHSIG` signature (OpenSSH `PROTOCOL.sshsig`: a git commit, a
//!   file), which is a hash under a namespace. Every device that takes part
//!   in a signature parses the bytes itself and shows the user what they
//!   are, so one device cannot get another to sign something else.
//! * **The agent protocol** (draft-ietf-sshm-ssh-agent): list keys, sign;
//!   every other request is refused. Frames are `length (4) || body`; the
//!   functions here read a body and write whole frames.

use crate::error::{Error, Result};

/// The key type of a key two devices sign with together.
pub const ED25519: &str = "ssh-ed25519";
/// The key type of a key in one device's hardware.
pub const ECDSA_P256: &str = "ecdsa-sha2-nistp256";

/// The field of an `ssh` item that names a key two devices sign with
/// together: its key id ([`crate::frost`]), 32 hex characters.
pub const KEY_ID: &str = "key_id";
/// The field of an `ssh` item that says who signs with it: [`SIGNER_TWO`],
/// or `device:<id>` for a key in that device's hardware. An item without
/// it is a pasted key, which Vulti stores and does not sign with.
pub const SIGNER: &str = "signer";
/// [`SIGNER`] of a key two devices sign with together.
pub const SIGNER_TWO: &str = "two";

const HOST_BOUND: &[u8] = b"publickey-hostbound-v00@openssh.com";
const SSHSIG: &[u8] = b"SSHSIG";
const MSG_USERAUTH_REQUEST: u8 = 50;

struct Reader<'a>(&'a [u8]);

impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        if self.0.len() < n {
            return None;
        }
        let (head, rest) = self.0.split_at(n);
        self.0 = rest;
        Some(head)
    }
    fn u8(&mut self) -> Option<u8> {
        self.take(1).map(|b| b[0])
    }
    fn u32(&mut self) -> Option<u32> {
        self.take(4)
            .map(|b| u32::from_be_bytes([b[0], b[1], b[2], b[3]]))
    }
    fn string(&mut self) -> Option<&'a [u8]> {
        let n = self.u32()?;
        self.take(n as usize)
    }
    fn done(&self) -> bool {
        self.0.is_empty()
    }
}

fn put(out: &mut Vec<u8>, s: &[u8]) {
    out.extend_from_slice(&(s.len() as u32).to_be_bytes());
    out.extend_from_slice(s);
}

/// The public key blob of an `ssh-ed25519` key.
pub fn ed25519_blob(key: &[u8; 32]) -> Vec<u8> {
    let mut out = Vec::with_capacity(51);
    put(&mut out, ED25519.as_bytes());
    put(&mut out, key);
    out
}

/// The public key blob of an `ecdsa-sha2-nistp256` key, from its X9.63
/// form (65 bytes, uncompressed).
pub fn ecdsa_p256_blob(x963: &[u8]) -> Result<Vec<u8>> {
    if x963.len() != 65 || x963[0] != 4 || p256::PublicKey::from_sec1_bytes(x963).is_err() {
        return Err(Error::BadSshKey);
    }
    let mut out = Vec::with_capacity(104);
    put(&mut out, ECDSA_P256.as_bytes());
    put(&mut out, b"nistp256");
    put(&mut out, x963);
    Ok(out)
}

/// The key type a public key blob names, if it is one of ours and the blob
/// is well formed.
pub fn key_type(blob: &[u8]) -> Result<&'static str> {
    let mut r = Reader(blob);
    let name = r.string().ok_or(Error::BadSshKey)?;
    if name == ED25519.as_bytes() {
        let key = r.string().ok_or(Error::BadSshKey)?;
        if key.len() == 32 && r.done() {
            return Ok(ED25519);
        }
    } else if name == ECDSA_P256.as_bytes() {
        let curve = r.string().ok_or(Error::BadSshKey)?;
        let point = r.string().ok_or(Error::BadSshKey)?;
        if curve == b"nistp256" && r.done() && ecdsa_p256_blob(point).is_ok() {
            return Ok(ECDSA_P256);
        }
    }
    Err(Error::BadSshKey)
}

const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

fn base64(data: &[u8]) -> String {
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let n = (u32::from(chunk[0]) << 16)
            | (u32::from(*chunk.get(1).unwrap_or(&0)) << 8)
            | u32::from(*chunk.get(2).unwrap_or(&0));
        for i in 0..4 {
            if i <= chunk.len() {
                out.push(B64[((n >> (18 - 6 * i)) & 63) as usize] as char);
            } else {
                out.push('=');
            }
        }
    }
    out
}

fn unbase64(text: &str) -> Option<Vec<u8>> {
    let text = text.trim_end_matches('=');
    let mut out = Vec::with_capacity(text.len() * 3 / 4);
    let (mut acc, mut bits) = (0u32, 0u32);
    for c in text.bytes() {
        let v = B64.iter().position(|b| *b == c)? as u32;
        acc = (acc << 6) | v;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
            acc &= (1 << bits) - 1;
        }
    }
    // Six bits over: one letter more than any number of bytes takes.
    (bits < 6).then_some(out)
}

/// A comment as it may stand on an `authorized_keys` line: one line, no
/// control characters.
fn clean_comment(comment: &str) -> String {
    comment
        .chars()
        .filter(|c| !c.is_control())
        .collect::<String>()
        .trim()
        .to_string()
}

/// The `authorized_keys` line of a public key blob: `type base64 comment`.
pub fn authorized_key(blob: &[u8], comment: &str) -> Result<String> {
    let kind = key_type(blob)?;
    let comment = clean_comment(comment);
    let mut line = format!("{kind} {}", base64(blob));
    if !comment.is_empty() {
        line.push(' ');
        line.push_str(&comment);
    }
    Ok(line)
}

/// The public key blob on an `authorized_keys` line of one of our key types.
pub fn authorized_key_blob(line: &str) -> Result<Vec<u8>> {
    let mut words = line.split_whitespace();
    let kind = words.next().ok_or(Error::BadSshKey)?;
    let blob = words.next().and_then(unbase64).ok_or(Error::BadSshKey)?;
    if key_type(&blob)? != kind {
        return Err(Error::BadSshKey);
    }
    Ok(blob)
}

/// A public key blob's fingerprint, as `ssh-keygen -l` prints it:
/// `SHA256:` and the unpadded base64 of its SHA-256.
pub fn fingerprint(blob: &[u8]) -> String {
    use sha2::Digest;
    let hash = sha2::Sha256::digest(blob);
    format!("SHA256:{}", base64(&hash).trim_end_matches('='))
}

/// The signature blob of an Ed25519 signature (RFC 8709 6).
pub fn ed25519_signature(signature: &[u8; 64]) -> Vec<u8> {
    let mut out = Vec::with_capacity(83);
    put(&mut out, ED25519.as_bytes());
    put(&mut out, signature);
    out
}

/// A big-endian unsigned number as an SSH `mpint`.
fn mpint(bytes: &[u8]) -> Vec<u8> {
    let start = bytes.iter().position(|b| *b != 0).unwrap_or(bytes.len());
    let mut out = Vec::with_capacity(bytes.len() + 1);
    if bytes.get(start).is_some_and(|b| b & 0x80 != 0) {
        out.push(0);
    }
    out.extend_from_slice(&bytes[start..]);
    out
}

/// The signature blob of an ECDSA P-256 signature over SHA-256, from its
/// DER form, as the hardware gives it (RFC 5656 3.1.2).
pub fn ecdsa_p256_signature(der: &[u8]) -> Result<Vec<u8>> {
    let signature = p256::ecdsa::Signature::from_der(der).map_err(|_| Error::SignFailed)?;
    let (r, s) = signature.split_bytes();
    let mut inner = Vec::with_capacity(74);
    put(&mut inner, &mpint(&r));
    put(&mut inner, &mpint(&s));
    let mut out = Vec::with_capacity(100);
    put(&mut out, ECDSA_P256.as_bytes());
    put(&mut out, &inner);
    Ok(out)
}

// ----------------------------------------------------------- what is signed

/// What a request to sign is.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum SshUse {
    /// A sign-in as `user`. `host_key` is the server's public key blob when
    /// the client bound the request to it (OpenSSH 8.9 and later).
    Login {
        user: String,
        host_key: Option<Vec<u8>>,
    },
    /// A signature of a file or message, of the kind `namespace` ("git" for
    /// a commit or tag, "file").
    Signature { namespace: String },
}

/// Bytes Vulti may sign with an SSH key, and what they are.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Signable {
    bytes: Vec<u8>,
    what: SshUse,
    /// The key a sign-in names; a signature names none.
    key: Option<Vec<u8>>,
}

/// Characters that draw nothing, or that turn the text around them: with one
/// in it, a name on an approval sheet is not what it looks like (Unicode's
/// Default_Ignorable_Code_Point, and the line and paragraph separators).
fn hidden(c: char) -> bool {
    matches!(c,
        '\u{ad}' | '\u{34f}' | '\u{61c}' | '\u{115f}'..='\u{1160}' | '\u{17b4}'..='\u{17b5}'
        | '\u{180b}'..='\u{180f}' | '\u{200b}'..='\u{200f}' | '\u{2028}'..='\u{202e}'
        | '\u{2060}'..='\u{206f}' | '\u{3164}' | '\u{fe00}'..='\u{fe0f}' | '\u{feff}'
        | '\u{ffa0}' | '\u{fff0}'..='\u{fffb}' | '\u{1bca0}'..='\u{1bca3}'
        | '\u{1d173}'..='\u{1d17a}' | '\u{e0000}'..='\u{e0fff}')
}

/// Text to show a user: printable, all of it seen, and short.
fn shown(bytes: &[u8], max: usize) -> Option<String> {
    let text = std::str::from_utf8(bytes).ok()?;
    let ok = !text.is_empty()
        && text.chars().count() <= max
        && !text
            .chars()
            .any(|c| c.is_control() || c.is_whitespace() || hidden(c));
    ok.then(|| text.to_string())
}

impl Signable {
    /// `data`, if it is something Vulti signs with the key `key` (its public
    /// key blob). [`Error::NotSignable`] for anything else, and for a
    /// sign-in that names another key.
    pub fn parse(data: &[u8], key: &[u8]) -> Result<Self> {
        let kind = key_type(key)?;
        let what = if data.starts_with(SSHSIG) {
            Self::signature(&data[SSHSIG.len()..])
        } else {
            Self::login(data, kind, key)
        };
        let what = what.ok_or(Error::NotSignable)?;
        let key = matches!(what, SshUse::Login { .. }).then(|| key.to_vec());
        Ok(Self {
            bytes: data.to_vec(),
            what,
            key,
        })
    }

    fn login(data: &[u8], kind: &str, key: &[u8]) -> Option<SshUse> {
        let mut r = Reader(data);
        let session = r.string()?;
        if !(16..=64).contains(&session.len()) || r.u8()? != MSG_USERAUTH_REQUEST {
            return None;
        }
        let user = shown(r.string()?, 255)?;
        if r.string()? != b"ssh-connection" {
            return None;
        }
        let method = r.string()?;
        let bound = method == HOST_BOUND;
        if !bound && method != b"publickey" {
            return None;
        }
        if r.u8()? != 1 || r.string()? != kind.as_bytes() || r.string()? != key {
            return None;
        }
        let host_key = if bound {
            Some(r.string()?.to_vec())
        } else {
            None
        };
        r.done().then_some(SshUse::Login { user, host_key })
    }

    /// After the `SSHSIG` magic: namespace, reserved, hash name, hash.
    fn signature(rest: &[u8]) -> Option<SshUse> {
        let mut r = Reader(rest);
        let namespace = shown(r.string()?, 64)?;
        if !r.string()?.is_empty() {
            return None;
        }
        let want = match r.string()? {
            b"sha256" => 32,
            b"sha512" => 64,
            _ => return None,
        };
        (r.string()?.len() == want && r.done()).then_some(SshUse::Signature { namespace })
    }

    /// The bytes to sign.
    pub fn bytes(&self) -> &[u8] {
        &self.bytes
    }

    pub fn what(&self) -> &SshUse {
        &self.what
    }

    /// Refuses a sign-in that names a key other than the Ed25519 key
    /// `public`: what [`crate::frost`] checks before it signs.
    pub(crate) fn check_ed25519(&self, public: &[u8; 32]) -> Result<()> {
        match &self.key {
            Some(key) if *key != ed25519_blob(public) => Err(Error::NotSignable),
            _ => Ok(()),
        }
    }
}

// ------------------------------------------------------------------ the agent

/// The largest request body the agent reads.
pub const AGENT_MAX_BODY: usize = 256 * 1024;

const AGENT_FAILURE: u8 = 5;
const AGENTC_REQUEST_IDENTITIES: u8 = 11;
const AGENT_IDENTITIES_ANSWER: u8 = 12;
const AGENTC_SIGN_REQUEST: u8 = 13;
const AGENT_SIGN_RESPONSE: u8 = 14;

/// A request to the agent.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum AgentRequest {
    /// List the keys.
    Identities,
    /// Sign `data` with the key whose public key blob is `key`.
    Sign { key: Vec<u8>, data: Vec<u8> },
    /// Anything else, or a malformed request: answer [`agent_failure`].
    Other,
}

/// The length of the body that follows a frame's four-byte header, or
/// `None` when it is empty or too long to be a request (close the
/// connection).
pub fn agent_body_length(header: &[u8]) -> Option<u32> {
    let n = u32::from_be_bytes(header.try_into().ok()?);
    (n >= 1 && n as usize <= AGENT_MAX_BODY).then_some(n)
}

/// Read a request's body.
pub fn agent_request(body: &[u8]) -> AgentRequest {
    let mut r = Reader(body);
    match r.u8() {
        Some(AGENTC_REQUEST_IDENTITIES) if r.done() => AgentRequest::Identities,
        Some(AGENTC_SIGN_REQUEST) => {
            let parts = (|| {
                let key = r.string()?;
                let data = r.string()?;
                // The flags pick an RSA hash; our keys have one each.
                r.u32()?;
                r.done().then(|| (key.to_vec(), data.to_vec()))
            })();
            match parts {
                Some((key, data)) => AgentRequest::Sign { key, data },
                None => AgentRequest::Other,
            }
        }
        _ => AgentRequest::Other,
    }
}

fn frame(body: Vec<u8>) -> Vec<u8> {
    let mut out = Vec::with_capacity(body.len() + 4);
    put(&mut out, &body);
    out
}

/// The answer to [`AgentRequest::Identities`]: each key's public key blob
/// and comment.
pub fn agent_identities(keys: &[(Vec<u8>, String)]) -> Vec<u8> {
    let mut body = vec![AGENT_IDENTITIES_ANSWER];
    body.extend_from_slice(&(keys.len() as u32).to_be_bytes());
    for (blob, comment) in keys {
        put(&mut body, blob);
        put(&mut body, clean_comment(comment).as_bytes());
    }
    frame(body)
}

/// The answer to [`AgentRequest::Sign`]: a signature blob
/// ([`ed25519_signature`], [`ecdsa_p256_signature`]).
pub fn agent_signature(signature: &[u8]) -> Vec<u8> {
    let mut body = vec![AGENT_SIGN_RESPONSE];
    put(&mut body, signature);
    frame(body)
}

/// The answer to anything refused.
pub fn agent_failure() -> Vec<u8> {
    frame(vec![AGENT_FAILURE])
}

#[cfg(test)]
mod tests {
    use super::*;

    fn login(user: &str, method: &[u8], kind: &str, key: &[u8], host: Option<&[u8]>) -> Vec<u8> {
        let mut d = Vec::new();
        put(&mut d, &[7u8; 32]);
        d.push(MSG_USERAUTH_REQUEST);
        put(&mut d, user.as_bytes());
        put(&mut d, b"ssh-connection");
        put(&mut d, method);
        d.push(1);
        put(&mut d, kind.as_bytes());
        put(&mut d, key);
        if let Some(h) = host {
            put(&mut d, h);
        }
        d
    }

    fn sshsig(namespace: &str, hash: &str, len: usize) -> Vec<u8> {
        let mut d = SSHSIG.to_vec();
        put(&mut d, namespace.as_bytes());
        put(&mut d, b"");
        put(&mut d, hash.as_bytes());
        put(&mut d, &vec![9u8; len]);
        d
    }

    #[test]
    fn base64_of_no_whole_number_of_bytes_is_no_key() {
        // One letter more than the blob takes: its six bits were dropped.
        let line = authorized_key(&ed25519_blob(&[3u8; 32]), "").unwrap();
        for (letter, comment) in [("A", ""), ("/", ""), ("A", " me@laptop")] {
            let longer = format!("{line}{letter}{comment}");
            assert_eq!(
                authorized_key_blob(&longer),
                Err(Error::BadSshKey),
                "{longer}"
            );
        }
    }

    #[test]
    fn a_sign_in_is_signable_only_for_the_key_it_names() {
        let key = ed25519_blob(&[1u8; 32]);
        let other = ed25519_blob(&[2u8; 32]);
        let data = login("git", b"publickey", ED25519, &key, None);
        let s = Signable::parse(&data, &key).unwrap();
        assert_eq!(
            s.what(),
            &SshUse::Login {
                user: "git".into(),
                host_key: None
            }
        );
        assert_eq!(s.bytes(), data);
        assert_eq!(Signable::parse(&data, &other), Err(Error::NotSignable));
        assert!(s.check_ed25519(&[1u8; 32]).is_ok());
        assert_eq!(s.check_ed25519(&[2u8; 32]), Err(Error::NotSignable));

        let bound = login("root", HOST_BOUND, ED25519, &key, Some(&other));
        assert_eq!(
            Signable::parse(&bound, &key).unwrap().what(),
            &SshUse::Login {
                user: "root".into(),
                host_key: Some(other.clone())
            }
        );
    }

    /// What is shown for approval is all there is: a name with characters
    /// that draw nothing, or that turn the text around, is refused.
    #[test]
    fn a_name_that_does_not_show_what_it_is_is_not_signable() {
        let key = ed25519_blob(&[1u8; 32]);
        for c in [
            '\u{ad}',
            '\u{61c}',
            '\u{180e}',
            '\u{200b}',
            '\u{200d}',
            '\u{200f}',
            '\u{202e}',
            '\u{2066}',
            '\u{3164}',
            '\u{fe0f}',
            '\u{feff}',
            '\u{e0041}',
        ] {
            let name = format!("ro{c}ot");
            for data in [
                login(&name, b"publickey", ED25519, &key, None),
                sshsig(&name, "sha256", 32),
            ] {
                assert_eq!(
                    Signable::parse(&data, &key),
                    Err(Error::NotSignable),
                    "{:x}",
                    c as u32
                );
            }
        }
        for name in ["jürgen", "ольга", "由美", "svc_git-1.x"] {
            let data = login(name, b"publickey", ED25519, &key, None);
            assert!(Signable::parse(&data, &key).is_ok(), "{name}");
        }
    }

    #[test]
    fn a_signature_is_signable_under_its_namespace() {
        let key = ed25519_blob(&[1u8; 32]);
        let s = Signable::parse(&sshsig("git", "sha512", 64), &key).unwrap();
        assert_eq!(
            s.what(),
            &SshUse::Signature {
                namespace: "git".into()
            }
        );
        // It names no key, so any key may sign it.
        assert!(s.check_ed25519(&[5u8; 32]).is_ok());
        assert!(Signable::parse(&sshsig("file", "sha256", 32), &key).is_ok());
    }

    #[test]
    fn nothing_else_is_signable() {
        let key = ed25519_blob(&[1u8; 32]);
        let good = login("git", b"publickey", ED25519, &key, None);
        let mut longer = good.clone();
        longer.push(0);
        let mut other_service = Vec::new();
        put(&mut other_service, &[7u8; 32]);
        other_service.push(MSG_USERAUTH_REQUEST);
        put(&mut other_service, b"git");
        put(&mut other_service, b"ssh-userauth");
        let cases: Vec<Vec<u8>> = vec![
            Vec::new(),
            b"hello".to_vec(),
            good[..good.len() - 1].to_vec(),
            longer,
            other_service,
            login("git", b"password", ED25519, &key, None),
            login("git", b"publickey", ECDSA_P256, &key, None),
            login("a b", b"publickey", ED25519, &key, None),
            login("", b"publickey", ED25519, &key, None),
            login("git", b"publickey", ED25519, &key, Some(&key)),
            login("git", HOST_BOUND, ED25519, &key, None),
            sshsig("git", "sha512", 32),
            sshsig("git", "md5", 16),
            sshsig("", "sha256", 32),
            sshsig("two words", "sha256", 32),
            SSHSIG.to_vec(),
        ];
        for data in cases {
            assert_eq!(
                Signable::parse(&data, &key),
                Err(Error::NotSignable),
                "{data:?}"
            );
        }
        assert_eq!(Signable::parse(&good, b"junk"), Err(Error::BadSshKey));
    }

    #[test]
    fn key_lines_round_trip() {
        let blob = ed25519_blob(&[3u8; 32]);
        let line = authorized_key(&blob, "me@laptop\n").unwrap();
        assert!(line.starts_with("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAI"));
        assert!(line.ends_with(" me@laptop"));
        assert_eq!(authorized_key_blob(&line).unwrap(), blob);
        assert_eq!(key_type(&blob).unwrap(), ED25519);
        assert_eq!(authorized_key(&blob, "").unwrap().split(' ').count(), 2);

        let point = p256::PublicKey::from_sec1_bytes(
            &hex::decode(
                "046b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296\
                 4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5",
            )
            .unwrap(),
        )
        .unwrap();
        use p256::elliptic_curve::sec1::ToSec1Point;
        let blob = ecdsa_p256_blob(point.to_sec1_point(false).as_bytes()).unwrap();
        assert_eq!(key_type(&blob).unwrap(), ECDSA_P256);
        let line = authorized_key(&blob, "mac").unwrap();
        assert!(line.starts_with("ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTY"));
        assert_eq!(authorized_key_blob(&line).unwrap(), blob);

        assert_eq!(ecdsa_p256_blob(&[4u8; 65]), Err(Error::BadSshKey));
        assert_eq!(key_type(&blob[..blob.len() - 1]), Err(Error::BadSshKey));
        assert_eq!(authorized_key_blob("ssh-rsa AAAA"), Err(Error::BadSshKey));
        // The type word must be the blob's.
        let swapped = line.replace("ecdsa-sha2-nistp256 ", "ssh-ed25519 ");
        assert_eq!(authorized_key_blob(&swapped), Err(Error::BadSshKey));
    }

    #[test]
    fn mpints_are_minimal_and_positive() {
        assert_eq!(mpint(&[0, 0, 0x7f]), vec![0x7f]);
        assert_eq!(mpint(&[0x80, 1]), vec![0, 0x80, 1]);
        assert_eq!(mpint(&[0, 0]), Vec::<u8>::new());
    }

    #[test]
    fn agent_frames() {
        assert_eq!(agent_request(&[11]), AgentRequest::Identities);
        assert_eq!(agent_request(&[11, 0]), AgentRequest::Other);
        assert_eq!(agent_request(&[]), AgentRequest::Other);
        assert_eq!(agent_request(&[17, 1, 2]), AgentRequest::Other);
        let mut sign = vec![13];
        put(&mut sign, b"key");
        put(&mut sign, b"data");
        sign.extend_from_slice(&0u32.to_be_bytes());
        assert_eq!(
            agent_request(&sign),
            AgentRequest::Sign {
                key: b"key".to_vec(),
                data: b"data".to_vec()
            }
        );
        assert_eq!(agent_request(&sign[..sign.len() - 1]), AgentRequest::Other);

        assert_eq!(agent_failure(), vec![0, 0, 0, 1, 5]);
        assert_eq!(agent_body_length(&[0, 0, 0, 1]), Some(1));
        assert_eq!(agent_body_length(&[0, 0, 0, 0]), None);
        assert_eq!(agent_body_length(&[0, 4, 0, 1]), None);
        let list = agent_identities(&[(b"blob".to_vec(), "c".into())]);
        assert_eq!(
            list,
            [
                &[0, 0, 0, 18, 12, 0, 0, 0, 1][..],
                &[0, 0, 0, 4],
                b"blob",
                &[0, 0, 0, 1],
                b"c"
            ]
            .concat()
        );
        assert_eq!(
            agent_signature(b"sig"),
            [&[0, 0, 0, 8, 14, 0, 0, 0, 3][..], b"sig"].concat()
        );
    }
}
