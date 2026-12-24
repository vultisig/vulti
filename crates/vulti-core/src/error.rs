use thiserror::Error;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum Error {
    #[error("device id must be non-zero and unique")]
    BadDeviceId,
    #[error("invalid threshold or member set")]
    BadThreshold,
    #[error("invalid curve point")]
    BadPoint,
    #[error("dealing from device {0} is invalid")]
    BadDealing(u8),
    #[error("share from device {0} does not match its commitments")]
    BadShare(u8),
    #[error("missing dealing or share from device {0}")]
    Missing(u8),
    #[error("reshare does not preserve the vault key")]
    GroupKeyChanged,
    #[error("partial unlock from device {0} failed verification")]
    BadPartial(u8),
    #[error("partial unlock is from a different share epoch")]
    EpochMismatch,
    #[error("not enough devices: need {need}, have {have}")]
    NotEnoughDevices { need: usize, have: usize },
    #[error("sealed data is malformed")]
    Malformed,
    #[error("decryption failed")]
    Decrypt,
    #[error("the other device is not one of this vault's devices")]
    UnknownDevice,
    #[error("handshake failed: the other device could not prove who it is")]
    HandshakeFailed,
    #[error("a record removal was not signed by an unlocked session of this vault")]
    BadRetirement,
    #[error("no such record or entry")]
    NoSuchRecord,
    #[error("invalid host name")]
    BadHost,
    #[error("file is larger than 16 MB")]
    FileTooLarge,
    #[error("invalid vault name")]
    BadVaultName,
    #[error("invalid one-time-code secret or otpauth URI")]
    BadOtpauth,
    #[error("this code needs a second device")]
    CodeNeedsTwoDevices,
    #[error("the one-time code for this login is with the login's owner")]
    CodeWithOwner,
    #[error("Vulti makes codes of 6 to 8 digits with SHA-1, SHA-256 or SHA-512, and this link asks for another kind")]
    CodeNotSupported,
    #[error("invalid passkey request")]
    BadPasskey,
    #[error("this file is not a Vulti backup")]
    NotBackup,
    #[error("this backup is from a version of Vulti this one can't read")]
    BackupVersion,
    #[error("this backup is from another vault, or it was changed")]
    OtherVault,
    #[error("these keys weren't made together")]
    NotAPair,
    #[error("the passphrase is too short")]
    BadPassphrase,
    #[error("That file is not an authenticator export: Vulti reads Aegis and 2FAS exports, Google Authenticator transfer codes, and text files of otpauth:// links.")]
    NotCodeExport,
    #[error("That export is encrypted. Export again without a password (Aegis: unencrypted; 2FAS: without a password), import it, then delete the file.")]
    EncryptedCodeExport,
    #[error("that is not an SSH sign-in or signature Vulti signs")]
    NotSignable,
    #[error("the devices could not make the signature together")]
    SignFailed,
    #[error("this vault's devices have not made their signing key yet")]
    NoSigningRoot,
    #[error("invalid SSH key")]
    BadSshKey,
    #[error("device key operation failed: {0}")]
    DeviceKey(String),
}

pub type Result<T> = core::result::Result<T, Error>;
