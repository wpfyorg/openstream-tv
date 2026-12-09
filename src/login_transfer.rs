//! Portable encrypted provider-login transfer.
//!
//! One versioned file format shared by the Rust server and the Android app. The file is an
//! authenticated-encrypted JSON document; the header (magic, format version, KDF/AEAD identifiers,
//! work factor, salt and nonce) is the AEAD additional data, so a parameter or version change can
//! never decrypt as another format.
//!
//! Only complete, non-expired JioTV and JioTV+ sessions are portable. Device identity is never
//! exported: it belongs to the installation the session was issued to. An importer binds a
//! transferred session to its own installation identity and then uses the provider's ordinary
//! validation/refresh path. A provider that rejects the transferred tokens still requires a fresh
//! sign-in; nothing here bypasses OTP, device binding or entitlements.
//!
//! The passphrase or six-digit PIN is stretched with PBKDF2-HMAC-SHA256 (600,000 iterations) and
//! protects an AES-256-GCM record. The file can be attacked offline, so a long passphrase is
//! stronger; a PIN is accepted for easier TV entry. The UI never stores either. See
//! `docs/account-provider-login-transfer/index.md`.

use crate::extras;
use crate::television;
use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use serde_json::{Map, Value};
use std::collections::BTreeSet;
use std::time::{SystemTime, UNIX_EPOCH};
use zeroize::{Zeroize, Zeroizing};

/// "OSTVXFER" — a file produced by another tool is rejected before any KDF work.
const MAGIC: &[u8; 8] = b"OSTVXFER";
const FORMAT_VERSION: u8 = 1;
const KDF_PBKDF2_HMAC_SHA256: u8 = 1;
const AEAD_AES_256_GCM: u8 = 1;
const RESERVED_FLAGS: u8 = 0;

/// OWASP's current PBKDF2-HMAC-SHA256 recommendation. Fixed in the format: a file may not ask the
/// importer to spend either less or more work than this.
pub const KDF_ITERATIONS: u32 = 600_000;
const SALT_LEN: usize = 32;
const NONCE_LEN: usize = 12;
const TAG_LEN: usize = 16;

const HEADER_LEN: usize = 8 + 1 + 1 + 1 + 1 + 4 + 1 + SALT_LEN + 1 + NONCE_LEN + 4;

/// A complete header, ciphertext and tag. Smaller files are truncated before decryption.
pub const MIN_FILE_BYTES: usize = HEADER_LEN + TAG_LEN;
/// Provider sessions are small token sets; a larger file is not this format's data.
pub const MAX_FILE_BYTES: usize = 256 * 1024;

const MAX_SESSIONS: usize = 8;
const MAX_CREDENTIALS: usize = 16;
const MAX_VALUE_BYTES: usize = 4096;

/// A six-digit PIN is allowed for TV entry but is easier to guess offline; a long passphrase is
/// stronger. The UI keeps the same rule.
pub const MIN_PASSPHRASE_CHARS: usize = 12;
pub const PIN_CHARS: usize = 6;
const MAX_PASSPHRASE_BYTES: usize = 1024;

fn is_six_digit_pin(passphrase: &str) -> bool {
    passphrase.len() == PIN_CHARS && passphrase.bytes().all(|byte| byte.is_ascii_digit())
}

/// Year 9999 in epoch seconds/millis. Values beyond this are not plausible provider sessions and
/// would make date formatting or arithmetic unreliable across languages.
pub const MAX_EPOCH_SECONDS: u64 = 253_402_300_799;
pub const MAX_EPOCH_MILLIS: u64 = MAX_EPOCH_SECONDS * 1000;

const TRANSFER_FORMAT: &str = "openstream-provider-login-transfer";

const JIOTV_KEYS: [&str; 5] = ["accessToken", "crm", "refreshToken", "ssoToken", "uniqueId"];
const JIOTV_PLUS_KEYS: [&str; 7] = [
    "authToken",
    "number",
    "refreshToken",
    "ssoToken",
    "subscriberId",
    "unique",
    "userId",
];

/// Why a transfer file was refused. Messages stay coarse: none carries a credential or passphrase.
#[derive(Debug, thiserror::Error)]
pub enum TransferError {
    #[error("the passphrase must be a six-digit PIN, or at least 12 characters, at most 1024 UTF-8 bytes, not only digits, and not only whitespace")]
    WeakPassphrase,
    #[error("the file is not an OpenStream provider login transfer")]
    UnsupportedFormat,
    #[error("the file uses an unsupported format version")]
    UnsupportedVersion,
    #[error("the file uses unsupported cryptographic parameters")]
    UnsupportedParameters,
    #[error("the file is damaged or the passphrase is wrong")]
    DecryptFailed,
    #[error("the file is too large")]
    TooLarge,
    #[error("the file is incomplete")]
    Truncated,
    #[error("the file contains an unsupported provider")]
    UnsupportedProvider,
    #[error("the file contains an invalid provider session")]
    InvalidSession,
    #[error("no transferable provider login is selected")]
    NoSessions,
    #[error("the provider session has expired; sign in again")]
    ExpiredSession,
    #[error("the provider session cannot be transferred safely")]
    NonPortableSession,
    #[error("a provider login already exists on this destination; sign out first")]
    ExistingSession,
    #[error("that provider is disabled on this destination")]
    ProviderDisabled,
    #[error("the system clock is before the Unix epoch")]
    Clock,
    #[error("another provider login transfer is already running")]
    Busy,
    #[error("the transfer file could not be encoded")]
    Encode,
    #[error("the provider session could not be saved")]
    Storage,
    #[error("the provider session was saved but not made durable; a restart may lose it")]
    NotDurable,
    #[error("the transfer operation could not be completed")]
    Internal,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub enum TransferProvider {
    JioTv,
    JioTvPlus,
}

impl TransferProvider {
    pub fn wire_id(self) -> &'static str {
        match self {
            TransferProvider::JioTv => "jiotv",
            TransferProvider::JioTvPlus => "jiotv_plus",
        }
    }

    pub fn display_name(self) -> &'static str {
        match self {
            TransferProvider::JioTv => "JioTV",
            TransferProvider::JioTvPlus => "JioTV+",
        }
    }

    pub fn from_wire_id(value: &str) -> Option<Self> {
        match value {
            "jiotv" => Some(TransferProvider::JioTv),
            "jiotv_plus" => Some(TransferProvider::JioTvPlus),
            _ => None,
        }
    }

    fn credential_keys(self) -> &'static [&'static str] {
        match self {
            TransferProvider::JioTv => &JIOTV_KEYS,
            TransferProvider::JioTvPlus => &JIOTV_PLUS_KEYS,
        }
    }
}

/// One provider's portable token set. Device identity is deliberately absent.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TransferSession {
    pub provider: TransferProvider,
    pub issued_at_epoch_millis: u64,
    pub expires_at_epoch_millis: Option<u64>,
    /// Credential keys are restricted to the provider's portable set and sorted for deterministic
    /// encoding.
    pub credentials: Vec<(String, String)>,
}

impl TransferSession {
    pub fn new(
        provider: TransferProvider,
        issued_at_epoch_millis: u64,
        expires_at_epoch_millis: Option<u64>,
        credentials: impl IntoIterator<Item = (String, String)>,
    ) -> Result<Self, TransferError> {
        if issued_at_epoch_millis > MAX_EPOCH_MILLIS {
            return Err(TransferError::InvalidSession);
        }
        if let Some(expires) = expires_at_epoch_millis {
            if expires < issued_at_epoch_millis || expires > MAX_EPOCH_MILLIS {
                return Err(TransferError::InvalidSession);
            }
        }
        let allowed: BTreeSet<&str> = provider.credential_keys().iter().copied().collect();
        let mut values = credentials.into_iter().collect::<Vec<_>>();
        values.sort_by(|a, b| a.0.cmp(&b.0));
        if values.len() > MAX_CREDENTIALS {
            return Err(TransferError::InvalidSession);
        }
        let mut previous: Option<&str> = None;
        for (key, value) in &values {
            if !allowed.contains(key.as_str()) || previous == Some(key.as_str()) {
                return Err(TransferError::InvalidSession);
            }
            previous = Some(key.as_str());
            validate_value(value)?;
        }
        Ok(Self {
            provider,
            issued_at_epoch_millis,
            expires_at_epoch_millis,
            credentials: values,
        })
    }

    pub fn value(&self, key: &str) -> Option<&str> {
        self.credentials
            .iter()
            .find(|(name, _)| name == key)
            .map(|(_, value)| value.as_str())
    }

    /// Rejects an incomplete token set. Shared by the exporter and the importer.
    pub(crate) fn validate_complete(&self) -> Result<(), TransferError> {
        let required: &[&str] = match self.provider {
            TransferProvider::JioTv => {
                &["accessToken", "crm", "refreshToken", "ssoToken", "uniqueId"]
            }
            TransferProvider::JioTvPlus => &[
                "authToken",
                "number",
                "refreshToken",
                "ssoToken",
                "subscriberId",
                "unique",
                "userId",
            ],
        };
        for key in required {
            if self.value(key).map(str::is_empty).unwrap_or(true) {
                return Err(TransferError::NonPortableSession);
            }
        }
        if self.provider == TransferProvider::JioTvPlus
            && self
                .value("authToken")
                .and_then(token_expiry_seconds)
                .is_some_and(|expiry| {
                    std::time::UNIX_EPOCH
                        .checked_add(std::time::Duration::from_secs(expiry))
                        .is_none()
                })
        {
            return Err(TransferError::InvalidSession);
        }
        Ok(())
    }

    pub(crate) fn is_expired_at(&self, now_epoch_millis: u64) -> bool {
        self.expires_at_epoch_millis
            .map(|expires| now_epoch_millis >= expires)
            .unwrap_or(false)
    }
}

impl Drop for TransferSession {
    fn drop(&mut self) {
        for (key, value) in &mut self.credentials {
            key.zeroize();
            value.zeroize();
        }
    }
}

/// The authenticated plaintext document.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TransferDocument {
    pub exported_at_epoch_seconds: u64,
    pub sessions: Vec<TransferSession>,
}

impl TransferDocument {
    pub fn new(
        exported_at_epoch_seconds: u64,
        sessions: Vec<TransferSession>,
    ) -> Result<Self, TransferError> {
        if exported_at_epoch_seconds > MAX_EPOCH_SECONDS {
            return Err(TransferError::InvalidSession);
        }
        if sessions.is_empty() {
            return Err(TransferError::NoSessions);
        }
        if sessions.len() > MAX_SESSIONS {
            return Err(TransferError::InvalidSession);
        }
        let mut seen = BTreeSet::new();
        for session in &sessions {
            if !seen.insert(session.provider) {
                return Err(TransferError::InvalidSession);
            }
            session.validate_complete()?;
        }
        Ok(Self {
            exported_at_epoch_seconds,
            sessions,
        })
    }

    pub fn session(&self, provider: TransferProvider) -> Option<&TransferSession> {
        self.sessions.iter().find(|s| s.provider == provider)
    }
}

#[cfg(test)]
pub fn now_epoch_millis() -> u64 {
    now_epoch_millis_checked().unwrap_or(0)
}

/// Export/import must not run with a pre-epoch or unsynchronized clock: an expired JWT would look
/// unexpired and `issuedAt` would be meaningless.
pub fn now_epoch_millis_checked() -> Result<u64, TransferError> {
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis().min(u128::from(u64::MAX)) as u64)
        .map_err(|_| TransferError::Clock)?;
    if now > MAX_EPOCH_MILLIS {
        return Err(TransferError::Clock);
    }
    Ok(now)
}

#[cfg(test)]
pub fn now_epoch_seconds() -> u64 {
    now_epoch_millis() / 1000
}

/// Rejects a passphrase the UI must never accept. The contract is shared with Kotlin and the web
/// UI: a six-digit ASCII PIN, or at least 12 Unicode scalar values, at most 1024 UTF-8 bytes, not
/// only ASCII digits, and not entirely Unicode White_Space.
pub fn validate_passphrase(passphrase: &str) -> Result<(), TransferError> {
    if is_six_digit_pin(passphrase) {
        return Ok(());
    }
    if passphrase.len() > MAX_PASSPHRASE_BYTES
        || passphrase.chars().count() < MIN_PASSPHRASE_CHARS
        || passphrase.chars().all(|c| c.is_ascii_digit())
        || passphrase.chars().all(char::is_whitespace)
    {
        return Err(TransferError::WeakPassphrase);
    }
    Ok(())
}

/// Encrypts a document with fresh salt and nonce.
pub fn encrypt_document(
    document: &TransferDocument,
    passphrase: &str,
) -> Result<Vec<u8>, TransferError> {
    use rand::RngCore;
    let mut salt = [0u8; SALT_LEN];
    let mut nonce = [0u8; NONCE_LEN];
    rand::thread_rng().fill_bytes(&mut salt);
    rand::thread_rng().fill_bytes(&mut nonce);
    encrypt_document_with_params(document, passphrase, &salt, &nonce)
}

/// Deterministic entry point used by the interoperability vectors. Production callers use
/// [`encrypt_document`], which supplies a random salt and nonce.
pub fn encrypt_document_with_params(
    document: &TransferDocument,
    passphrase: &str,
    salt: &[u8; SALT_LEN],
    nonce: &[u8; NONCE_LEN],
) -> Result<Vec<u8>, TransferError> {
    validate_passphrase(passphrase)?;
    let plaintext = canonical_plaintext(document)?;
    let header = build_header(salt, nonce, plaintext.len() + TAG_LEN)?;
    let mut key = Zeroizing::new([0u8; 32]);
    derive_key(passphrase, salt, &mut key)?;
    let cipher = Aes256Gcm::new_from_slice(&*key).map_err(|_| TransferError::Encode)?;
    let ciphertext = cipher
        .encrypt(
            Nonce::from_slice(nonce),
            Payload {
                msg: plaintext.as_slice(),
                aad: &header,
            },
        )
        .map_err(|_| TransferError::Encode)?;
    let mut file = Vec::with_capacity(header.len() + ciphertext.len());
    file.extend_from_slice(&header);
    file.extend_from_slice(&ciphertext);
    Ok(file)
}

/// Decrypts and strictly validates a transfer file. No allocation or KDF work happens before the
/// header and file bounds are checked.
pub fn decrypt_document(file: &[u8], passphrase: &str) -> Result<TransferDocument, TransferError> {
    validate_passphrase(passphrase)?;
    if file.len() > MAX_FILE_BYTES {
        return Err(TransferError::TooLarge);
    }
    if file.len() < MIN_FILE_BYTES {
        return Err(TransferError::Truncated);
    }
    if &file[..MAGIC.len()] != MAGIC {
        return Err(TransferError::UnsupportedFormat);
    }
    let mut cursor = MAGIC.len();
    let version = take_u8(file, &mut cursor)?;
    if version != FORMAT_VERSION {
        return Err(TransferError::UnsupportedVersion);
    }
    let kdf = take_u8(file, &mut cursor)?;
    let aead = take_u8(file, &mut cursor)?;
    let flags = take_u8(file, &mut cursor)?;
    if kdf != KDF_PBKDF2_HMAC_SHA256 || aead != AEAD_AES_256_GCM || flags != RESERVED_FLAGS {
        return Err(TransferError::UnsupportedParameters);
    }
    let iterations = take_u32(file, &mut cursor)?;
    if iterations != KDF_ITERATIONS {
        return Err(TransferError::UnsupportedParameters);
    }
    let salt_len = take_u8(file, &mut cursor)? as usize;
    if salt_len != SALT_LEN {
        return Err(TransferError::UnsupportedParameters);
    }
    let salt = take(file, &mut cursor, salt_len)?;
    let nonce_len = take_u8(file, &mut cursor)? as usize;
    if nonce_len != NONCE_LEN {
        return Err(TransferError::UnsupportedParameters);
    }
    let nonce = take(file, &mut cursor, nonce_len)?;
    let ciphertext_len = take_u32(file, &mut cursor)? as usize;
    if cursor != HEADER_LEN {
        return Err(TransferError::UnsupportedParameters);
    }
    let remaining = file
        .len()
        .checked_sub(cursor)
        .ok_or(TransferError::Truncated)?;
    if ciphertext_len < TAG_LEN || ciphertext_len != remaining {
        return Err(TransferError::Truncated);
    }
    let header = &file[..HEADER_LEN];
    let ciphertext = &file[HEADER_LEN..];
    let mut key = Zeroizing::new([0u8; 32]);
    derive_key(passphrase, salt, &mut key)?;
    let cipher =
        Aes256Gcm::new_from_slice(&*key).map_err(|_| TransferError::UnsupportedParameters)?;
    let decrypted = cipher.decrypt(
        Nonce::from_slice(nonce),
        Payload {
            msg: ciphertext,
            aad: header,
        },
    );
    let plaintext = Zeroizing::new(decrypted.map_err(|_| TransferError::DecryptFailed)?);
    parse_plaintext(plaintext.as_slice())
}

fn build_header(
    salt: &[u8; SALT_LEN],
    nonce: &[u8; NONCE_LEN],
    ciphertext_len: usize,
) -> Result<Vec<u8>, TransferError> {
    let ciphertext_len = u32::try_from(ciphertext_len).map_err(|_| TransferError::TooLarge)?;
    if HEADER_LEN
        .checked_add(ciphertext_len as usize)
        .map(|total| total > MAX_FILE_BYTES)
        .unwrap_or(true)
    {
        return Err(TransferError::TooLarge);
    }
    let mut header = Vec::with_capacity(HEADER_LEN);
    header.extend_from_slice(MAGIC);
    header.push(FORMAT_VERSION);
    header.push(KDF_PBKDF2_HMAC_SHA256);
    header.push(AEAD_AES_256_GCM);
    header.push(RESERVED_FLAGS);
    header.extend_from_slice(&KDF_ITERATIONS.to_be_bytes());
    header.push(SALT_LEN as u8);
    header.extend_from_slice(salt);
    header.push(NONCE_LEN as u8);
    header.extend_from_slice(nonce);
    header.extend_from_slice(&ciphertext_len.to_be_bytes());
    debug_assert_eq!(header.len(), HEADER_LEN);
    Ok(header)
}

fn derive_key(
    passphrase: &str,
    salt: &[u8],
    key: &mut Zeroizing<[u8; 32]>,
) -> Result<(), TransferError> {
    let passphrase = Zeroizing::new(passphrase.as_bytes().to_vec());
    pbkdf2::pbkdf2_hmac::<sha2::Sha256>(passphrase.as_slice(), salt, KDF_ITERATIONS, &mut key[..]);
    Ok(())
}

fn take_u8(file: &[u8], cursor: &mut usize) -> Result<u8, TransferError> {
    Ok(take(file, cursor, 1)?[0])
}

fn take_u32(file: &[u8], cursor: &mut usize) -> Result<u32, TransferError> {
    let bytes = take(file, cursor, 4)?;
    Ok(u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
}

fn take<'a>(file: &'a [u8], cursor: &mut usize, len: usize) -> Result<&'a [u8], TransferError> {
    let end = cursor.checked_add(len).ok_or(TransferError::Truncated)?;
    if end > file.len() {
        return Err(TransferError::Truncated);
    }
    let slice = &file[*cursor..end];
    *cursor = end;
    Ok(slice)
}

fn validate_value(value: &str) -> Result<(), TransferError> {
    if value.len() > MAX_VALUE_BYTES {
        return Err(TransferError::InvalidSession);
    }
    if value
        .bytes()
        .any(|b| !(0x20..=0x7e).contains(&b) || b == b'"' || b == b'\\')
    {
        return Err(TransferError::InvalidSession);
    }
    Ok(())
}

/// The exact bytes both implementations encrypt. Values are restricted to safe printable ASCII,
/// keys are fixed, and the field order is part of the format.
pub fn canonical_plaintext(
    document: &TransferDocument,
) -> Result<Zeroizing<Vec<u8>>, TransferError> {
    fn push(out: &mut Vec<u8>, value: &str) {
        out.extend_from_slice(value.as_bytes());
    }
    let capacity = document
        .sessions
        .iter()
        .map(|session| {
            160usize.saturating_add(
                session
                    .credentials
                    .iter()
                    .map(|(key, value)| key.len().saturating_add(value.len()).saturating_add(8))
                    .sum::<usize>(),
            )
        })
        .sum::<usize>()
        .saturating_add(96)
        .min(MAX_FILE_BYTES);
    let mut out = Zeroizing::new(Vec::with_capacity(capacity));
    push(&mut out, "{\"format\":\"");
    push(&mut out, TRANSFER_FORMAT);
    push(&mut out, "\",\"version\":");
    push(&mut out, &FORMAT_VERSION.to_string());
    push(&mut out, ",\"exportedAt\":");
    push(&mut out, &document.exported_at_epoch_seconds.to_string());
    push(&mut out, ",\"sessions\":[");
    for (index, session) in document.sessions.iter().enumerate() {
        if index > 0 {
            push(&mut out, ",");
        }
        push(&mut out, "{\"provider\":\"");
        push(&mut out, session.provider.wire_id());
        push(&mut out, "\",\"issuedAt\":");
        push(&mut out, &session.issued_at_epoch_millis.to_string());
        push(&mut out, ",\"expiresAt\":");
        match session.expires_at_epoch_millis {
            Some(expires) => push(&mut out, &expires.to_string()),
            None => push(&mut out, "null"),
        }
        push(&mut out, ",\"credentials\":{");
        for (credential_index, (key, value)) in session.credentials.iter().enumerate() {
            if credential_index > 0 {
                push(&mut out, ",");
            }
            validate_value(value)?;
            push(&mut out, "\"");
            push(&mut out, key);
            push(&mut out, "\":\"");
            push(&mut out, value);
            push(&mut out, "\"");
        }
        push(&mut out, "}}");
    }
    push(&mut out, "]}");
    Ok(out)
}

fn parse_plaintext(plaintext: &[u8]) -> Result<TransferDocument, TransferError> {
    if plaintext.len() > MAX_FILE_BYTES {
        return Err(TransferError::TooLarge);
    }
    if !json_depth_at_most(plaintext, 8) {
        return Err(TransferError::InvalidSession);
    }
    let root: Value =
        serde_json::from_slice(plaintext).map_err(|_| TransferError::InvalidSession)?;
    let object = root.as_object().ok_or(TransferError::InvalidSession)?;
    if object.get("format").and_then(Value::as_str) != Some(TRANSFER_FORMAT) {
        return Err(TransferError::UnsupportedFormat);
    }
    if object.get("version").and_then(Value::as_u64) != Some(u64::from(FORMAT_VERSION)) {
        return Err(TransferError::UnsupportedVersion);
    }
    require_exact_keys(object, &["format", "version", "exportedAt", "sessions"])?;
    let exported_at = object
        .get("exportedAt")
        .and_then(Value::as_u64)
        .ok_or(TransferError::InvalidSession)?;
    let array = object
        .get("sessions")
        .and_then(Value::as_array)
        .ok_or(TransferError::InvalidSession)?;
    if array.len() > MAX_SESSIONS {
        return Err(TransferError::InvalidSession);
    }
    let mut sessions = Vec::with_capacity(array.len());
    for node in array {
        let session = node.as_object().ok_or(TransferError::InvalidSession)?;
        require_exact_keys(
            session,
            &["provider", "issuedAt", "expiresAt", "credentials"],
        )?;
        let provider = session
            .get("provider")
            .and_then(Value::as_str)
            .and_then(TransferProvider::from_wire_id)
            .ok_or(TransferError::UnsupportedProvider)?;
        let issued_at = session
            .get("issuedAt")
            .and_then(Value::as_u64)
            .ok_or(TransferError::InvalidSession)?;
        let expires_at = match session.get("expiresAt") {
            Some(Value::Null) => None,
            Some(value) => Some(value.as_u64().ok_or(TransferError::InvalidSession)?),
            None => return Err(TransferError::InvalidSession),
        };
        let credentials = session
            .get("credentials")
            .and_then(Value::as_object)
            .ok_or(TransferError::InvalidSession)?;
        if credentials.is_empty() || credentials.len() > MAX_CREDENTIALS {
            return Err(TransferError::InvalidSession);
        }
        let allowed: BTreeSet<&str> = provider.credential_keys().iter().copied().collect();
        let mut values = Vec::with_capacity(credentials.len());
        for (key, value) in credentials {
            if !allowed.contains(key.as_str()) {
                return Err(TransferError::InvalidSession);
            }
            let value = value.as_str().ok_or(TransferError::InvalidSession)?;
            validate_value(value)?;
            values.push((key.clone(), value.to_string()));
        }
        sessions.push(TransferSession::new(
            provider, issued_at, expires_at, values,
        )?);
    }
    let document = TransferDocument::new(exported_at, sessions)?;
    let canonical = canonical_plaintext(&document)?;
    if canonical.as_slice() != plaintext {
        return Err(TransferError::InvalidSession);
    }
    Ok(document)
}

/// Rejects deeply nested JSON before the parser can recurse on it. The canonical document is
/// three levels deep.
fn json_depth_at_most(bytes: &[u8], limit: usize) -> bool {
    let mut depth = 0usize;
    let mut in_string = false;
    let mut escaped = false;
    for byte in bytes {
        let char = *byte;
        if in_string {
            match (escaped, char) {
                (true, _) => escaped = false,
                (false, b'\\') => escaped = true,
                (false, b'"') => in_string = false,
                _ => {}
            }
            continue;
        }
        match char {
            b'"' => in_string = true,
            b'{' | b'[' => {
                depth += 1;
                if depth > limit {
                    return false;
                }
            }
            b'}' | b']' => {
                if depth == 0 {
                    return false;
                }
                depth -= 1;
            }
            _ => {}
        }
    }
    !in_string && depth == 0
}

fn require_exact_keys(object: &Map<String, Value>, expected: &[&str]) -> Result<(), TransferError> {
    if object.len() != expected.len() || !expected.iter().all(|key| object.contains_key(*key)) {
        return Err(TransferError::InvalidSession);
    }
    Ok(())
}

/// Builds the portable JioTV session from the server's stored credentials. Device identity and
/// refresh timestamps are intentionally dropped.
pub fn jiotv_transfer_session(
    credentials: &television::Credentials,
    now_epoch_millis: u64,
) -> Result<TransferSession, TransferError> {
    let expires = token_expiry_epoch_millis(&credentials.access_token);
    if expires.map(|exp| now_epoch_millis >= exp).unwrap_or(false) {
        return Err(TransferError::ExpiredSession);
    }
    TransferSession::new(
        TransferProvider::JioTv,
        now_epoch_millis,
        expires,
        [
            ("accessToken".to_string(), credentials.access_token.clone()),
            ("crm".to_string(), credentials.crm.clone()),
            (
                "refreshToken".to_string(),
                credentials.refresh_token.clone(),
            ),
            ("ssoToken".to_string(), credentials.sso_token.clone()),
            ("uniqueId".to_string(), credentials.unique_id.clone()),
        ],
    )
}

/// Builds the portable JioTV+ session. Device identity (`extras_device`) never enters the file.
pub fn jiotv_plus_transfer_session(
    credentials: &extras::Credentials,
    now_epoch_millis: u64,
) -> Result<TransferSession, TransferError> {
    let expires = token_expiry_epoch_millis(&credentials.auth_token);
    if expires.map(|exp| now_epoch_millis >= exp).unwrap_or(false) {
        return Err(TransferError::ExpiredSession);
    }
    TransferSession::new(
        TransferProvider::JioTvPlus,
        now_epoch_millis,
        expires,
        [
            ("authToken".to_string(), credentials.auth_token.clone()),
            ("number".to_string(), credentials.number.clone()),
            (
                "refreshToken".to_string(),
                credentials.refresh_token.clone(),
            ),
            ("ssoToken".to_string(), credentials.sso_token.clone()),
            (
                "subscriberId".to_string(),
                credentials.subscriber_id.clone(),
            ),
            ("unique".to_string(), credentials.unique.clone()),
            ("userId".to_string(), credentials.user_id.clone()),
        ],
    )
}

fn token_expiry_epoch_millis(token: &str) -> Option<u64> {
    let exp = token_expiry_seconds(token)?;
    (exp <= MAX_EPOCH_SECONDS).then(|| exp * 1000)
}

fn token_expiry_seconds(token: &str) -> Option<u64> {
    let parts: Vec<&str> = token.split('.').collect();
    if parts.len() != 3 {
        return None;
    }
    let mut payload = Zeroizing::new(Vec::with_capacity(parts[1].len().saturating_add(3)));
    payload.extend_from_slice(parts[1].as_bytes());
    while !payload.len().is_multiple_of(4) {
        payload.push(b'=');
    }
    use base64::Engine;
    let decoded = Zeroizing::new(
        base64::engine::general_purpose::URL_SAFE
            .decode(payload.as_slice())
            .or_else(|_| {
                base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(payload.as_slice())
            })
            .ok()?,
    );
    let claims: Value = serde_json::from_slice(&decoded).ok()?;
    claims.get("exp")?.as_u64()
}

#[cfg(test)]
mod tests {
    use super::*;

    const PASSPHRASE: &str = "correct horse battery staple 2026";
    const PIN: &str = "000123";

    fn jiotv_session() -> TransferSession {
        TransferSession::new(
            TransferProvider::JioTv,
            1_700_000_000_000,
            Some(1_900_000_000_000),
            [
                ("accessToken", "synthetic-access-token"),
                ("crm", "1000000001"),
                ("refreshToken", "synthetic-refresh-token"),
                ("ssoToken", "synthetic-sso-token"),
                ("uniqueId", "synthetic-unique-id"),
            ]
            .into_iter()
            .map(|(k, v)| (k.to_string(), v.to_string())),
        )
        .unwrap()
    }

    fn document() -> TransferDocument {
        TransferDocument::new(
            1_700_000_000,
            vec![
                jiotv_session(),
                TransferSession::new(
                    TransferProvider::JioTvPlus,
                    1_700_000_000_000,
                    Some(1_900_000_000_000),
                    [
                        ("authToken", "synthetic-plus-auth"),
                        ("number", "919000000000"),
                        ("refreshToken", "synthetic-plus-refresh"),
                        ("ssoToken", "synthetic-plus-sso"),
                        ("subscriberId", "synthetic-plus-sub"),
                        ("unique", "synthetic-plus-unique"),
                        ("userId", "synthetic-plus-user"),
                    ]
                    .into_iter()
                    .map(|(k, v)| (k.to_string(), v.to_string())),
                )
                .unwrap(),
            ],
        )
        .unwrap()
    }

    fn fixed_salt() -> [u8; SALT_LEN] {
        std::array::from_fn(|index| index as u8)
    }

    fn fixed_nonce() -> [u8; NONCE_LEN] {
        std::array::from_fn(|index| (0xa0 + index) as u8)
    }

    #[test]
    fn a_document_round_trips_through_the_encrypted_format() {
        let file = encrypt_document(&document(), PASSPHRASE).unwrap();
        assert!(file.starts_with(MAGIC));
        assert_eq!(decrypt_document(&file, PASSPHRASE).unwrap(), document());
    }

    #[test]
    fn transfer_rejects_a_tv_plus_access_expiry_outside_the_clock_range() {
        use base64::Engine;
        let mut document = document();
        let plus = document
            .sessions
            .iter_mut()
            .find(|session| session.provider == TransferProvider::JioTvPlus)
            .unwrap();
        let token = plus
            .credentials
            .iter_mut()
            .find(|(name, _)| name == "authToken")
            .unwrap();
        let payload = base64::engine::general_purpose::URL_SAFE_NO_PAD
            .encode(format!(r#"{{"exp":{}}}"#, u64::MAX));
        token.1 = format!("header.{payload}.signature");
        assert!(matches!(
            plus.validate_complete(),
            Err(TransferError::InvalidSession)
        ));
    }

    #[test]
    fn deterministic_vector_is_stable() {
        // Regenerate the committed interoperability vector with:
        //   cargo test login_transfer::tests::write_interop_fixture -- --ignored --nocapture
        let file =
            encrypt_document_with_params(&document(), PASSPHRASE, &fixed_salt(), &fixed_nonce())
                .unwrap();
        use sha2::Digest;
        let digest = sha2::Sha256::digest(&file);
        assert_eq!(
            hex::encode(digest),
            "e10589d31f9fe7a255805137e019e869e883a40681f27c78d50a5297ae9bc41d",
            "the deterministic transfer vector changed; update the format documentation and both implementations"
        );
    }

    #[test]
    #[ignore = "writes the committed interoperability fixtures"]
    fn write_interop_fixture() {
        let first =
            encrypt_document_with_params(&document(), PASSPHRASE, &fixed_salt(), &fixed_nonce())
                .unwrap();
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures/provider-login-transfer/v1-rust-to-android.ostv");
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, first).unwrap();

        let second_document = TransferDocument::new(1_700_000_100, vec![jiotv_session()]).unwrap();
        let second_salt: [u8; SALT_LEN] = std::array::from_fn(|index| (0x10 + index) as u8);
        let second_nonce: [u8; NONCE_LEN] = std::array::from_fn(|index| (0xb0 + index) as u8);
        let second =
            encrypt_document_with_params(&second_document, PASSPHRASE, &second_salt, &second_nonce)
                .unwrap();
        let second_path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures/provider-login-transfer/v1-android-to-rust.ostv");
        std::fs::write(second_path, second).unwrap();

        let pin =
            encrypt_document_with_params(&document(), PIN, &fixed_salt(), &fixed_nonce()).unwrap();
        let pin_path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures/provider-login-transfer/v1-pin-leading-zero.ostv");
        std::fs::write(pin_path, pin).unwrap();
    }

    #[test]
    fn committed_interoperability_vectors_decrypt_and_reencrypt() {
        let fixture_dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures/provider-login-transfer");
        let first = std::fs::read(fixture_dir.join("v1-rust-to-android.ostv")).unwrap();
        let decoded = decrypt_document(&first, PASSPHRASE).unwrap();
        assert_eq!(decoded.sessions.len(), 2);
        assert_eq!(
            encrypt_document_with_params(&decoded, PASSPHRASE, &fixed_salt(), &fixed_nonce())
                .unwrap(),
            first
        );

        let second = std::fs::read(fixture_dir.join("v1-android-to-rust.ostv")).unwrap();
        let decoded = decrypt_document(&second, PASSPHRASE).unwrap();
        assert_eq!(decoded.sessions.len(), 1);
        assert_eq!(decoded.sessions[0].provider, TransferProvider::JioTv);
        let second_salt: [u8; SALT_LEN] = std::array::from_fn(|index| (0x10 + index) as u8);
        let second_nonce: [u8; NONCE_LEN] = std::array::from_fn(|index| (0xb0 + index) as u8);
        assert_eq!(
            encrypt_document_with_params(&decoded, PASSPHRASE, &second_salt, &second_nonce)
                .unwrap(),
            second
        );
    }

    #[test]
    fn committed_pin_vector_round_trips_with_a_leading_zero() {
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures/provider-login-transfer/v1-pin-leading-zero.ostv");
        let file = std::fs::read(path).unwrap();
        let decoded = decrypt_document(&file, PIN).unwrap();
        assert_eq!(decoded, document());
        assert_eq!(
            encrypt_document_with_params(&decoded, PIN, &fixed_salt(), &fixed_nonce()).unwrap(),
            file
        );
        assert!(matches!(
            decrypt_document(&file, "000124"),
            Err(TransferError::DecryptFailed)
        ));
    }

    #[test]
    fn a_wrong_passphrase_is_rejected_without_leaking_plaintext() {
        let file = encrypt_document(&document(), PASSPHRASE).unwrap();
        let error = decrypt_document(&file, "another long enough passphrase").unwrap_err();
        assert!(matches!(error, TransferError::DecryptFailed));
    }

    #[test]
    fn tampering_with_the_header_or_ciphertext_is_rejected() {
        let file = encrypt_document(&document(), PASSPHRASE).unwrap();
        for index in [0, 8, 20, file.len() - 1] {
            let mut tampered = file.clone();
            tampered[index] ^= 0x01;
            let error = decrypt_document(&tampered, PASSPHRASE).unwrap_err();
            assert!(
                matches!(
                    error,
                    TransferError::DecryptFailed
                        | TransferError::UnsupportedFormat
                        | TransferError::UnsupportedVersion
                        | TransferError::UnsupportedParameters
                ),
                "index {index} produced {error:?}"
            );
        }
    }

    #[test]
    fn unsupported_parameters_and_bounds_are_rejected_before_decryption() {
        let file = encrypt_document(&document(), PASSPHRASE).unwrap();
        let mut wrong_version = file.clone();
        wrong_version[8] = 2;
        assert!(matches!(
            decrypt_document(&wrong_version, PASSPHRASE),
            Err(TransferError::UnsupportedVersion)
        ));

        let mut wrong_iterations = file.clone();
        let iterations = KDF_ITERATIONS + 1;
        wrong_iterations[12..16].copy_from_slice(&iterations.to_be_bytes());
        assert!(matches!(
            decrypt_document(&wrong_iterations, PASSPHRASE),
            Err(TransferError::UnsupportedParameters)
        ));

        let mut oversized = file.clone();
        oversized.extend(std::iter::repeat_n(0, MAX_FILE_BYTES));
        assert!(matches!(
            decrypt_document(&oversized, PASSPHRASE),
            Err(TransferError::TooLarge)
        ));
        assert!(matches!(
            decrypt_document(&file[..MIN_FILE_BYTES - 1], PASSPHRASE),
            Err(TransferError::Truncated)
        ));
    }

    #[test]
    fn passphrase_limits_use_scalars_and_utf8_bytes() {
        assert!(validate_passphrase(&"😀".repeat(12)).is_ok());
        assert!(matches!(
            validate_passphrase(&"😀".repeat(6)),
            Err(TransferError::WeakPassphrase)
        ));
        assert!(validate_passphrase(&"a".repeat(1024)).is_ok());
        assert!(matches!(
            validate_passphrase(&"a".repeat(1025)),
            Err(TransferError::WeakPassphrase)
        ));
        assert!(matches!(
            validate_passphrase(&"\u{00A0}".repeat(12)),
            Err(TransferError::WeakPassphrase)
        ));
    }

    #[test]
    fn canonical_parser_rejects_whitespace_duplicates_and_trailing_data() {
        let canonical = canonical_plaintext(&document()).unwrap();
        let text = String::from_utf8(canonical.to_vec()).unwrap();

        let spaced = text.replace("\"version\":1", "\"version\": 1");
        assert!(matches!(
            parse_plaintext(spaced.as_bytes()),
            Err(TransferError::InvalidSession)
        ));
        let duplicate = text.replace("\"version\":1", "\"version\":1,\"version\":1");
        assert!(matches!(
            parse_plaintext(duplicate.as_bytes()),
            Err(TransferError::InvalidSession)
        ));
        let trailing = format!("{text} ");
        assert!(matches!(
            parse_plaintext(trailing.as_bytes()),
            Err(TransferError::InvalidSession)
        ));
    }

    #[test]
    fn timestamps_are_nonnegative_and_bounded() {
        assert!(matches!(
            TransferDocument::new(u64::MAX, vec![jiotv_session()]),
            Err(TransferError::InvalidSession)
        ));
        assert!(matches!(
            TransferSession::new(
                TransferProvider::JioTv,
                MAX_EPOCH_MILLIS + 1,
                None,
                [
                    ("accessToken", "a"),
                    ("crm", "c"),
                    ("refreshToken", "r"),
                    ("ssoToken", "s"),
                    ("uniqueId", "u"),
                ]
                .into_iter()
                .map(|(key, value)| (key.to_string(), value.to_string())),
            ),
            Err(TransferError::InvalidSession)
        ));
    }

    #[test]
    fn weak_passphrases_are_refused() {
        for passphrase in [
            "short",
            "1234567890123456",
            "            ",
            "",
            "12345",
            "1234567",
            " 123456",
            "123456 ",
            "123456\n",
            "+12345",
            "-12345",
            "１２３４５６",
        ] {
            assert!(matches!(
                validate_passphrase(passphrase),
                Err(TransferError::WeakPassphrase)
            ));
        }
        assert!(validate_passphrase(PASSPHRASE).is_ok());
    }

    #[test]
    fn six_ascii_digits_are_accepted_as_a_pin() {
        for pin in ["000000", "000123", "999999"] {
            assert!(validate_passphrase(pin).is_ok(), "{pin}");
        }
    }

    #[test]
    fn unknown_fields_provider_and_device_keys_are_rejected() {
        let plaintext = canonical_plaintext(&document()).unwrap();
        let text = String::from_utf8(plaintext.to_vec()).unwrap();

        let unknown = text.replace("\"exportedAt\":", "\"unknown\":true,\"exportedAt\":");
        assert!(matches!(
            parse_plaintext(unknown.as_bytes()),
            Err(TransferError::InvalidSession)
        ));

        let device = text.replace(
            "\"accessToken\":\"synthetic-access-token\"",
            "\"accessToken\":\"synthetic-access-token\",\"deviceId\":\"stolen-device\"",
        );
        assert!(matches!(
            parse_plaintext(device.as_bytes()),
            Err(TransferError::InvalidSession)
        ));

        let provider = text.replace("\"provider\":\"jiotv_plus\"", "\"provider\":\"fastway\"");
        assert!(matches!(
            parse_plaintext(provider.as_bytes()),
            Err(TransferError::UnsupportedProvider)
        ));
    }

    #[test]
    fn incomplete_and_duplicate_sessions_are_not_portable() {
        assert!(matches!(
            TransferSession::new(
                TransferProvider::JioTv,
                0,
                None,
                [("accessToken".to_string(), "only".to_string())],
            )
            .unwrap()
            .validate_complete(),
            Err(TransferError::NonPortableSession)
        ));
        assert!(matches!(
            TransferDocument::new(0, vec![jiotv_session(), jiotv_session()]),
            Err(TransferError::InvalidSession)
        ));
    }

    #[test]
    fn opaque_tokens_are_transferable_for_the_provider_to_decide() {
        let creds = television::Credentials {
            access_token: "not-a-jwt".into(),
            sso_token: "sso".into(),
            refresh_token: "refresh".into(),
            crm: "crm".into(),
            unique_id: "unique".into(),
        };
        // An opaque token has no known expiry and may still be transferred for the provider to
        // accept or reject.
        assert!(jiotv_transfer_session(&creds, 1_700_000_000_000).is_ok());
    }

    #[test]
    fn canonical_plaintext_is_stable_and_safe() {
        let text = String::from_utf8(canonical_plaintext(&document()).unwrap().to_vec()).unwrap();
        assert!(text.starts_with(
            "{\"format\":\"openstream-provider-login-transfer\",\"version\":1,\"exportedAt\":"
        ));
        assert!(text.contains("\"provider\":\"jiotv\""));
        assert!(text.contains("\"provider\":\"jiotv_plus\""));
        assert!(!text.contains("deviceId"));
        assert_eq!(parse_plaintext(text.as_bytes()).unwrap(), document());
    }
}
