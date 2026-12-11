//! Admin-only HTTP surface for portable provider-login transfer.
//!
//! These routes are deliberately stricter than the rest of the admin API: a playlist access key,
//! an auth-disabled server and a cleartext LAN request can never export or import credentials.
//! Mutations also require a same-origin custom header, which a cross-site form or fetch cannot set
//! without a successful CORS preflight (the server sends no CORS headers).
//!
//! Passphrases and decrypted documents live only in request-local memory. Responses and errors
//! never carry a credential, a passphrase or a provider account identifier.

use crate::api::KeyPrefix;
use crate::login_transfer::{
    decrypt_document, encrypt_document, jiotv_plus_transfer_session, jiotv_transfer_session,
    now_epoch_millis_checked, validate_passphrase, TransferDocument, TransferError,
    TransferProvider,
};
use crate::state::AppState;
use axum::body::{to_bytes, Body};
use axum::extract::{ConnectInfo, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Extension;
use axum::Json;
use base64::Engine;
use serde::de::DeserializeOwned;
use serde::Deserialize;
use serde_json::json;
use std::collections::BTreeSet;
use std::net::SocketAddr;
use std::sync::{Arc, OnceLock};
use tokio::sync::Semaphore;
use zeroize::Zeroizing;

type SharedState = Arc<AppState>;

const CSRF_HEADER: &str = "x-openstream-csrf";
const MAX_REQUEST_BYTES: usize = 400_000;
const MAX_BODY_BYTES: usize = 400_000;
/// Two simultaneous PBKDF2 runs are plenty for an interactive admin transfer and leave the
/// blocking pool and CPU available to the rest of the server.
fn kdf_permits() -> &'static Arc<Semaphore> {
    static PERMITS: OnceLock<Arc<Semaphore>> = OnceLock::new();
    PERMITS.get_or_init(|| Arc::new(Semaphore::new(2)))
}

fn kdf_busy() -> bool {
    kdf_permits().available_permits() == 0
}

/// Starts a blocking KDF/encryption job with an owned permit moved into the job. The permit is
/// released when the job actually returns, not when a cancelled request future stops awaiting it.
fn spawn_kdf<T, F>(
    work: F,
) -> Result<tokio::task::JoinHandle<Result<T, TransferError>>, TransferError>
where
    T: Send + 'static,
    F: FnOnce() -> Result<T, TransferError> + Send + 'static,
{
    spawn_with_permit(kdf_permits(), work)
}

fn spawn_with_permit<T, F>(
    permits: &Arc<Semaphore>,
    work: F,
) -> Result<tokio::task::JoinHandle<Result<T, TransferError>>, TransferError>
where
    T: Send + 'static,
    F: FnOnce() -> Result<T, TransferError> + Send + 'static,
{
    let permit = permits
        .clone()
        .try_acquire_owned()
        .map_err(|_| TransferError::Busy)?;
    Ok(tokio::task::spawn_blocking(move || {
        let _permit = permit;
        work()
    }))
}

async fn run_kdf<T, F>(work: F) -> Result<T, TransferError>
where
    T: Send + 'static,
    F: FnOnce() -> Result<T, TransferError> + Send + 'static,
{
    let handle = spawn_kdf(work)?;
    handle.await.map_err(|_| TransferError::Internal)?
}

fn err(status: StatusCode, message: impl Into<String>) -> Response {
    let mut response = (status, Json(json!({"message": message.into()}))).into_response();
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store"),
    );
    response.headers_mut().insert(
        header::X_CONTENT_TYPE_OPTIONS,
        header::HeaderValue::from_static("nosniff"),
    );
    response
}

fn json_no_store(value: serde_json::Value) -> Response {
    let mut response = Json(value).into_response();
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store"),
    );
    response
}

/// Rejects a request that must not be able to see or change provider credentials. `admin` is
/// separate from the playlist key on purpose: a leaked playlist URL grants viewing, not account
/// export.
#[cfg(test)]
#[allow(clippy::result_large_err)] // axum's Response is the natural error type for a guard
fn require_admin_transfer(
    state: &AppState,
    headers: &HeaderMap,
    prefix: &Option<Extension<KeyPrefix>>,
    https: bool,
    peer: &SocketAddr,
) -> Result<(), Response> {
    require_admin_transfer_with_uri(state, headers, prefix, https, peer, None)
}

#[allow(clippy::result_large_err)] // axum's Response is the natural error type for a guard
fn require_admin_transfer_with_uri(
    state: &AppState,
    headers: &HeaderMap,
    prefix: &Option<Extension<KeyPrefix>>,
    https: bool,
    peer: &SocketAddr,
    uri: Option<&axum::http::Uri>,
) -> Result<(), Response> {
    // Duplicate framing headers are ambiguous; fail closed instead of using the first one.
    for name in [
        header::HOST,
        header::ORIGIN,
        header::CONTENT_TYPE,
        header::COOKIE,
    ] {
        if headers.get_all(name).iter().count() > 1 {
            return Err(err(StatusCode::FORBIDDEN, "ambiguous request headers"));
        }
    }
    if headers.get_all("sec-fetch-site").iter().count() > 1 {
        return Err(err(StatusCode::FORBIDDEN, "ambiguous request headers"));
    }
    if state.config.disable_auth {
        return Err(err(
            StatusCode::FORBIDDEN,
            "provider login transfer requires an admin password",
        ));
    }
    if prefix.is_some() {
        return Err(err(
            StatusCode::FORBIDDEN,
            "the playlist key cannot export or import provider logins",
        ));
    }
    let cookie = headers.get(header::COOKIE).and_then(|v| v.to_str().ok());
    if !crate::api::has_session(state, cookie) {
        return Err(err(StatusCode::UNAUTHORIZED, "unauthorized"));
    }
    if !transport_is_secure(headers, https, peer, uri) {
        return Err(err(
            StatusCode::FORBIDDEN,
            "provider login transfer requires direct HTTPS or this machine's localhost",
        ));
    }
    if headers.get(CSRF_HEADER).and_then(|v| v.to_str().ok()) != Some("1") {
        return Err(err(
            StatusCode::FORBIDDEN,
            "provider login transfer needs the same-origin request header",
        ));
    }
    let sec_fetch = single_header(headers, "sec-fetch-site")
        .map_err(|_| err(StatusCode::FORBIDDEN, "ambiguous request headers"))?;
    if sec_fetch
        .map(|value| value.eq_ignore_ascii_case("cross-site"))
        .unwrap_or(false)
    {
        return Err(err(StatusCode::FORBIDDEN, "cross-site request refused"));
    }
    let content_type = single_header(headers, "content-type")
        .map_err(|_| err(StatusCode::FORBIDDEN, "ambiguous request headers"))?;
    if !content_type.map(is_json_media_type).unwrap_or(false) {
        return Err(err(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "provider login transfer accepts application/json requests only",
        ));
    }
    let origin = single_header(headers, "origin")
        .map_err(|_| err(StatusCode::FORBIDDEN, "ambiguous or invalid origin"))?;
    if let Some(origin) = origin {
        let Some(expected) = request_origin(https, headers, uri) else {
            return Err(err(StatusCode::FORBIDDEN, "cross-origin request refused"));
        };
        let Ok(given) = url::Url::parse(origin) else {
            return Err(err(StatusCode::FORBIDDEN, "cross-origin request refused"));
        };
        if given.origin() != expected.origin()
            || given.path() != "/"
            || given.query().is_some()
            || given.fragment().is_some()
            || !given.username().is_empty()
            || given.password().is_some()
        {
            return Err(err(StatusCode::FORBIDDEN, "cross-origin request refused"));
        }
    }
    Ok(())
}

fn single_header<'a>(headers: &'a HeaderMap, name: &str) -> Result<Option<&'a str>, ()> {
    let mut values = headers.get_all(name).iter();
    let Some(value) = values.next() else {
        return Ok(None);
    };
    if values.next().is_some() {
        return Err(());
    }
    value.to_str().map(Some).map_err(|_| ())
}

fn is_json_media_type(value: &str) -> bool {
    value
        .split(';')
        .next()
        .map(str::trim)
        .map(|media| media.eq_ignore_ascii_case("application/json"))
        .unwrap_or(false)
}

/// The authority the request was sent to. `Host` and an HTTP/2 `:authority` must agree when both
/// are present; a mismatch is ambiguous and fails closed.
fn request_host(headers: &HeaderMap, uri: Option<&axum::http::Uri>) -> Option<String> {
    let header = match single_header(headers, "host") {
        Ok(header) => header,
        Err(()) => return None,
    };
    let authority = uri.and_then(|uri| uri.authority()).map(|a| a.as_str());
    match (header, authority) {
        (Some(header), Some(authority)) => header
            .eq_ignore_ascii_case(authority)
            .then(|| header.to_string()),
        (Some(header), None) => Some(header.to_string()),
        (None, Some(authority)) => Some(authority.to_string()),
        (None, None) => None,
    }
}

/// The origin of the request as the listener actually saw it. `Host` is used only to name the
/// authority for a same-origin comparison; it is never evidence that the connection is encrypted.
fn request_origin(
    https: bool,
    headers: &HeaderMap,
    uri: Option<&axum::http::Uri>,
) -> Option<url::Url> {
    let host = request_host(headers, uri)?;
    if host.is_empty() {
        return None;
    }
    let scheme = if https { "https" } else { "http" };
    let url = url::Url::parse(&format!("{scheme}://{host}")).ok()?;
    if url.host_str().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.path() != "/"
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return None;
    }
    Some(url)
}

/// Only a real TLS listener (`https`) or an actual loopback peer talking to a loopback Host is
/// accepted. A public `Host`, `Forwarded`, configured origin or tunnel origin is not TLS evidence;
/// transfer through a reverse proxy or tunnel is deliberately unavailable until an explicit
/// trusted-proxy indicator exists.
fn transport_is_secure(
    headers: &HeaderMap,
    https: bool,
    peer: &SocketAddr,
    uri: Option<&axum::http::Uri>,
) -> bool {
    if has_proxy_headers(headers) {
        return false;
    }
    if https {
        return true;
    }
    peer_is_loopback(peer)
        && request_host(headers, uri)
            .map(|host| crate::server::is_loopback_host(crate::server::host_without_port(&host)))
            .unwrap_or(false)
}

fn peer_is_loopback(peer: &SocketAddr) -> bool {
    match peer.ip() {
        std::net::IpAddr::V4(ip) => ip.is_loopback(),
        std::net::IpAddr::V6(ip) => {
            ip.is_loopback() || ip.to_ipv4_mapped().is_some_and(|v4| v4.is_loopback())
        }
    }
}

fn has_proxy_headers(headers: &HeaderMap) -> bool {
    [
        "forwarded",
        "x-forwarded-for",
        "x-forwarded-host",
        "x-forwarded-proto",
        "x-real-ip",
        "cf-connecting-ip",
        "via",
        "true-client-ip",
        "x-client-ip",
        "fly-client-ip",
    ]
    .iter()
    .any(|name| headers.contains_key(*name))
}

fn json_status_no_store(status: StatusCode, value: serde_json::Value) -> Response {
    let mut response = (status, Json(value)).into_response();
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store"),
    );
    response.headers_mut().insert(
        header::X_CONTENT_TYPE_OPTIONS,
        header::HeaderValue::from_static("nosniff"),
    );
    response
}

fn transfer_error_response(error: TransferError) -> Response {
    if matches!(error, TransferError::NotDurable) {
        // The import already replaced the store. Give the client a machine-readable signal that
        // this attempt committed, instead of making it infer that from a later status read (which
        // could describe another tab's login).
        return json_status_no_store(
            StatusCode::INTERNAL_SERVER_ERROR,
            json!({
                "message": error.to_string(),
                "code": "not_durable",
                "committed": true,
            }),
        );
    }
    let status = match error {
        TransferError::WeakPassphrase
        | TransferError::UnsupportedFormat
        | TransferError::UnsupportedVersion
        | TransferError::UnsupportedParameters
        | TransferError::InvalidSession
        | TransferError::UnsupportedProvider
        | TransferError::NoSessions
        | TransferError::NonPortableSession
        | TransferError::ExpiredSession
        | TransferError::ProviderDisabled => StatusCode::BAD_REQUEST,
        TransferError::ExistingSession => StatusCode::CONFLICT,
        TransferError::Busy => StatusCode::TOO_MANY_REQUESTS,
        TransferError::TooLarge | TransferError::Truncated => StatusCode::PAYLOAD_TOO_LARGE,
        TransferError::DecryptFailed => StatusCode::BAD_REQUEST,
        TransferError::Encode => StatusCode::INTERNAL_SERVER_ERROR,
        TransferError::Storage => StatusCode::INTERNAL_SERVER_ERROR,
        TransferError::NotDurable => StatusCode::INTERNAL_SERVER_ERROR,
        TransferError::Internal | TransferError::Clock => StatusCode::INTERNAL_SERVER_ERROR,
    };
    err(status, error.to_string())
}

#[derive(Deserialize)]
pub struct ExportRequest {
    passphrase: String,
    providers: Vec<String>,
}

fn selected_providers(providers: &[String]) -> Result<BTreeSet<TransferProvider>, TransferError> {
    if providers.is_empty() {
        return Err(TransferError::NoSessions);
    }
    let mut selected = BTreeSet::new();
    for value in providers {
        let provider = TransferProvider::from_wire_id(value.trim())
            .ok_or(TransferError::UnsupportedProvider)?;
        selected.insert(provider);
    }
    Ok(selected)
}

/// Reads a JSON body only after the admin/transport/CSRF/media-type guard has passed. The raw
/// bytes are zeroized because they contain the passphrase; serde's immutable strings are a
/// best-effort limitation documented in the format notes.
#[allow(clippy::result_large_err)] // axum's Response is the natural error type here too
async fn read_json<T: DeserializeOwned>(body: Body) -> Result<T, Response> {
    let bytes = match to_bytes(body, MAX_BODY_BYTES).await {
        Ok(bytes) => Zeroizing::new(bytes.to_vec()),
        Err(_) => {
            return Err(err(
                StatusCode::PAYLOAD_TOO_LARGE,
                "provider login transfer body is too large",
            ));
        }
    };
    serde_json::from_slice(bytes.as_slice()).map_err(|_| {
        err(
            StatusCode::BAD_REQUEST,
            "invalid provider login transfer request",
        )
    })
}

/// Builds the exportable document for the selected providers. A provider that is signed out or
/// whose stored tokens are incomplete fails the whole explicit selection instead of exporting a
/// partial login.
pub(crate) fn build_export_document(
    state: &AppState,
    selected: &BTreeSet<TransferProvider>,
    now_epoch_millis: u64,
) -> Result<TransferDocument, TransferError> {
    let mut sessions = Vec::new();
    for provider in selected {
        match provider {
            TransferProvider::JioTv => {
                let credentials =
                    crate::login::load(&state.store).ok_or(TransferError::NonPortableSession)?;
                let session = jiotv_transfer_session(&credentials, now_epoch_millis)?;
                session.validate_complete()?;
                sessions.push(session);
            }
            TransferProvider::JioTvPlus => {
                let credentials = crate::extras::Credentials::load_read_only(&state.store)
                    .ok_or(TransferError::NonPortableSession)?;
                let session = jiotv_plus_transfer_session(&credentials, now_epoch_millis)?;
                session.validate_complete()?;
                sessions.push(session);
            }
        }
    }
    TransferDocument::new(now_epoch_millis / 1000, sessions)
}

pub async fn export(
    State(state): State<SharedState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    prefix: Option<Extension<KeyPrefix>>,
    https: Option<Extension<crate::tls::Https>>,
    headers: HeaderMap,
    uri: axum::http::Uri,
    body: Body,
) -> Response {
    if let Err(response) = require_admin_transfer_with_uri(
        &state,
        &headers,
        &prefix,
        https.is_some(),
        &peer,
        Some(&uri),
    ) {
        return response;
    }
    let mut payload: ExportRequest = match read_json(body).await {
        Ok(payload) => payload,
        Err(response) => return response,
    };
    let passphrase = Zeroizing::new(std::mem::take(&mut payload.passphrase));
    if let Err(error) = validate_passphrase(&passphrase) {
        return transfer_error_response(error);
    }
    let selected = match selected_providers(&payload.providers) {
        Ok(selected) => selected,
        Err(error) => return transfer_error_response(error),
    };
    if kdf_busy() {
        return err(
            StatusCode::TOO_MANY_REQUESTS,
            "another provider login transfer is already running",
        );
    }
    let now = match now_epoch_millis_checked() {
        Ok(now) => now,
        Err(error) => return transfer_error_response(error),
    };
    let document = match build_export_document(&state, &selected, now) {
        Ok(document) => document,
        Err(error) => return transfer_error_response(error),
    };
    let encrypted = run_kdf(move || encrypt_document(&document, &passphrase)).await;
    match encrypted {
        Ok(file) => {
            let mut response = Response::new(Body::from(file));
            response.headers_mut().insert(
                header::CONTENT_TYPE,
                header::HeaderValue::from_static("application/octet-stream"),
            );
            response.headers_mut().insert(
                header::CONTENT_DISPOSITION,
                header::HeaderValue::from_static(
                    "attachment; filename=\"openstream-provider-login.ostv\"",
                ),
            );
            response.headers_mut().insert(
                header::CACHE_CONTROL,
                header::HeaderValue::from_static("no-store"),
            );
            response.headers_mut().insert(
                header::X_CONTENT_TYPE_OPTIONS,
                header::HeaderValue::from_static("nosniff"),
            );
            response
        }
        Err(error) => transfer_error_response(error),
    }
}

#[derive(Deserialize)]
pub struct PreviewRequest {
    passphrase: String,
    file: String,
}

fn decode_file(encoded: &str) -> Result<Vec<u8>, TransferError> {
    if encoded.len() > MAX_REQUEST_BYTES {
        return Err(TransferError::TooLarge);
    }
    base64::engine::general_purpose::STANDARD
        .decode(encoded)
        .map_err(|_| TransferError::UnsupportedFormat)
}

/// Runs the fixed 600,000-round KDF off the async worker. The passphrase and plaintext stay in
/// the blocking task's stack frame and are wiped when it returns.
async fn decrypt_in_background(
    file: Vec<u8>,
    passphrase: Zeroizing<String>,
) -> Result<TransferDocument, TransferError> {
    run_kdf(move || decrypt_document(&file, &passphrase)).await
}

fn credential_keys(provider: TransferProvider) -> &'static [&'static str] {
    match provider {
        TransferProvider::JioTv => &[
            "ssoToken",
            "crm",
            "uniqueId",
            "accessToken",
            "refreshToken",
            "jiotv_credentials",
        ],
        TransferProvider::JioTvPlus => &[
            crate::extras::STORE_KEY_CREDENTIALS,
            crate::extras::STORE_KEY_CREDENTIALS_OLD,
        ],
    }
}

/// A partial or legacy record can occupy the slot without being a usable login.
pub(crate) fn provider_has_saved_login(state: &AppState, provider: TransferProvider) -> bool {
    state
        .store
        .get_many(credential_keys(provider))
        .into_iter()
        .flatten()
        .any(|value| !value.is_empty())
}

pub(crate) fn export_available(state: &AppState, provider: TransferProvider, now: u64) -> bool {
    build_export_document(state, &BTreeSet::from([provider]), now).is_ok()
}

fn preview_body(
    state: &AppState,
    document: &TransferDocument,
    now: u64,
) -> Result<serde_json::Value, TransferError> {
    let groups: Vec<_> = document
        .sessions
        .iter()
        .map(|session| credential_keys(session.provider))
        .collect();
    let occupied = state
        .store
        .occupied_groups_on_disk(&groups)
        .map_err(|_| TransferError::Storage)?;
    let sessions: Vec<_> = document
        .sessions
        .iter()
        .zip(occupied)
        .map(|(session, replaces_existing)| {
            let expired = session.is_expired_at(now);
            let provider_disabled =
                session.provider == TransferProvider::JioTvPlus && !state.extras.enabled();
            json!({
                "provider": session.provider.wire_id(),
                "displayName": session.provider.display_name(),
                "expiresAtEpochMillis": session.expires_at_epoch_millis,
                "expired": expired,
                // Existing stored logins are never overwritten. The UI disables these rows and
                // the import endpoint refuses them; sign out first to replace one deliberately.
                "replacesExisting": replaces_existing,
                "providerDisabled": provider_disabled,
                "blocked": expired || replaces_existing || provider_disabled,
                // Tokens were issued to the exporting installation. The importer uses its own
                // device identity and must let the provider accept or reject them.
                "deviceBound": true,
            })
        })
        .collect();
    Ok(json!({
        "status": true,
        "sessions": sessions,
        "warnings": [
            "Anyone with this file and its passphrase can use the transferred logins until the provider expires or revokes them.",
            "Transferred sessions were issued to another installation. The provider may reject them and require a fresh sign-in.",
            "An expired entry is disabled. An existing saved login is never overwritten: sign out of it first if you intend to replace it.",
            "Importing never rewrites an explicit stored provider preference. If no preference was stored, the server's normal first-available selection applies."
        ],
    }))
}

pub async fn preview(
    State(state): State<SharedState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    prefix: Option<Extension<KeyPrefix>>,
    https: Option<Extension<crate::tls::Https>>,
    headers: HeaderMap,
    uri: axum::http::Uri,
    body: Body,
) -> Response {
    if let Err(response) = require_admin_transfer_with_uri(
        &state,
        &headers,
        &prefix,
        https.is_some(),
        &peer,
        Some(&uri),
    ) {
        return response;
    }
    let mut payload: PreviewRequest = match read_json(body).await {
        Ok(payload) => payload,
        Err(response) => return response,
    };
    let passphrase = Zeroizing::new(std::mem::take(&mut payload.passphrase));
    if let Err(error) = validate_passphrase(&passphrase) {
        return transfer_error_response(error);
    }
    if kdf_busy() {
        return err(
            StatusCode::TOO_MANY_REQUESTS,
            "another provider login transfer is already running",
        );
    }
    let file = match decode_file(&payload.file) {
        Ok(file) => file,
        Err(error) => return transfer_error_response(error),
    };
    let document = match decrypt_in_background(file, passphrase).await {
        Ok(document) => document,
        Err(error) => return transfer_error_response(error),
    };
    let now = match now_epoch_millis_checked() {
        Ok(now) => now,
        Err(error) => return transfer_error_response(error),
    };
    match preview_body(&state, &document, now) {
        Ok(body) => json_no_store(body),
        Err(error) => transfer_error_response(error),
    }
}

#[derive(Deserialize)]
pub struct ImportRequest {
    passphrase: String,
    file: String,
    providers: Vec<String>,
}

/// Applies selected sessions in one store write. Exported and tested separately from the handler so
/// the atomicity and active-provider rules are covered without HTTP.
pub(crate) fn apply_document(
    state: &Arc<AppState>,
    document: &TransferDocument,
    selected: &BTreeSet<TransferProvider>,
) -> Result<Vec<TransferProvider>, TransferError> {
    apply_document_with_clock(state, document, selected, now_epoch_millis_checked)
}

fn apply_document_with_clock(
    state: &Arc<AppState>,
    document: &TransferDocument,
    selected: &BTreeSet<TransferProvider>,
    clock: impl Fn() -> Result<u64, TransferError>,
) -> Result<Vec<TransferProvider>, TransferError> {
    if selected.is_empty() {
        return Err(TransferError::NoSessions);
    }
    // Imports are serialized with each other and with normal login/logout/refresh by the
    // provider lock the handler holds. The caller must hold it.
    let now = clock()?;
    let active_before = state.active_product();
    let mut pairs: Zeroizing<Vec<(String, String)>> = Zeroizing::new(Vec::new());
    let mut absent_keys: Vec<&str> = Vec::new();
    let mut applied = Vec::new();

    // Validate the whole selection before writing anything. Occupancy is decided by the locked
    // on-disk write below, since another CLI process may have cleared or saved a login.
    for provider in selected {
        let session = document
            .session(*provider)
            .ok_or(TransferError::InvalidSession)?;
        if session.is_expired_at(now) {
            return Err(TransferError::ExpiredSession);
        }
        session.validate_complete()?;
        if *provider == TransferProvider::JioTvPlus && !state.extras.enabled() {
            return Err(TransferError::ProviderDisabled);
        }
    }

    for provider in selected {
        let session = document
            .session(*provider)
            .ok_or(TransferError::InvalidSession)?;
        absent_keys.extend_from_slice(credential_keys(*provider));
        match provider {
            TransferProvider::JioTv => {
                pairs.extend([
                    (
                        "ssoToken".to_string(),
                        session.value("ssoToken").unwrap_or_default().to_string(),
                    ),
                    (
                        "crm".to_string(),
                        session.value("crm").unwrap_or_default().to_string(),
                    ),
                    (
                        "uniqueId".to_string(),
                        session.value("uniqueId").unwrap_or_default().to_string(),
                    ),
                    (
                        "accessToken".to_string(),
                        session.value("accessToken").unwrap_or_default().to_string(),
                    ),
                    (
                        "refreshToken".to_string(),
                        session
                            .value("refreshToken")
                            .unwrap_or_default()
                            .to_string(),
                    ),
                    // Do not copy another device's refresh clock. JWTs follow their expiry
                    // schedule; opaque tokens use the normal fallback for an unknown clock.
                    ("lastTokenRefreshTime".to_string(), "0".to_string()),
                    ("lastSSOTokenRefreshTime".to_string(), "0".to_string()),
                ]);
            }
            TransferProvider::JioTvPlus => {
                let credentials = crate::extras::Credentials {
                    number: session.value("number").unwrap_or_default().to_string(),
                    sso_token: session.value("ssoToken").unwrap_or_default().to_string(),
                    subscriber_id: session
                        .value("subscriberId")
                        .unwrap_or_default()
                        .to_string(),
                    unique: session.value("unique").unwrap_or_default().to_string(),
                    user_id: session.value("userId").unwrap_or_default().to_string(),
                    auth_token: session.value("authToken").unwrap_or_default().to_string(),
                    refresh_token: session
                        .value("refreshToken")
                        .unwrap_or_default()
                        .to_string(),
                };
                let json =
                    serde_json::to_string(&credentials).map_err(|_| TransferError::Encode)?;
                pairs.push((crate::extras::STORE_KEY_CREDENTIALS.to_string(), json));
            }
        }
        applied.push(*provider);
    }

    let pair_refs: Vec<(&str, &str)> = pairs
        .iter()
        .map(|(key, value)| (key.as_str(), value.as_str()))
        .collect();
    // A login saved after preview makes this a conflict instead of being overwritten. Check
    // expiry under the lock both before staging the document and immediately before rename.
    let mut clock_failure = None;
    let write = state
        .store
        .set_many_if_absent_while(&absent_keys, &pair_refs, || match clock() {
            Ok(now) => selected.iter().all(|provider| {
                document
                    .session(*provider)
                    .map(|session| !session.is_expired_at(now))
                    .unwrap_or(false)
            }),
            Err(error) => {
                clock_failure = Some(error);
                false
            }
        });
    match write {
        Ok(crate::store::ConditionalWrite::Written) => {}
        Ok(crate::store::ConditionalWrite::Conflict) => {
            return Err(TransferError::ExistingSession);
        }
        Ok(crate::store::ConditionalWrite::ConditionFailed) => {
            return Err(clock_failure.unwrap_or(TransferError::ExpiredSession));
        }
        Err(error) if error.committed() => {
            // The rename already published the new snapshot; adopt it before reporting that only
            // durability could not be confirmed.
            adopt_committed_transfer(state, &applied, active_before);
            return Err(TransferError::NotDurable);
        }
        Err(_) => return Err(TransferError::Storage),
    }
    adopt_committed_transfer(state, &applied, active_before);
    Ok(applied)
}

/// Makes runtime credentials match the snapshot that actually reached the store. A concurrent
/// login/logout/refresh that won a race becomes the in-memory state too, because callers hold the
/// provider lock across the write and this adoption.
fn adopt_committed_transfer(
    state: &Arc<AppState>,
    applied: &[TransferProvider],
    active_before: crate::state::ActiveProduct,
) {
    if applied.contains(&TransferProvider::JioTv) {
        match crate::login::load(&state.store) {
            Some(credentials) => state.tv.set_credentials(credentials),
            None => state.tv.clear_credentials(),
        }
    }
    if applied.contains(&TransferProvider::JioTvPlus) {
        state.extras.init(&state.http, &state.store);
        // `init` reloads credentials and live URLs but deliberately keeps the catalogue for the
        // normal refresh path. An import replaced the account, so its channels and entitlements
        // must not survive under the new session.
        state.extras.invalidate_account_context();
    }
    let active_after = state.active_product();
    let active_account_changed = match active_after {
        crate::state::ActiveProduct::Tv => applied.contains(&TransferProvider::JioTv),
        crate::state::ActiveProduct::Extras => applied.contains(&TransferProvider::JioTvPlus),
        _ => false,
    };
    if active_before != active_after || active_account_changed {
        state.invalidate_context();
        crate::epg::trigger_regeneration(state);
    }
}

pub async fn import(
    State(state): State<SharedState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    prefix: Option<Extension<KeyPrefix>>,
    https: Option<Extension<crate::tls::Https>>,
    headers: HeaderMap,
    uri: axum::http::Uri,
    body: Body,
) -> Response {
    if let Err(response) = require_admin_transfer_with_uri(
        &state,
        &headers,
        &prefix,
        https.is_some(),
        &peer,
        Some(&uri),
    ) {
        return response;
    }
    let mut payload: ImportRequest = match read_json(body).await {
        Ok(payload) => payload,
        Err(response) => return response,
    };
    let passphrase = Zeroizing::new(std::mem::take(&mut payload.passphrase));
    if let Err(error) = validate_passphrase(&passphrase) {
        return transfer_error_response(error);
    }
    let selected = match selected_providers(&payload.providers) {
        Ok(selected) => selected,
        Err(error) => return transfer_error_response(error),
    };
    if kdf_busy() {
        return err(
            StatusCode::TOO_MANY_REQUESTS,
            "another provider login transfer is already running",
        );
    }
    let file = match decode_file(&payload.file) {
        Ok(file) => file,
        Err(error) => return transfer_error_response(error),
    };
    let document = match decrypt_in_background(file, passphrase).await {
        Ok(document) => document,
        Err(error) => return transfer_error_response(error),
    };
    let provider_guard = crate::provider_lock::acquire().await;
    let apply_state = state.clone();
    let applied = tokio::task::spawn_blocking(move || {
        let _provider_guard = provider_guard;
        apply_document(&apply_state, &document, &selected)
    })
    .await
    .map_err(|_| TransferError::Internal)
    .and_then(|result| result);
    match applied {
        Ok(applied) => {
            let providers: Vec<&str> = applied.iter().map(|p| p.wire_id()).collect();
            json_no_store(json!({
                "status": true,
                "providers": providers,
                "activeProduct": state.active_product().as_str(),
                "preferredProduct": state.preferred_product().map(|p| p.store_name()),
            }))
        }
        Err(error) => transfer_error_response(error),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Config;
    use crate::login_transfer::{now_epoch_millis, now_epoch_seconds, TransferSession};
    use crate::store::Store;
    use crate::television::Television;

    fn test_state(extras_enabled: bool) -> Arc<AppState> {
        let dir = tempfile::tempdir().unwrap();
        let state = test_state_at(extras_enabled, dir.path());
        std::mem::forget(dir);
        state
    }

    fn test_state_at(extras_enabled: bool, dir: &std::path::Path) -> Arc<AppState> {
        let store = Arc::new(Store::open(dir.to_str().unwrap()).unwrap());
        let http = reqwest::Client::builder()
            .timeout(std::time::Duration::from_millis(200))
            .build()
            .unwrap();
        let state = Arc::new(AppState {
            config: Config::default(),
            path_prefix: String::new(),
            access: Arc::new(crate::access::Access::new(store.clone())),
            store,
            tv: Arc::new(Television::with_device_id(
                http.clone(),
                "test-device".to_string(),
            )),
            secure: Arc::new(crate::secureurl::SecureUrl::new(false)),
            http,
            drm_channels: Default::default(),
            custom_channels: Arc::new(crate::custom_channels::CustomChannels::new()),
            render_caches: Default::default(),
            dash_state: Default::default(),
            epg_state: Default::default(),
            extras: Arc::new(crate::extras_state::ExtrasState::new(extras_enabled, None)),
            fastway: Arc::new(crate::fastway_state::FastwayState::new(false)),
            playbox: Arc::new(crate::playbox_state::PlayboxState::new(false)),
            tataplay: Arc::new(crate::tataplay_state::TataplayState::new(false)),
            vzy: Arc::new(crate::vzy_state::VzyState::new(false)),
            airtel: Arc::new(crate::airtel_state::AirtelState::new(false)),
            vod_state: Default::default(),
            public_ip: Arc::new(crate::unlock::PublicIp::new(reqwest::Client::new())),
            unlock_limiter: Arc::new(crate::unlock::AttemptLimiter::default()),
            listen: Default::default(),
            tunnel_origin: Default::default(),
            served_tls: Default::default(),
        });
        if extras_enabled {
            state.extras.init(&state.http, &state.store);
        }
        state
    }

    fn jiotv_credentials() -> crate::television::Credentials {
        crate::television::Credentials {
            sso_token: "synthetic-sso".into(),
            crm: "1000000001".into(),
            unique_id: "synthetic-unique".into(),
            access_token: "synthetic-access".into(),
            refresh_token: "synthetic-refresh".into(),
        }
    }

    fn extras_credentials() -> crate::extras::Credentials {
        crate::extras::Credentials {
            number: "919000000000".into(),
            sso_token: "synthetic-plus-sso".into(),
            subscriber_id: "synthetic-plus-sub".into(),
            unique: "synthetic-plus-unique".into(),
            user_id: "synthetic-plus-user".into(),
            auth_token: "synthetic-plus-auth".into(),
            refresh_token: "synthetic-plus-refresh".into(),
        }
    }

    fn export_document(state: &AppState) -> TransferDocument {
        let selected = BTreeSet::from([TransferProvider::JioTv, TransferProvider::JioTvPlus]);
        build_export_document(state, &selected, now_epoch_millis()).unwrap()
    }

    #[test]
    fn export_drops_device_identity_and_keeps_both_provider_sessions() {
        let state = test_state(true);
        crate::login::save(&state.store, &jiotv_credentials(), crate::login::TOUCH_ALL).unwrap();
        extras_credentials().save(&state.store).unwrap();
        state.store.set("deviceId", "source-device-id").unwrap();
        state
            .store
            .set(
                crate::extras::STORE_KEY_DEVICE,
                &serde_json::json!({
                    "androidId": "source-plus-device",
                    "model": "AFTKA",
                    "manufacturer": "Amazon",
                    "osVersion": "9"
                })
                .to_string(),
            )
            .unwrap();

        let document = export_document(&state);
        assert_eq!(document.sessions.len(), 2);
        for session in &document.sessions {
            assert!(session.value("deviceId").is_none());
            assert!(session.value("deviceAndroidId").is_none());
            assert!(session.value("deviceModel").is_none());
        }
    }

    #[test]
    fn imported_sessions_reach_the_existing_loaders_and_refresh_path() {
        let state = test_state(true);
        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![
                jiotv_transfer_session(&jiotv_credentials(), now_epoch_millis()).unwrap(),
                jiotv_plus_transfer_session(&extras_credentials(), now_epoch_millis()).unwrap(),
            ],
        )
        .unwrap();
        let selected = BTreeSet::from([TransferProvider::JioTv, TransferProvider::JioTvPlus]);

        apply_document(&state, &document, &selected).unwrap();

        let loaded = crate::login::load(&state.store).unwrap();
        assert_eq!(loaded.access_token, "synthetic-access");
        // The import never copies the source installation's refresh timestamps.
        assert_eq!(crate::login::last_refresh(&state.store, false), Some(0));
        assert_eq!(
            state
                .tv
                .creds
                .read()
                .unwrap()
                .as_ref()
                .unwrap()
                .access_token,
            "synthetic-access"
        );
        assert_eq!(
            crate::extras::Credentials::load(&state.store)
                .unwrap()
                .auth_token,
            "synthetic-plus-auth"
        );
    }

    #[test]
    fn import_never_changes_the_active_provider_or_device_identity() {
        let state = test_state(true);
        let device = serde_json::json!({
            "androidId": "kept-device",
            "model": "AFTKA",
            "manufacturer": "Amazon",
            "osVersion": "9"
        })
        .to_string();
        state
            .store
            .set(crate::extras::STORE_KEY_DEVICE, &device)
            .unwrap();
        extras_credentials().save(&state.store).unwrap();
        state.extras.init(&state.http, &state.store);
        state
            .set_active_product(crate::state::ActiveProduct::Extras)
            .unwrap();
        assert_eq!(state.active_product(), crate::state::ActiveProduct::Extras);

        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![jiotv_transfer_session(&jiotv_credentials(), now_epoch_millis()).unwrap()],
        )
        .unwrap();
        apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTv]),
        )
        .unwrap();

        assert_eq!(state.active_product(), crate::state::ActiveProduct::Extras);
        assert_eq!(
            state.store.get_opt(crate::state::STORE_KEY_ACTIVE_PROVIDER),
            Some("jiotv_plus".to_string())
        );
        assert_eq!(
            state.store.get_opt(crate::extras::STORE_KEY_DEVICE),
            Some(device)
        );
    }

    #[test]
    fn an_invalid_or_expired_document_leaves_every_stored_session_unchanged() {
        let state = test_state(true);
        crate::login::save(&state.store, &jiotv_credentials(), crate::login::TOUCH_ALL).unwrap();
        let before = state.store.get_opt("accessToken");

        let expired = TransferDocument::new(
            0,
            vec![crate::login_transfer::TransferSession::new(
                TransferProvider::JioTv,
                0,
                Some(1),
                [
                    ("accessToken", "new-access"),
                    ("crm", "new-crm"),
                    ("refreshToken", "new-refresh"),
                    ("ssoToken", "new-sso"),
                    ("uniqueId", "new-unique"),
                ]
                .into_iter()
                .map(|(k, v)| (k.to_string(), v.to_string())),
            )
            .unwrap()],
        )
        .unwrap();

        let error = apply_document(&state, &expired, &BTreeSet::from([TransferProvider::JioTv]))
            .unwrap_err();
        assert!(matches!(error, TransferError::ExpiredSession));
        assert_eq!(state.store.get_opt("accessToken"), before);
    }

    #[test]
    fn import_preserves_an_explicit_stored_provider_preference() {
        let state = test_state(true);
        // JioTV is connected and explicitly preferred; importing JioTV+ must not rewrite it.
        crate::login::save(&state.store, &jiotv_credentials(), crate::login::TOUCH_ALL).unwrap();
        state.tv.set_credentials(jiotv_credentials());
        state
            .set_active_product(crate::state::ActiveProduct::Tv)
            .unwrap();
        assert_eq!(state.active_product(), crate::state::ActiveProduct::Tv);

        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![jiotv_plus_transfer_session(&extras_credentials(), now_epoch_millis()).unwrap()],
        )
        .unwrap();
        apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTvPlus]),
        )
        .unwrap();

        assert_eq!(state.active_product(), crate::state::ActiveProduct::Tv);
        assert_eq!(
            state.store.get_opt(crate::state::STORE_KEY_ACTIVE_PROVIDER),
            Some("jiotv".to_string())
        );
    }

    #[test]
    fn import_does_not_create_an_explicit_preference_that_was_absent() {
        let state = test_state(true);
        assert_eq!(
            state.store.get_opt(crate::state::STORE_KEY_ACTIVE_PROVIDER),
            None
        );
        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![jiotv_transfer_session(&jiotv_credentials(), now_epoch_millis()).unwrap()],
        )
        .unwrap();
        apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTv]),
        )
        .unwrap();
        assert_eq!(
            state.store.get_opt(crate::state::STORE_KEY_ACTIVE_PROVIDER),
            None,
            "import must not turn a temporary fallback into a stored preference"
        );
    }

    #[tokio::test]
    async fn a_committed_but_not_durable_error_is_machine_readable() {
        let response = transfer_error_response(TransferError::NotDurable);
        assert_eq!(response.status(), StatusCode::INTERNAL_SERVER_ERROR);
        let body = axum::body::to_bytes(response.into_body(), 16 * 1024)
            .await
            .unwrap();
        let value: serde_json::Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(value["committed"], true);
        assert_eq!(value["code"], "not_durable");
        assert!(value["message"]
            .as_str()
            .unwrap()
            .contains("not made durable"));
    }

    #[test]
    fn a_committed_but_not_durable_import_adopts_the_store_and_reports_it() {
        let state = test_state(true);
        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![jiotv_transfer_session(&jiotv_credentials(), now_epoch_millis()).unwrap()],
        )
        .unwrap();
        state.store.fail_dir_sync_for_test();

        let error = apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTv]),
        )
        .unwrap_err();

        assert!(matches!(error, TransferError::NotDurable));
        assert_eq!(
            state.store.get_opt("accessToken").as_deref(),
            Some("synthetic-access")
        );
        assert_eq!(
            state
                .tv
                .creds
                .read()
                .unwrap()
                .as_ref()
                .unwrap()
                .access_token,
            "synthetic-access"
        );
    }

    #[test]
    fn server_to_server_transfer_moves_only_provider_sessions() {
        let mut source = test_state(true);
        Arc::get_mut(&mut source).unwrap().config.public_origin =
            "https://source.example".to_string();
        source
            .store
            .set("access_key", "source-playlist-key")
            .unwrap();
        source
            .store
            .set("admin_password", "source-admin-password-hash")
            .unwrap();
        source
            .store
            .set("session_secret", "source-session-secret")
            .unwrap();
        source.store.set("deviceId", "source-jiotv-device").unwrap();
        source
            .store
            .set(
                crate::extras::STORE_KEY_DEVICE,
                &serde_json::json!({
                    "androidId": "source-plus-device",
                    "model": "AFTKA",
                    "manufacturer": "Amazon",
                    "osVersion": "9"
                })
                .to_string(),
            )
            .unwrap();
        source.store.set("epg_enabled", "false").unwrap();
        source.store.set("active_provider", "jiotv_plus").unwrap();
        crate::login::save(&source.store, &jiotv_credentials(), crate::login::TOUCH_ALL).unwrap();
        extras_credentials().save(&source.store).unwrap();
        source.extras.init(&source.http, &source.store);

        let selected = BTreeSet::from([TransferProvider::JioTv, TransferProvider::JioTvPlus]);
        let document = build_export_document(&source, &selected, now_epoch_millis()).unwrap();
        let file = encrypt_document(&document, "correct horse battery staple 2026").unwrap();

        // The authenticated plaintext is provider-session state only. None of the source's host,
        // access, admin, device, active-provider or preference settings may appear in it.
        let plaintext = String::from_utf8(
            crate::login_transfer::canonical_plaintext(&document)
                .unwrap()
                .to_vec(),
        )
        .unwrap();
        for leaked in [
            "source-playlist-key",
            "source-admin-password-hash",
            "source-session-secret",
            "source-jiotv-device",
            "source-plus-device",
            "source.example",
            "epg_enabled",
            "admin_password",
            "access_key",
            "deviceId",
            "deviceAndroidId",
        ] {
            assert!(!plaintext.contains(leaked), "transfer leaked {leaked}");
        }

        let mut destination = test_state(true);
        Arc::get_mut(&mut destination).unwrap().config.public_origin =
            "https://destination.example".to_string();
        destination
            .store
            .set("access_key", "destination-playlist-key")
            .unwrap();
        destination
            .store
            .set("admin_password", "destination-admin-password-hash")
            .unwrap();
        destination
            .store
            .set("session_secret", "destination-session-secret")
            .unwrap();
        destination
            .store
            .set("deviceId", "destination-jiotv-device")
            .unwrap();
        destination
            .store
            .set(
                crate::extras::STORE_KEY_DEVICE,
                &serde_json::json!({
                    "androidId": "destination-plus-device",
                    "model": "AFTKA",
                    "manufacturer": "Amazon",
                    "osVersion": "9"
                })
                .to_string(),
            )
            .unwrap();
        destination.store.set("epg_enabled", "true").unwrap();
        destination.store.set("active_provider", "jiotv").unwrap();

        // The destination can decrypt the same file and apply it through the same code path.
        assert_eq!(
            decrypt_document(&file, "correct horse battery staple 2026").unwrap(),
            document
        );
        apply_document(&destination, &document, &selected).unwrap();

        assert_eq!(
            crate::login::load(&destination.store).unwrap().access_token,
            "synthetic-access"
        );
        assert_eq!(
            crate::extras::Credentials::load(&destination.store)
                .unwrap()
                .auth_token,
            "synthetic-plus-auth"
        );
        // Host, access, admin, device and preference state stays exactly the destination's.
        for (key, expected) in [
            ("access_key", "destination-playlist-key"),
            ("admin_password", "destination-admin-password-hash"),
            ("session_secret", "destination-session-secret"),
            ("deviceId", "destination-jiotv-device"),
            ("epg_enabled", "true"),
            ("active_provider", "jiotv"),
        ] {
            assert_eq!(
                destination.store.get_opt(key).as_deref(),
                Some(expected),
                "{key} changed during import"
            );
        }
        let device = destination
            .store
            .get_opt(crate::extras::STORE_KEY_DEVICE)
            .unwrap();
        assert!(device.contains("destination-plus-device"));
        assert_eq!(
            Arc::get_mut(&mut destination).unwrap().config.public_origin,
            "https://destination.example"
        );
    }

    #[test]
    fn an_existing_destination_login_is_never_overwritten() {
        let state = test_state(true);
        let mut existing = jiotv_credentials();
        existing.access_token = "destination-working-access".into();
        crate::login::save(&state.store, &existing, crate::login::TOUCH_ALL).unwrap();
        state.tv.set_credentials(existing);
        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![jiotv_transfer_session(&jiotv_credentials(), now_epoch_millis()).unwrap()],
        )
        .unwrap();

        let error = apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTv]),
        )
        .unwrap_err();

        assert!(matches!(error, TransferError::ExistingSession));
        assert_eq!(
            crate::login::load(&state.store).unwrap().access_token,
            "destination-working-access"
        );
        assert_eq!(
            state
                .tv
                .creds
                .read()
                .unwrap()
                .as_ref()
                .unwrap()
                .access_token,
            "destination-working-access"
        );
    }

    #[test]
    fn an_expired_entry_is_reported_but_does_not_block_a_valid_sibling() {
        let state = test_state(true);
        let expired = TransferSession::new(
            TransferProvider::JioTvPlus,
            0,
            Some(1),
            [
                ("authToken", "expired-auth"),
                ("number", "919000000000"),
                ("refreshToken", "expired-refresh"),
                ("ssoToken", "expired-sso"),
                ("subscriberId", "expired-sub"),
                ("unique", "expired-unique"),
                ("userId", "expired-user"),
            ]
            .into_iter()
            .map(|(key, value)| (key.to_string(), value.to_string())),
        )
        .unwrap();
        let valid = jiotv_transfer_session(&jiotv_credentials(), now_epoch_millis()).unwrap();
        let document = TransferDocument::new(now_epoch_seconds(), vec![valid, expired]).unwrap();

        let preview = preview_body(&state, &document, now_epoch_millis()).unwrap();
        let sessions = preview["sessions"].as_array().unwrap();
        assert!(sessions
            .iter()
            .any(|s| s["provider"] == "jiotv" && s["blocked"] == false));
        assert!(sessions.iter().any(|s| s["provider"] == "jiotv_plus"
            && s["expired"] == true
            && s["blocked"] == true));

        // Selecting only the valid sibling succeeds; selecting the expired one is refused.
        apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTv]),
        )
        .unwrap();
        let error = apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTvPlus]),
        )
        .unwrap_err();
        assert!(matches!(error, TransferError::ExpiredSession));
    }

    #[test]
    fn importing_an_inactive_provider_preserves_active_playback_context() {
        let state = test_state(true);
        crate::login::save(&state.store, &jiotv_credentials(), crate::login::TOUCH_ALL).unwrap();
        state.tv.set_credentials(jiotv_credentials());
        state
            .set_active_product(crate::state::ActiveProduct::Tv)
            .unwrap();
        let epoch = state.context_epoch();
        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![jiotv_plus_transfer_session(&extras_credentials(), now_epoch_millis()).unwrap()],
        )
        .unwrap();
        apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTvPlus]),
        )
        .unwrap();
        assert_eq!(state.active_product(), crate::state::ActiveProduct::Tv);
        assert_eq!(state.context_epoch(), epoch);
    }

    #[test]
    fn incomplete_credentials_are_not_offered_or_exported() {
        let state = test_state(false);
        let mut incomplete = jiotv_credentials();
        incomplete.refresh_token.clear();
        crate::login::save(&state.store, &incomplete, crate::login::TOUCH_ALL).unwrap();

        assert!(!export_available(
            &state,
            TransferProvider::JioTv,
            now_epoch_millis()
        ));
        assert!(provider_has_saved_login(&state, TransferProvider::JioTv));
        let error = build_export_document(
            &state,
            &BTreeSet::from([TransferProvider::JioTv]),
            now_epoch_millis(),
        )
        .unwrap_err();
        assert!(matches!(error, TransferError::NonPortableSession));
    }

    #[test]
    fn preview_and_import_both_refuse_a_partially_occupied_slot() {
        let state = test_state(true);
        let now = now_epoch_millis();
        let document = TransferDocument::new(
            now / 1000,
            vec![jiotv_transfer_session(&jiotv_credentials(), now).unwrap()],
        )
        .unwrap();
        state
            .store
            .set("refreshToken", "existing-test-value")
            .unwrap();
        assert_eq!(
            preview_body(&state, &document, now).unwrap()["sessions"][0]["replacesExisting"],
            true
        );
        let result = apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTv]),
        );
        assert!(matches!(result, Err(TransferError::ExistingSession)));
        assert_eq!(
            state.store.get_opt("refreshToken").as_deref(),
            Some("existing-test-value")
        );
    }

    #[test]
    fn preview_and_import_follow_a_login_cleared_by_a_separate_store_instance() {
        let dir = tempfile::tempdir().unwrap();
        let state = test_state_at(true, dir.path());
        let now = now_epoch_millis();
        let document = TransferDocument::new(
            now / 1000,
            vec![jiotv_plus_transfer_session(&extras_credentials(), now).unwrap()],
        )
        .unwrap();
        let key = crate::extras::STORE_KEY_CREDENTIALS;
        state.store.set(key, "partial-test-record").unwrap();
        assert!(provider_has_saved_login(
            &state,
            TransferProvider::JioTvPlus
        ));
        let other = Store::open(dir.path().to_str().unwrap()).unwrap();
        other.clear_many(&[key]).unwrap();
        assert!(provider_has_saved_login(
            &state,
            TransferProvider::JioTvPlus
        ));
        assert_eq!(
            preview_body(&state, &document, now).unwrap()["sessions"][0]["blocked"],
            false
        );
        let selected = BTreeSet::from([TransferProvider::JioTvPlus]);
        other.set(key, "new-test-record").unwrap();
        assert!(matches!(
            apply_document(&state, &document, &selected),
            Err(TransferError::ExistingSession)
        ));
        other.clear_many(&[key]).unwrap();
        assert_eq!(
            apply_document(&state, &document, &selected).unwrap(),
            vec![TransferProvider::JioTvPlus]
        );
    }

    #[test]
    fn clock_failure_inside_import_does_not_report_expiry_or_write() {
        let state = test_state(true);
        let now = now_epoch_millis();
        let document = TransferDocument::new(
            now / 1000,
            vec![jiotv_transfer_session(&jiotv_credentials(), now).unwrap()],
        )
        .unwrap();
        let calls = std::cell::Cell::new(0);
        let result = apply_document_with_clock(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTv]),
            || {
                let count = calls.get();
                calls.set(count + 1);
                if count == 0 {
                    Ok(now)
                } else {
                    Err(TransferError::Clock)
                }
            },
        );
        assert_eq!(calls.get(), 2);
        assert!(matches!(result, Err(TransferError::Clock)));
        assert!(!provider_has_saved_login(&state, TransferProvider::JioTv));
    }

    #[test]
    fn an_older_legacy_state_exports_without_migrating_or_reading_a_logged_out_session() {
        let state = test_state(true);
        let credentials = extras_credentials();
        state
            .store
            .set(
                crate::extras::STORE_KEY_CREDENTIALS_OLD,
                &serde_json::to_string(&credentials).unwrap(),
            )
            .unwrap();
        assert!(state
            .store
            .get_opt(crate::extras::STORE_KEY_CREDENTIALS)
            .is_none());

        // Discovery, preview/import conflict detection and export see the legacy record read-only.
        assert!(provider_has_saved_login(
            &state,
            TransferProvider::JioTvPlus
        ));
        let document = build_export_document(
            &state,
            &BTreeSet::from([TransferProvider::JioTvPlus]),
            now_epoch_millis(),
        )
        .unwrap();
        assert!(document.session(TransferProvider::JioTvPlus).is_some());
        assert!(
            state
                .store
                .get_opt(crate::extras::STORE_KEY_CREDENTIALS)
                .is_none(),
            "transfer reads must not migrate the legacy key"
        );

        // Logout removes both keys; a stale read must not restore the session through either path.
        state
            .store
            .clear_many(&[
                crate::extras::STORE_KEY_CREDENTIALS,
                crate::extras::STORE_KEY_CREDENTIALS_OLD,
            ])
            .unwrap();
        assert!(crate::extras::Credentials::load_read_only(&state.store).is_none());
        assert!(!provider_has_saved_login(
            &state,
            TransferProvider::JioTvPlus
        ));
    }

    #[test]
    fn importing_jiotv_plus_drops_the_previous_account_catalogue() {
        let state = test_state(true);
        state.extras.prime_for_test(
            extras_credentials(),
            vec![crate::extras::LiveChannel {
                content_id: "old-account-channel".into(),
                name: "Old account channel".into(),
                playback_type: "live".into(),
                ..Default::default()
            }],
            Some(std::collections::HashMap::from([(
                "OldProvider".to_string(),
                true,
            )])),
        );
        assert!(!state.extras.catalogue_channels().is_empty());

        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![jiotv_plus_transfer_session(&extras_credentials(), now_epoch_millis()).unwrap()],
        )
        .unwrap();
        apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTvPlus]),
        )
        .unwrap();

        assert!(
            state.extras.catalogue_channels().is_empty(),
            "the previous account's catalogue must not survive adoption"
        );
    }

    #[test]
    fn a_disabled_provider_is_blocked_in_preview() {
        let state = test_state(false);
        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![jiotv_plus_transfer_session(&extras_credentials(), now_epoch_millis()).unwrap()],
        )
        .unwrap();
        let preview = preview_body(&state, &document, now_epoch_millis()).unwrap();
        let session = &preview["sessions"].as_array().unwrap()[0];
        assert_eq!(session["providerDisabled"], true);
        assert_eq!(session["blocked"], true);
    }

    #[test]
    fn jiotv_plus_import_keeps_the_server_device_record() {
        let state = test_state(true);
        let device = serde_json::json!({
            "androidId": "server-device",
            "model": "AFTKA",
            "manufacturer": "Amazon",
            "osVersion": "9"
        })
        .to_string();
        state
            .store
            .set(crate::extras::STORE_KEY_DEVICE, &device)
            .unwrap();

        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![jiotv_plus_transfer_session(&extras_credentials(), now_epoch_millis()).unwrap()],
        )
        .unwrap();
        apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTvPlus]),
        )
        .unwrap();

        assert_eq!(
            state.store.get_opt(crate::extras::STORE_KEY_DEVICE),
            Some(device)
        );
    }

    fn authorized_state() -> (Arc<AppState>, String) {
        let state = test_state(false);
        state.access.set_password("long enough password").unwrap();
        let session = state
            .access
            .new_session(std::time::SystemTime::now())
            .unwrap();
        (state, session)
    }

    fn guarded_headers(session: &str) -> HeaderMap {
        let mut headers = HeaderMap::new();
        headers.insert(header::HOST, "localhost:5001".parse().unwrap());
        headers.insert(
            header::COOKIE,
            format!("{}={session}", crate::access::SESSION_COOKIE)
                .parse()
                .unwrap(),
        );
        headers.insert(header::CONTENT_TYPE, "application/json".parse().unwrap());
        headers.insert(CSRF_HEADER, "1".parse().unwrap());
        headers
    }

    fn loopback() -> SocketAddr {
        "127.0.0.1:5001".parse().unwrap()
    }

    #[test]
    fn transfer_guard_refuses_playlist_keys_open_servers_and_cleartext_lan() {
        let (state, session) = authorized_state();
        let headers = guarded_headers(&session);
        assert!(require_admin_transfer(&state, &headers, &None, false, &loopback()).is_ok());

        let mut open = test_state(false);
        Arc::get_mut(&mut open).unwrap().config.disable_auth = true;
        assert!(require_admin_transfer(&open, &headers, &None, false, &loopback()).is_err());

        assert!(require_admin_transfer(
            &state,
            &headers,
            &Some(Extension(KeyPrefix("/k/key/".into()))),
            false,
            &loopback()
        )
        .is_err());

        let lan: SocketAddr = "192.168.1.10:5001".parse().unwrap();
        assert!(require_admin_transfer(&state, &headers, &None, false, &lan).is_err());

        let mut missing_csrf = headers.clone();
        missing_csrf.remove(CSRF_HEADER);
        assert!(require_admin_transfer(&state, &missing_csrf, &None, false, &loopback()).is_err());

        let mut cross_origin = headers.clone();
        cross_origin.insert(header::ORIGIN, "https://evil.example".parse().unwrap());
        assert!(require_admin_transfer(&state, &cross_origin, &None, false, &loopback()).is_err());
    }

    #[test]
    fn transport_needs_tls_or_a_real_loopback_peer() {
        let (_, session) = authorized_state();
        let headers = guarded_headers(&session);
        let lan: SocketAddr = "192.168.1.10:5001".parse().unwrap();

        assert!(transport_is_secure(&headers, true, &lan, None));
        assert!(transport_is_secure(&headers, false, &loopback(), None));

        let mut public_host = headers.clone();
        public_host.insert(header::HOST, "tv.example.com".parse().unwrap());
        assert!(!transport_is_secure(&public_host, false, &lan, None));
        assert!(!transport_is_secure(&public_host, false, &loopback(), None));

        let mut forwarded = public_host.clone();
        forwarded.insert(
            "forwarded",
            "proto=https;host=tv.example.com".parse().unwrap(),
        );
        forwarded.insert("x-forwarded-proto", "https".parse().unwrap());
        assert!(!transport_is_secure(&forwarded, false, &lan, None));
        let mut loopback_forwarded = headers.clone();
        loopback_forwarded.insert(
            "forwarded",
            "proto=https;host=localhost:5001".parse().unwrap(),
        );
        assert!(!transport_is_secure(
            &loopback_forwarded,
            false,
            &loopback(),
            None
        ));
        assert!(!transport_is_secure(&loopback_forwarded, true, &lan, None));
    }

    #[test]
    fn configured_public_origin_and_forwarded_headers_do_not_admit_cleartext() {
        let (mut state, session) = authorized_state();
        Arc::get_mut(&mut state).unwrap().config.public_origin =
            "https://tv.example.com".to_string();
        let mut headers = guarded_headers(&session);
        headers.insert(header::HOST, "tv.example.com".parse().unwrap());
        headers.insert(header::ORIGIN, "https://tv.example.com".parse().unwrap());
        headers.insert(
            "forwarded",
            "proto=https;host=tv.example.com".parse().unwrap(),
        );
        headers.insert("x-forwarded-proto", "https".parse().unwrap());
        let lan: SocketAddr = "192.168.1.10:5001".parse().unwrap();
        assert!(require_admin_transfer(&state, &headers, &None, false, &lan).is_err());
    }

    #[test]
    fn origin_and_media_type_checks_are_canonical_and_exact() {
        let (state, session) = authorized_state();
        let mut headers = guarded_headers(&session);
        headers.insert(header::ORIGIN, "http://LOCALHOST:5001".parse().unwrap());
        assert!(require_admin_transfer(&state, &headers, &None, false, &loopback()).is_ok());

        let mut wrong_origin = headers.clone();
        wrong_origin.insert(header::ORIGIN, "http://localhost:5002".parse().unwrap());
        assert!(require_admin_transfer(&state, &wrong_origin, &None, false, &loopback()).is_err());

        let mut json_with_charset = headers.clone();
        json_with_charset.insert(
            header::CONTENT_TYPE,
            "application/json; charset=utf-8".parse().unwrap(),
        );
        assert!(
            require_admin_transfer(&state, &json_with_charset, &None, false, &loopback()).is_ok()
        );

        let mut jsonp = headers.clone();
        jsonp.insert(header::CONTENT_TYPE, "application/jsonp".parse().unwrap());
        assert!(require_admin_transfer(&state, &jsonp, &None, false, &loopback()).is_err());

        let mut cross_site = headers.clone();
        cross_site.insert("sec-fetch-site", "cross-site".parse().unwrap());
        assert!(require_admin_transfer(&state, &cross_site, &None, false, &loopback()).is_err());

        let mut malformed_origin = headers.clone();
        malformed_origin.append(
            header::ORIGIN,
            axum::http::HeaderValue::from_bytes(&[0xff]).unwrap(),
        );
        assert!(
            require_admin_transfer(&state, &malformed_origin, &None, false, &loopback()).is_err()
        );

        let mut duplicate_origin = headers.clone();
        duplicate_origin.append(header::ORIGIN, "http://localhost:5001".parse().unwrap());
        assert!(
            require_admin_transfer(&state, &duplicate_origin, &None, false, &loopback()).is_err()
        );

        // HTTP/2 may provide :authority through the request URI without a Host header.
        let mut h2 = headers;
        h2.remove(header::HOST);
        h2.insert(header::ORIGIN, "https://tv.example.com".parse().unwrap());
        let authority: axum::http::Uri = "https://tv.example.com/".parse().unwrap();
        let lan: SocketAddr = "192.168.1.10:5001".parse().unwrap();
        assert!(
            require_admin_transfer_with_uri(&state, &h2, &None, true, &lan, Some(&authority))
                .is_ok()
        );

        // Cleartext HTTP/2 on loopback may also omit Host and supply only :authority.
        let mut cleartext_h2 = h2.clone();
        cleartext_h2.insert(header::ORIGIN, "http://localhost:5001".parse().unwrap());
        let local_authority: axum::http::Uri = "http://localhost:5001/".parse().unwrap();
        assert!(require_admin_transfer_with_uri(
            &state,
            &cleartext_h2,
            &None,
            false,
            &loopback(),
            Some(&local_authority)
        )
        .is_ok());

        // A conflicting Host and :authority are ambiguous and must fail closed.
        let mut conflicting = cleartext_h2;
        conflicting.insert(header::HOST, "localhost:5001".parse().unwrap());
        let other_authority: axum::http::Uri = "http://evil.example:5001/".parse().unwrap();
        assert!(require_admin_transfer_with_uri(
            &state,
            &conflicting,
            &None,
            false,
            &loopback(),
            Some(&other_authority)
        )
        .is_err());
    }

    #[tokio::test]
    async fn a_cancelled_kdf_job_keeps_its_permit_until_the_job_returns() {
        let permits = Arc::new(tokio::sync::Semaphore::new(1));
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let handle = spawn_with_permit(&permits, move || {
            started_tx.send(()).unwrap();
            release_rx.recv().unwrap();
            Ok::<(), TransferError>(())
        })
        .unwrap();
        started_rx
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap();
        // Dropping/aborting the request-side handle must not free CPU capacity while the blocking
        // job is still running.
        handle.abort();
        assert!(permits.clone().try_acquire_owned().is_err());
        release_tx.send(()).unwrap();
        for _ in 0..100 {
            if permits.clone().try_acquire_owned().is_ok() {
                return;
            }
            tokio::time::sleep(std::time::Duration::from_millis(10)).await;
        }
        panic!("blocking KDF permit was not released after the job returned");
    }

    #[tokio::test]
    async fn preview_reports_providers_without_exposing_a_credential() {
        let (state, session) = authorized_state();
        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![
                jiotv_transfer_session(&jiotv_credentials(), now_epoch_millis()).unwrap(),
                jiotv_plus_transfer_session(&extras_credentials(), now_epoch_millis()).unwrap(),
            ],
        )
        .unwrap();
        let file = encrypt_document(&document, "correct horse battery staple 2026").unwrap();
        let body = Body::from(
            serde_json::json!({
                "passphrase": "correct horse battery staple 2026",
                "file": base64::engine::general_purpose::STANDARD.encode(file),
            })
            .to_string(),
        );

        let response = preview(
            State(state),
            ConnectInfo(loopback()),
            None,
            None,
            guarded_headers(&session),
            "/".parse().unwrap(),
            body,
        )
        .await;

        assert_eq!(response.status(), StatusCode::OK);
        let bytes = axum::body::to_bytes(response.into_body(), 64 * 1024)
            .await
            .unwrap();
        let text = String::from_utf8(bytes.to_vec()).unwrap();
        assert!(text.contains("\"provider\":\"jiotv\""));
        assert!(text.contains("\"provider\":\"jiotv_plus\""));
        for secret in [
            "synthetic-access",
            "synthetic-sso",
            "synthetic-plus-auth",
            "synthetic-plus-sso",
            "correct horse",
        ] {
            assert!(!text.contains(secret), "preview leaked {secret}");
        }
    }

    #[test]
    fn selecting_a_provider_missing_from_the_file_changes_nothing() {
        let state = test_state(true);
        crate::login::save(&state.store, &jiotv_credentials(), crate::login::TOUCH_ALL).unwrap();
        let before = state.store.get_opt("accessToken");
        let document = TransferDocument::new(
            now_epoch_seconds(),
            vec![jiotv_transfer_session(&jiotv_credentials(), now_epoch_millis()).unwrap()],
        )
        .unwrap();

        let error = apply_document(
            &state,
            &document,
            &BTreeSet::from([TransferProvider::JioTvPlus]),
        )
        .unwrap_err();
        assert!(matches!(error, TransferError::InvalidSession));
        assert_eq!(state.store.get_opt("accessToken"), before);
    }
}
