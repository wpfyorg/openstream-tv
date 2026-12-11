//! The JSON API behind the web UI. Mirrors `internal/handlers/api.go`.
//! Routes under `/api/auth/` are open; the rest need an admin session
//! (checked by the gate middleware in `server.rs`), except in the slim
//! build, which does not compile this module in at all.

use crate::state::AppState;
use axum::extract::{ConnectInfo, Path, Query, State};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde::Deserialize;
use serde_json::json;
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::Arc;
#[cfg(feature = "beta")]
use std::sync::OnceLock;
use std::time::SystemTime;

pub type SharedState = Arc<AppState>;

/// `secure` is true for sessions created over the TLS listener, so the browser
/// never replays an HTTPS-authenticated session over the plain-HTTP listener.
fn session_cookie_header(value: &str, secure: bool) -> String {
    format!(
        "{}={}; Path=/; HttpOnly; SameSite=Strict; Max-Age={}{}",
        crate::access::SESSION_COOKIE,
        value,
        crate::access::SESSION_TTL.as_secs(),
        if secure { "; Secure" } else { "" },
    )
}

fn clear_cookie_header() -> String {
    format!(
        "{}=; Path=/; HttpOnly; Max-Age=0",
        crate::access::SESSION_COOKIE
    )
}

fn err(status: StatusCode, message: impl Into<String>) -> Response {
    (status, Json(json!({"message": message.into()}))).into_response()
}

pub fn has_session(state: &AppState, cookie_header: Option<&str>) -> bool {
    let Some(cookies) = cookie_header else {
        return false;
    };
    for part in cookies.split(';') {
        let part = part.trim();
        if let Some(v) = part.strip_prefix(&format!("{}=", crate::access::SESSION_COOKIE)) {
            return state.access.valid_session(v, SystemTime::now());
        }
    }
    false
}

/// The `/k/<key>` prefix the gate middleware stripped from this request, if
/// any. Inserted as a request extension so downstream handlers (here, and
/// URL-building for playlists) can see it without re-parsing the path.
#[derive(Clone, Default)]
pub struct KeyPrefix(pub String);

pub async fn auth_state(
    State(state): State<SharedState>,
    prefix: Option<axum::Extension<KeyPrefix>>,
    headers: axum::http::HeaderMap,
) -> impl IntoResponse {
    let authed = state.config.disable_auth
        || has_session(
            &state,
            headers.get(header::COOKIE).and_then(|v| v.to_str().ok()),
        );
    let key_presented = prefix.map(|p| !p.0 .0.is_empty()).unwrap_or(false);
    Json(json!({
        "passwordSet": state.access.has_password(),
        "authenticated": authed,
        "keyPresented": key_presented,
        "authDisabled": state.config.disable_auth,
    }))
}

#[derive(Deserialize)]
pub struct PasswordBody {
    password: String,
}

pub async fn auth_setup(
    State(state): State<SharedState>,
    prefix: Option<axum::Extension<KeyPrefix>>,
    https: Option<axum::Extension<crate::tls::Https>>,
    Json(body): Json<PasswordBody>,
) -> Response {
    if state.access.has_password() {
        return err(StatusCode::CONFLICT, "a password is already set");
    }
    let has_prefix = prefix.map(|p| !p.0 .0.is_empty()).unwrap_or(false);
    if !has_prefix && !state.config.disable_auth {
        return err(
            StatusCode::FORBIDDEN,
            "open the setup link that contains the access key",
        );
    }
    match state.access.set_password(&body.password) {
        Ok(()) => login_response(&state, https.is_some()),
        Err(crate::access::AccessError::WeakPassword(n)) => err(
            StatusCode::BAD_REQUEST,
            format!("the password needs at least {n} characters"),
        ),
        Err(_) => err(
            StatusCode::INTERNAL_SERVER_ERROR,
            "cannot save the password",
        ),
    }
}

pub async fn auth_login(
    State(state): State<SharedState>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    https: Option<axum::Extension<crate::tls::Https>>,
    Json(body): Json<PasswordBody>,
) -> Response {
    match state
        .access
        .login(&addr.ip().to_string(), &body.password, SystemTime::now())
    {
        Ok(true) => login_response(&state, https.is_some()),
        Ok(false) => err(StatusCode::UNAUTHORIZED, "wrong password"),
        Err(crate::access::AccessError::TooManyAttempts) => err(
            StatusCode::TOO_MANY_REQUESTS,
            "too many wrong passwords, try again later",
        ),
        Err(_) => err(StatusCode::BAD_REQUEST, "no password is set yet"),
    }
}

fn login_response(state: &AppState, secure: bool) -> Response {
    let session = match state.access.new_session(SystemTime::now()) {
        Ok(s) => s,
        Err(_) => return err(StatusCode::INTERNAL_SERVER_ERROR, "cannot start a session"),
    };
    let mut resp = Json(json!({"status": true})).into_response();
    resp.headers_mut().insert(
        header::SET_COOKIE,
        session_cookie_header(&session, secure).parse().unwrap(),
    );
    resp
}

pub async fn auth_logout() -> Response {
    let mut resp = Json(json!({"status": true})).into_response();
    resp.headers_mut()
        .insert(header::SET_COOKIE, clear_cookie_header().parse().unwrap());
    resp
}

#[derive(Deserialize)]
pub struct ChangePasswordBody {
    current: String,
    new: String,
}

pub async fn account_password(
    State(state): State<SharedState>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    https: Option<axum::Extension<crate::tls::Https>>,
    Json(body): Json<ChangePasswordBody>,
) -> Response {
    match state
        .access
        .login(&addr.ip().to_string(), &body.current, SystemTime::now())
    {
        Ok(true) => {}
        Ok(false) => return err(StatusCode::UNAUTHORIZED, "the current password is wrong"),
        Err(crate::access::AccessError::TooManyAttempts) => {
            return err(
                StatusCode::TOO_MANY_REQUESTS,
                "too many wrong passwords, try again later",
            );
        }
        Err(_) => return err(StatusCode::UNAUTHORIZED, "the current password is wrong"),
    }
    match state.access.set_password(&body.new) {
        Ok(()) => login_response(&state, https.is_some()),
        Err(e) => err(StatusCode::BAD_REQUEST, e.to_string()),
    }
}

pub async fn status(State(state): State<SharedState>) -> Response {
    let playlist = if state.config.disable_auth {
        "/playlist.m3u".to_string()
    } else {
        match state.access.playlist_path() {
            Ok(p) => p,
            Err(_) => {
                return err(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "cannot read the access key",
                );
            }
        }
    };
    let epg_path = format!("{}epg.xml.gz", playlist.trim_end_matches("playlist.m3u"));
    use crate::api_transfer::{export_available, provider_has_saved_login};
    use crate::login_transfer::{now_epoch_millis_checked, TransferProvider};

    let tv_plan = state.tv.plan_summary().await;
    let now = now_epoch_millis_checked().ok();
    let mut body = json!({
        "version": env!("CARGO_PKG_VERSION"),
        "jiotv": {
            "loggedIn": state.tv.logged_in(),
            "savedLogin": provider_has_saved_login(&state, TransferProvider::JioTv),
        },
        "extras": {
            "enabled": state.extras.enabled(),
            "connected": state.extras.connected(),
            "savedLogin": provider_has_saved_login(&state, TransferProvider::JioTvPlus),
        },
        "providerTransfer": {
            "jiotv": now.is_some_and(|now| export_available(&state, TransferProvider::JioTv, now)),
            "jiotv_plus": state.extras.enabled()
                && now.is_some_and(|now| export_available(&state, TransferProvider::JioTvPlus, now)),
        },
        "fastway": {"enabled": state.fastway.enabled(), "connected": state.fastway.connected()},
        "catalogue": {
            "activeProduct": state.active_product().as_str(),
            "preferredProduct": state
                .preferred_product()
                .map(|product| product.store_name())
                .unwrap_or_else(|| state.active_product().store_name()),
            "extrasEntitlementsAvailable": state.extras.entitlements_available(),
            "extrasEntitlementsApplied": state.extras.entitlements_applied(),
            "extrasEntitlementStatus": state.extras.entitlement_status().as_str(),
            "tvPlanDataAvailable": tv_plan.is_some(),
            "tvActivePlanCount": tv_plan.as_ref().map(|summary| summary.active_plan_count),
            "tvPlanProviderCount": tv_plan.as_ref().map(|summary| summary.provider_count),
            "tvLinearEntitlement": "unknown"
        },
        "playlistPath": playlist,
        "epgPath": epg_path,
        "httpPort": state.listen.get().map(|l| l.http),
        "tlsPort": state.listen.get().and_then(|l| l.tls),
        "publicOrigin": if state.config.public_origin.is_empty() {
            state.tunnel_origin.get().map(String::as_str)
        } else {
            Some(state.config.public_origin.as_str())
        },
        "epg": state.config.epg,
        "drm": state.config.drm,
        "logoutDisabled": state.config.disable_logout,
    });
    merge_beta_status(&mut body, &state);
    Json(body).into_response()
}

/// Adds the beta providers' status keys. Every build reports the same keys: a
/// stable build has no beta provider state, so it reports them disabled and the
/// UI renders no beta cards. Keeping the shape identical means a client never
/// has to guess whether a provider key exists.
fn merge_beta_status(body: &mut serde_json::Value, state: &AppState) {
    #[cfg(feature = "beta")]
    if let Some(map) = body.as_object_mut() {
        map.insert(
            "airtel".to_string(),
            json!({
                "enabled": state.airtel.enabled(),
                "connected": state.airtel.connected(),
                "artifact": {
                    "package": crate::airtel::PACKAGE,
                    "version": crate::airtel::VERSION_NAME,
                    "versionCode": crate::airtel::VERSION_CODE,
                    "sha256": crate::airtel::ARTIFACT_SHA256,
                }
            }),
        );
        map.insert(
            "playbox".to_string(),
            json!({
                "enabled": state.playbox.enabled(),
                "connected": state.playbox.connected(),
                "artifact": {
                    "package": crate::playbox::PACKAGE,
                    "version": crate::playbox::VERSION_NAME,
                    "versionCode": crate::playbox::VERSION_CODE,
                    "sha256": crate::playbox::ARTIFACT_SHA256,
                }
            }),
        );
        map.insert(
            "tataplay".to_string(),
            crate::tataplay::status(
                state.config.tataplay,
                crate::tataplay::Credentials::load(&state.store).is_some(),
            ),
        );
        map.insert(
            "vzy".to_string(),
            json!({
                "enabled": state.vzy.enabled(),
                "connected": state.vzy.connected(),
                "activeProduct": state.active_product().as_str(),
                "tier": "anonymous-free",
                "artifact": {
                    "package": crate::vzy::PACKAGE,
                    "version": crate::vzy::VERSION_NAME,
                    "versionCode": crate::vzy::VERSION_CODE,
                    "sha256": crate::vzy::ARTIFACT_SHA256,
                }
            }),
        );
    }
    #[cfg(not(feature = "beta"))]
    {
        let _ = state;
        if let Some(map) = body.as_object_mut() {
            for provider in ["airtel", "playbox", "tataplay", "vzy"] {
                map.insert(
                    provider.to_string(),
                    json!({"enabled": false, "connected": false}),
                );
            }
        }
    }
}

#[derive(serde::Serialize)]
struct ApiChannel {
    id: String,
    name: String,
    logo: String,
    category: String,
    language: String,
    hd: bool,
    extras: bool,
    fastway: bool,
    playbox: bool,
    vzy: bool,
    catchup: bool,
    #[serde(rename = "requiresSubscription")]
    requires_subscription: bool,
    playable: bool,
}

pub async fn channels(
    State(state): State<SharedState>,
    Query(q): Query<HashMap<String, String>>,
) -> Response {
    let all = match state
        .visible_channels(q.get("availability").is_some_and(|v| v == "all"))
        .await
    {
        Ok(l) => l,
        Err(e) => return err(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()),
    };

    let mut out: Vec<ApiChannel> = all
        .iter()
        .map(|ch| {
            let logo = if ch.logo_url.starts_with("http://") || ch.logo_url.starts_with("https://")
            {
                ch.logo_url.clone()
            } else {
                format!("/jtvimage/{}", ch.logo_url)
            };
            let (playbox, vzy) = beta_channel_flags(&ch.id);
            ApiChannel {
                id: ch.id.clone(),
                name: ch.name.clone(),
                logo,
                category: crate::television::category_name(ch.category).to_string(),
                language: crate::television::language_name(ch.language).to_string(),
                hd: ch.is_hd,
                extras: ch.id.starts_with(crate::extras::ID_PREFIX),
                fastway: ch.id.starts_with(crate::fastway::ID_PREFIX),
                playbox,
                vzy,
                catchup: ch.is_catchup_available,
                requires_subscription: ch.requires_subscription(),
                playable: state.is_playable(&ch.id),
            }
        })
        .collect();
    out.sort_by_key(|c| !c.playable);
    Json(json!({"channels": out})).into_response()
}

/// The channel-list source flags for the beta providers. Stable builds have no
/// beta catalogues, so both flags stay false.
fn beta_channel_flags(id: &str) -> (bool, bool) {
    #[cfg(feature = "beta")]
    {
        (
            crate::playbox::is_playbox_channel(id),
            crate::vzy::is_vzy_channel(id),
        )
    }
    #[cfg(not(feature = "beta"))]
    {
        let _ = id;
        (false, false)
    }
}

#[derive(Deserialize)]
pub struct JioTvOtpBody {
    number: String,
    #[serde(default)]
    otp: String,
}

/// `POST /login/sendOTP`: sends a JioTV login OTP. Mirrors
/// `LoginSendOTPHandler`.
pub async fn jiotv_send_otp(
    State(state): State<SharedState>,
    Json(body): Json<JioTvOtpBody>,
) -> Response {
    if body.number.is_empty() {
        return err(StatusCode::BAD_REQUEST, "Mobile Number is required");
    }
    match crate::login::LoginClient::new(state.http.clone())
        .send_otp(&body.number)
        .await
    {
        Ok(sent) => Json(json!({"status": sent})).into_response(),
        Err(e) => err(
            StatusCode::INTERNAL_SERVER_ERROR,
            format!("Could not send the OTP: {e}"),
        ),
    }
}

/// `POST /login/verifyOTP`: completes the JioTV login and loads it. Mirrors
/// `LoginVerifyOTPHandler`.
pub async fn jiotv_verify_otp(
    State(state): State<SharedState>,
    Json(body): Json<JioTvOtpBody>,
) -> Response {
    if body.number.is_empty() || body.otp.is_empty() {
        return err(
            StatusCode::BAD_REQUEST,
            "Mobile Number and OTP are required",
        );
    }
    let login_epoch = state.tv.login_epoch();
    let creds = match crate::login::LoginClient::new(state.http.clone())
        .verify_otp(&body.number, &body.otp, &state.tv.device_id)
        .await
    {
        Ok(Some(c)) => c,
        Ok(None) => {
            return Json(json!({"status": "failed", "message": "Invalid OTP"})).into_response();
        }
        Err(e) => {
            return err(
                StatusCode::INTERNAL_SERVER_ERROR,
                format!("Could not verify the OTP: {e}"),
            );
        }
    };
    install_verified_jiotv_login(state, login_epoch, creds).await
}

async fn install_verified_jiotv_login(
    state: SharedState,
    login_epoch: u64,
    creds: crate::television::Credentials,
) -> Response {
    let _provider_guard = crate::provider_lock::acquire().await;
    if state.tv.login_epoch() != login_epoch {
        return err(StatusCode::CONFLICT, "The JioTV login changed while this code was being verified. Request a new code and try again.");
    }
    match crate::login::save(&state.store, &creds, crate::login::TOUCH_ALL) {
        Ok(()) => {}
        // The rename already published the login. Adopt it below and report success rather than
        // telling the user the OTP failed after their session was actually written.
        Err(e) if e.committed() => {
            tracing::warn!("JioTV login was saved but not made durable: {e}");
        }
        Err(e) => {
            return err(
                StatusCode::INTERNAL_SERVER_ERROR,
                format!("cannot save the login: {e}"),
            );
        }
    }
    // Signing in to a provider makes it the one the catalogue is drawn from.
    if let Err(e) = state.set_active_product(crate::state::ActiveProduct::Tv) {
        tracing::warn!("cannot save the active provider: {e}");
    }
    state.invalidate_context();
    state.tv.set_credentials(creds);
    state.extras.invalidate_account_context();
    // A request that entered after the first rotation still used the old
    // credentials; rotate again now that the new ones are installed.
    state.invalidate_context();
    crate::epg::trigger_regeneration(&state);
    Json(json!({"status": "success"})).into_response()
}

pub async fn jiotv_logout(State(state): State<SharedState>) -> Response {
    if state.config.disable_logout {
        return err(StatusCode::FORBIDDEN, "logout is disabled");
    }
    let _provider_guard = crate::provider_lock::acquire().await;
    match crate::login::clear(&state.store) {
        Ok(()) => {
            clear_jiotv_runtime(&state);
            Json(json!({"status": true})).into_response()
        }
        // The store already removed the login. Clear runtime state to match it, but do not claim
        // a confirmed logout when a restart might still restore the file.
        Err(e) if e.committed() => {
            clear_jiotv_runtime(&state);
            tracing::warn!("JioTV logout durability could not be confirmed: {e}");
            logout_not_durable("JioTV")
        }
        Err(e) => err(
            StatusCode::INTERNAL_SERVER_ERROR,
            format!("cannot clear the saved JioTV login: {e}"),
        ),
    }
}

fn logout_not_durable(provider: &str) -> Response {
    (
        StatusCode::INTERNAL_SERVER_ERROR,
        Json(json!({
            "status": false,
            "committed": true,
            "durable": false,
            "message": format!("The {provider} login was cleared, but the server could not confirm the change will survive a restart."),
        })),
    )
        .into_response()
}

fn clear_jiotv_runtime(state: &std::sync::Arc<AppState>) {
    state.invalidate_context();
    state.tv.clear_credentials();
    state.extras.invalidate_account_context();
    state.invalidate_context();
    crate::epg::trigger_regeneration(state);
}

pub async fn rotate_key(State(state): State<SharedState>) -> Response {
    if state.config.disable_auth {
        return err(StatusCode::BAD_REQUEST, "auth is disabled");
    }
    if state.access.rotate().is_err() {
        return err(StatusCode::INTERNAL_SERVER_ERROR, "cannot rotate the key");
    }
    status(State(state)).await
}

#[derive(Deserialize)]
pub struct ExtrasSendOtpBody {
    number: String,
    connection: Option<usize>,
}

/// `POST /api/extras/login/sendOTP`. The first call (number only) returns
/// the fibre connections on the number when there's a choice; a second call
/// with `connection` sends the OTP for that connection. Mirrors
/// `ExtrasSendOTPHandler`.
pub async fn extras_send_otp(
    State(state): State<SharedState>,
    Json(body): Json<ExtrasSendOtpBody>,
) -> Response {
    if !state.extras.enabled() {
        return err(StatusCode::BAD_REQUEST, "extras is not enabled");
    }
    match state.extras.send_otp(&body.number, body.connection).await {
        Ok(outcome) => {
            let connections: Vec<_> = outcome
                .connections
                .iter()
                .enumerate()
                .map(|(i, c)| {
                    let tail = if c.identifier.len() > 4 { &c.identifier[c.identifier.len() - 4..] } else { &c.identifier };
                    json!({"index": i, "name": c.name, "product": c.product_name, "lineEndsWith": tail})
                })
                .collect();
            Json(json!({"status": outcome.sent, "connections": connections})).into_response()
        }
        Err(e) => err(
            StatusCode::INTERNAL_SERVER_ERROR,
            format!("Could not send the OTP: {e}"),
        ),
    }
}

#[derive(Deserialize)]
pub struct ExtrasVerifyOtpBody {
    number: String,
    otp: String,
}

/// `POST /api/extras/login/verifyOTP`. Mirrors `ExtrasVerifyOTPHandler`.
pub async fn extras_verify_otp(
    State(state): State<SharedState>,
    Json(body): Json<ExtrasVerifyOtpBody>,
) -> Response {
    if !state.extras.enabled() {
        return err(StatusCode::BAD_REQUEST, "extras is not enabled");
    }
    // Keep the old session usable during upstream verification/exchange. The state commits the
    // candidate atomically only after reacquiring the provider lock and validating its snapshot.
    let installed = std::sync::atomic::AtomicBool::new(false);
    let result = state
        .extras
        .verify_otp(&body.number, &body.otp, &state.store, |exchanged| {
            installed.store(true, std::sync::atomic::Ordering::SeqCst);
            state.invalidate_context();
            if exchanged {
                if let Err(e) = state.set_active_product(crate::state::ActiveProduct::Extras) {
                    tracing::warn!("cannot save the active provider: {e}");
                }
            }
        })
        .await;
    // Rotate once more after a completed login so cached URLs resolved before commit are discarded.
    if installed.load(std::sync::atomic::Ordering::SeqCst) {
        state.invalidate_context();
        crate::epg::trigger_regeneration(&state);
    }
    match result {
        Ok(ok) => Json(json!({"status": ok})).into_response(),
        Err(e) => err(StatusCode::BAD_REQUEST, e.to_string()),
    }
}

/// `POST /api/extras/logout`. Mirrors `ExtrasLogoutHandler` (the device is
/// kept so a later login reuses the same device slot).
pub async fn extras_logout(State(state): State<SharedState>) -> Response {
    if state.config.disable_logout {
        return err(StatusCode::FORBIDDEN, "logout is disabled");
    }
    let _provider_guard = crate::provider_lock::acquire().await;
    state.invalidate_context();
    match state.extras.logout(&state.store) {
        Ok(()) => {
            state.invalidate_context();
            crate::epg::trigger_regeneration(&state);
            Json(json!({"status": true})).into_response()
        }
        // `logout` already dropped the runtime credentials when the remove committed. Report the
        // durability failure instead of a plain success.
        Err(e) if e.committed() => {
            state.invalidate_context();
            crate::epg::trigger_regeneration(&state);
            tracing::warn!("JioTV+ logout durability could not be confirmed: {e}");
            logout_not_durable("JioTV+")
        }
        Err(e) => err(
            StatusCode::INTERNAL_SERVER_ERROR,
            format!("cannot clear the saved JioTV+ login: {e}"),
        ),
    }
}

#[derive(Deserialize)]
pub struct UnlockBody {
    code: String,
}

fn extras_status(state: &AppState) -> serde_json::Value {
    json!({
        "enabled": state.extras.enabled(),
        "connected": state.extras.connected(),
        "activeProduct": state.active_product().as_str(),
    })
}

pub async fn extras_status_get(State(state): State<SharedState>) -> Response {
    Json(json!({"status": true, "extras": extras_status(&state)})).into_response()
}

#[derive(Deserialize)]
pub struct ActivateProviderBody {
    provider: String,
}

/// `POST /api/providers/activate`: chooses the single provider whose
/// catalogue the UI, playlist and playback routes expose. The selection is
/// persisted; a disconnected provider stays selected but falls back until it
/// reconnects.
pub async fn providers_activate(
    State(state): State<SharedState>,
    Json(body): Json<ActivateProviderBody>,
) -> Response {
    let Some(product) = crate::state::ActiveProduct::from_name(body.provider.trim()) else {
        return err(
            StatusCode::BAD_REQUEST,
            format!(
                "provider must be {}",
                crate::state::PROVIDER_IDS.replace('|', ", ")
            ),
        );
    };
    if !state.provider_enabled(product) {
        return err(
            StatusCode::BAD_REQUEST,
            format!("{} is not enabled", product.store_name()),
        );
    }
    let before = state.active_product();
    if let Err(e) = state.set_active_product(product) {
        return err(
            StatusCode::INTERNAL_SERVER_ERROR,
            format!("cannot save the provider: {e}"),
        );
    }
    if state.active_product() != before {
        state.invalidate_context();
        crate::epg::trigger_regeneration(&state);
    }
    Json(json!({
        "status": true,
        "provider": product.store_name(),
        "activeProduct": state.active_product().as_str(),
    }))
    .into_response()
}

#[derive(Deserialize)]
pub struct FastwayLoginBody {
    username: String,
    password: String,
}

fn fastway_status(state: &AppState) -> serde_json::Value {
    json!({
        "enabled": state.fastway.enabled(),
        "connected": state.fastway.connected(),
        "activeProduct": state.active_product().as_str(),
    })
}

pub async fn fastway_status_get(State(state): State<SharedState>) -> Response {
    Json(json!({"status": true, "fastway": fastway_status(&state)})).into_response()
}

/// `POST /api/fastway/login` — connects the optional Fastway provider. The
/// credentials are saved in the local runtime store so the server can renew an
/// expired token without asking the user again.
pub async fn fastway_login(
    State(state): State<SharedState>,
    Json(body): Json<FastwayLoginBody>,
) -> Response {
    // No enabled check: signing in is what turns Fastway on, so a server that
    // started without it still accepts the first login.
    if body.username.trim().is_empty() || body.password.is_empty() {
        return err(
            StatusCode::BAD_REQUEST,
            "username and password are required",
        );
    }
    // Fastway installs the new credentials as soon as its login response
    // arrives, so rotate only after success: a rejected password must not cut
    // off viewers of the account that is still connected.
    match state
        .fastway
        .login(&body.username, &body.password, &state.store)
        .await
    {
        Ok(()) => {
            if let Err(e) = state.set_active_product(crate::state::ActiveProduct::Fastway) {
                tracing::warn!("cannot save the active provider: {e}");
            }
            state.invalidate_context();
            crate::epg::trigger_regeneration(&state);
            Json(json!({"status": true, "fastway": fastway_status(&state)})).into_response()
        }
        Err(e) => err(StatusCode::BAD_REQUEST, e.to_string()),
    }
}

/// `POST /api/fastway/logout` — disconnects Fastway and falls back to the next
/// active provider.
pub async fn fastway_logout(State(state): State<SharedState>) -> Response {
    if state.config.disable_logout {
        return err(StatusCode::FORBIDDEN, "logout is disabled");
    }
    state.invalidate_context();
    match state.fastway.logout(&state.store).await {
        Ok(()) => {
            state.invalidate_context();
            crate::epg::trigger_regeneration(&state);
            Json(json!({"status": true})).into_response()
        }
        Err(e) => err(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()),
    }
}

/// `POST /api/extras/unlock`. Only reached when the channel search box's
/// own shape test decided the query looked like an unlock code (see
/// `unlock.rs`), so this never sees an ordinary search. Rate-limited per IP
/// like admin login; a wrong code gets the same generic message regardless
/// of which part was wrong.
pub async fn extras_unlock(
    State(state): State<SharedState>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    Json(body): Json<UnlockBody>,
) -> Response {
    if !crate::unlock::looks_like_code(&body.code) {
        return err(StatusCode::BAD_REQUEST, "wrong code");
    }
    let ip = addr.ip().to_string();
    let now = SystemTime::now();
    if !state.unlock_limiter.allowed(&ip, now) {
        return err(
            StatusCode::TOO_MANY_REQUESTS,
            "too many attempts, try again later",
        );
    }
    let Some(public_ip) = state.public_ip.get().await else {
        return err(
            StatusCode::SERVICE_UNAVAILABLE,
            "the server's public IPv4 address isn't available right now, so no unlock code will work",
        );
    };
    if !crate::unlock::code_matches(public_ip, now, &body.code) {
        state.unlock_limiter.record_failure(&ip, now);
        return err(StatusCode::UNAUTHORIZED, "wrong code");
    }
    state.unlock_limiter.record_success(&ip);
    let _provider_guard = crate::provider_lock::acquire().await;
    if let Err(e) = state.store.set(crate::unlock::STORE_KEY_UNLOCKED, "true") {
        tracing::warn!("extras unlock: cannot save: {e}");
    }
    state.invalidate_context();
    state.extras.set_unlocked(true, &state.http, &state.store);
    state.invalidate_context();
    crate::epg::trigger_regeneration(&state);
    Json(json!({"status": true, "extras": extras_status(&state)})).into_response()
}

#[cfg(feature = "beta")]
mod beta_api {
    use super::*;

    /// OTP request body shared by the optional OTT providers.
    #[derive(Deserialize)]
    pub struct ProviderSendOtpBody {
        pub number: String,
    }

    #[derive(Deserialize)]
    pub struct ProviderVerifyOtpBody {
        pub number: String,
        pub otp: String,
    }

    fn playbox_otp_limiter() -> &'static crate::unlock::AttemptLimiter {
        static LIMITER: OnceLock<crate::unlock::AttemptLimiter> = OnceLock::new();
        LIMITER.get_or_init(crate::unlock::AttemptLimiter::default)
    }

    fn playbox_otp_attempt(kind: &str, addr: SocketAddr) -> Option<String> {
        let key = format!("{kind}:{}", addr.ip());
        let now = SystemTime::now();
        let limiter = playbox_otp_limiter();
        if !limiter.allowed(&key, now) {
            return None;
        }
        // Count before forwarding upstream so failed requests are limited too.
        limiter.record_failure(&key, now);
        Some(key)
    }

    /// `GET /api/playbox/status`
    pub async fn playbox_status(State(state): State<SharedState>) -> Response {
        Json(json!({
            "status": true,
            "playbox": {
                "enabled": state.playbox.enabled(),
                "connected": state.playbox.connected(),
                "activeProduct": state.active_product().as_str(),
            }
        }))
        .into_response()
    }

    /// `POST /api/playbox/login/sendOTP` — `POST communication` on the login
    /// gateway (see `playbox.rs`).
    pub async fn playbox_send_otp(
        State(state): State<SharedState>,
        ConnectInfo(addr): ConnectInfo<SocketAddr>,
        Json(body): Json<ProviderSendOtpBody>,
    ) -> Response {
        if !state.playbox.enabled() {
            return err(StatusCode::BAD_REQUEST, "playbox is not enabled");
        }
        if playbox_otp_attempt("send", addr).is_none() {
            return err(
                StatusCode::TOO_MANY_REQUESTS,
                "too many PlayboxTV OTP attempts, try again later",
            );
        }
        match state
            .playbox
            .send_otp(&state.http, &state.store, &body.number)
            .await
        {
            Ok(sent) => Json(json!({"status": sent})).into_response(),
            Err(e) => err(StatusCode::BAD_REQUEST, e.to_string()),
        }
    }

    /// `POST /api/playbox/login/verifyOTP` — rotates the context at both the
    /// credential-install boundary and after the session is fully loaded, exactly
    /// like the JioTV+ flow, so no old-account URL or cache survives a switch.
    pub async fn playbox_verify_otp(
        State(state): State<SharedState>,
        ConnectInfo(addr): ConnectInfo<SocketAddr>,
        Json(body): Json<ProviderVerifyOtpBody>,
    ) -> Response {
        if !state.playbox.enabled() {
            return err(StatusCode::BAD_REQUEST, "playbox is not enabled");
        }
        let attempt_key = match playbox_otp_attempt("verify", addr) {
            Some(key) => key,
            None => {
                return err(
                    StatusCode::TOO_MANY_REQUESTS,
                    "too many PlayboxTV OTP attempts, try again later",
                )
            }
        };
        let installed = std::sync::atomic::AtomicBool::new(false);
        let result = state
            .playbox
            .verify_otp(&state.http, &state.store, &body.number, &body.otp, || {
                installed.store(true, std::sync::atomic::Ordering::SeqCst);
                state.invalidate_context();
            })
            .await;
        if installed.load(std::sync::atomic::Ordering::SeqCst) {
            // Activate before regenerating the guide, so the programmes belong to
            // the provider that just signed in.
            if let Err(e) = state.set_active_product(crate::state::ActiveProduct::Playbox) {
                tracing::warn!("cannot save the active provider: {e}");
            }
            state.invalidate_context();
            crate::epg::trigger_regeneration(&state);
        }
        match result {
            Ok(true) => {
                playbox_otp_limiter().record_success(&attempt_key);
                Json(json!({"status": true})).into_response()
            }
            Ok(false) => err(StatusCode::BAD_REQUEST, "wrong OTP"),
            Err(e) => err(StatusCode::BAD_REQUEST, e.to_string()),
        }
    }

    /// `POST /api/playbox/logout` — clears credentials and every account cache;
    /// the device identity is kept so a later login reuses the same slot.
    pub async fn playbox_logout(State(state): State<SharedState>) -> Response {
        if state.config.disable_logout {
            return err(StatusCode::FORBIDDEN, "logout is disabled");
        }
        state.invalidate_context();
        match state.playbox.logout(&state.store).await {
            Ok(()) => {
                state.invalidate_context();
                crate::epg::trigger_regeneration(&state);
                Json(json!({"status": true})).into_response()
            }
            Err(e) => err(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()),
        }
    }

    /// `GET /api/playbox/channels` — the provider catalogue in the shared shape.
    pub async fn playbox_channels(State(state): State<SharedState>) -> Response {
        if !state.playbox.enabled() {
            return err(StatusCode::BAD_REQUEST, "playbox is not enabled");
        }
        if !state.playbox.connected() {
            return err(StatusCode::UNAUTHORIZED, "playbox is not logged in");
        }
        if !state.playbox.ensure_catalogue().await {
            return err(
                StatusCode::BAD_GATEWAY,
                "playbox: the channel catalogue could not be loaded",
            );
        }
        let channels: Vec<_> = state
            .playbox
            .channels()
            .into_iter()
            .map(|ch| json!({"id": ch.id, "name": ch.name, "logo": ch.logo_url}))
            .collect();
        Json(json!({"status": true, "channels": channels})).into_response()
    }

    /// `GET /api/playbox/play/:id` — reports the resolved source kind and whether
    /// a license is required. The upstream URL, headers and DRM token stay
    /// server-side; playback itself goes through the normal `/live/...` flow.
    pub async fn playbox_play(
        Path(id): Path<String>,
        State(state): State<SharedState>,
    ) -> Response {
        if !state.playbox.enabled() {
            return err(StatusCode::BAD_REQUEST, "playbox is not enabled");
        }
        if crate::playbox::content_id(&id).is_none() {
            return err(StatusCode::NOT_FOUND, "not a playbox channel");
        }
        if !state.channel_allowed(&id).await {
            return err(
                StatusCode::NOT_FOUND,
                format!("Channel {id} is not available for the active account"),
            );
        }
        match state.playbox.live(&id).await {
            Ok(out) => {
                let dash = !out.mpd.auto.is_empty();
                Json(json!({
                    "status": true,
                    "dash": dash,
                    "license": out.is_drm,
                }))
                .into_response()
            }
            Err(e) => err(StatusCode::BAD_GATEWAY, e.to_string()),
        }
    }

    /// `GET /api/playbox/subscription` — entitlement from the app's own
    /// `customer/{phone}/hasActivePacks` route, cached for ten minutes.
    pub async fn playbox_subscription(State(state): State<SharedState>) -> Response {
        if !state.playbox.enabled() {
            return err(StatusCode::BAD_REQUEST, "playbox is not enabled");
        }
        if !state.playbox.connected() {
            return err(StatusCode::UNAUTHORIZED, "playbox is not logged in");
        }
        match state.playbox.subscription().await {
            Some(entitled) => Json(json!({"status": true, "entitled": entitled})).into_response(),
            None => err(
                StatusCode::BAD_GATEWAY,
                "playbox: subscription state is unavailable",
            ),
        }
    }

    /// `GET /api/playbox/epg/:id` — deliberately unavailable. The app's EPG
    /// response carries `day` + a display-only `startTime` string and no stop
    /// time, so an XMLTV programme cannot be produced without inventing one.
    pub async fn playbox_epg(Path(_id): Path<String>) -> Response {
        err(
        StatusCode::NOT_IMPLEMENTED,
        "playbox EPG is unavailable: the client's weekly_epg response has no          programme end time and its startTime is display-only",
    )
    }

    /// `GET /api/vzy/status`
    pub async fn vzy_status(State(state): State<SharedState>) -> Response {
        Json(json!({
            "status": true,
            "vzy": {
                "enabled": state.vzy.enabled(),
                "connected": state.vzy.connected(),
                "activeProduct": state.active_product().as_str(),
                "tier": "anonymous-free",
                "artifact": {
                    "package": crate::vzy::PACKAGE,
                    "version": crate::vzy::VERSION_NAME,
                    "versionCode": crate::vzy::VERSION_CODE,
                    "sha256": crate::vzy::ARTIFACT_SHA256,
                }
            }
        }))
        .into_response()
    }

    /// `POST /api/vzy/logout` — drops the anonymous session and every free-tier
    /// cache; the next catalogue request starts a fresh anonymous session.
    pub async fn vzy_logout(State(state): State<SharedState>) -> Response {
        if state.config.disable_logout {
            return err(StatusCode::FORBIDDEN, "logout is disabled");
        }
        state.invalidate_context();
        match state.vzy.logout(&state.store) {
            Ok(()) => {
                state.invalidate_context();
                crate::epg::trigger_regeneration(&state);
                Json(json!({"status": true})).into_response()
            }
            Err(e) => err(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()),
        }
    }

    /// `GET /api/vzy/channels` — free-tier catalogue only.
    pub async fn vzy_channels(State(state): State<SharedState>) -> Response {
        if !state.vzy.enabled() {
            return err(StatusCode::BAD_REQUEST, "vzy is not enabled");
        }
        if !state.vzy.ensure_catalogue(&state.store).await {
            return err(
                StatusCode::BAD_GATEWAY,
                "vzy: the free-tier catalogue could not be loaded",
            );
        }
        let channels: Vec<_> = state
            .vzy
            .channels()
            .into_iter()
            .map(|ch| json!({"id": ch.id, "name": ch.name, "logo": ch.logo_url}))
            .collect();
        Json(json!({"status": true, "channels": channels})).into_response()
    }

    /// `GET /api/vzy/play/:id` — source kind only; the URL stays server-side.
    pub async fn vzy_play(Path(id): Path<String>, State(state): State<SharedState>) -> Response {
        if !state.vzy.enabled() {
            return err(StatusCode::BAD_REQUEST, "vzy is not enabled");
        }
        if crate::vzy::parse_channel_id(&id).is_none() {
            return err(StatusCode::NOT_FOUND, "not a vzy channel");
        }
        if !state.channel_allowed(&id).await {
            return err(
                StatusCode::NOT_FOUND,
                format!("Channel {id} is not available for the active account"),
            );
        }
        match state.vzy.live(&id, &state.store).await {
            Ok(out) => {
                let dash = !out.mpd.auto.is_empty();
                Json(json!({"status": true, "dash": dash, "license": false})).into_response()
            }
            Err(e) => err(StatusCode::BAD_GATEWAY, e.to_string()),
        }
    }

    /// `GET /api/vzy/epg/:id` — programme list for a free channel.
    pub async fn vzy_epg(Path(id): Path<String>, State(state): State<SharedState>) -> Response {
        if !state.vzy.enabled() {
            return err(StatusCode::BAD_REQUEST, "vzy is not enabled");
        }
        if crate::vzy::parse_channel_id(&id).is_none() {
            return err(StatusCode::NOT_FOUND, "not a vzy channel");
        }
        match state.vzy.epg_source(&state.store).await {
            Ok((_, programmes)) => {
                let rows: Vec<_> = programmes
                .into_iter()
                .filter(|p| p.channel == id)
                .map(
                    |p| json!({"start": p.start, "stop": p.stop, "title": p.title, "desc": p.desc}),
                )
                .collect();
                Json(json!({"status": true, "programmes": rows})).into_response()
            }
            Err(e) => err(StatusCode::BAD_GATEWAY, e.to_string()),
        }
    }

    /// `GET /api/airtel/status`
    pub async fn airtel_status(State(state): State<SharedState>) -> Response {
        Json(json!({
            "status": true,
            "airtel": {
                "enabled": state.airtel.enabled(),
                "connected": state.airtel.connected(),
                "tier": "live",
                "artifact": {
                    "package": crate::airtel::PACKAGE,
                    "version": crate::airtel::VERSION_NAME,
                    "versionCode": crate::airtel::VERSION_CODE,
                    "sha256": crate::airtel::ARTIFACT_SHA256,
                }
            }
        }))
        .into_response()
    }

    /// `POST /api/airtel/login/sendOTP`. Airtel only accepts an Indian mobile
    /// number, so the handler normalises `+91` before calling the app's own
    /// `generateOtp` route.
    pub async fn airtel_send_otp(
        State(state): State<SharedState>,
        ConnectInfo(addr): ConnectInfo<SocketAddr>,
        Json(body): Json<ProviderSendOtpBody>,
    ) -> Response {
        if let Some(response) = airtel_enabled(&state) {
            return response;
        }
        if playbox_otp_attempt("airtel-send", addr).is_none() {
            return err(
                StatusCode::TOO_MANY_REQUESTS,
                "too many Airtel OTP attempts, try again later",
            );
        }
        let Some(msisdn) = crate::airtel::normalize_msisdn(&body.number) else {
            return err(
                StatusCode::BAD_REQUEST,
                "enter a 10-digit Indian mobile number",
            );
        };
        let Some(client) = state.airtel.client() else {
            return err(
                StatusCode::SERVICE_UNAVAILABLE,
                "airtel client failed to initialise; check the server log",
            );
        };
        match client.send_otp(&msisdn).await {
            Ok(message) => Json(json!({"status": true, "message": message})).into_response(),
            Err(e) => err(StatusCode::BAD_REQUEST, e.to_string()),
        }
    }

    /// `POST /api/airtel/login/verifyOTP`. Airtel keeps a single device slot per
    /// number; logging in rotates the whole context so no previous account's
    /// catalogue, manifests or license URLs survive.
    pub async fn airtel_verify_otp(
        State(state): State<SharedState>,
        ConnectInfo(addr): ConnectInfo<SocketAddr>,
        Json(body): Json<ProviderVerifyOtpBody>,
    ) -> Response {
        if let Some(response) = airtel_enabled(&state) {
            return response;
        }
        let attempt_key = match playbox_otp_attempt("airtel-verify", addr) {
            Some(key) => key,
            None => {
                return err(
                    StatusCode::TOO_MANY_REQUESTS,
                    "too many Airtel OTP attempts, try again later",
                )
            }
        };
        let Some(msisdn) = crate::airtel::normalize_msisdn(&body.number) else {
            return err(
                StatusCode::BAD_REQUEST,
                "enter a 10-digit Indian mobile number",
            );
        };
        let Some(client) = state.airtel.client() else {
            return err(
                StatusCode::SERVICE_UNAVAILABLE,
                "airtel client failed to initialise; check the server log",
            );
        };
        let installed = std::sync::atomic::AtomicBool::new(false);
        let result = state
            .airtel
            .verify_otp(&client, &state.store, &msisdn, body.otp.trim(), || {
                installed.store(true, std::sync::atomic::Ordering::SeqCst);
                state.invalidate_context();
            })
            .await;
        // Rotate again once the exchange has finished and the final credentials
        // are in place. A rejected OTP never installs anything, so it neither
        // rotates here nor cuts off existing viewers.
        if installed.load(std::sync::atomic::Ordering::SeqCst) {
            // Activate before regenerating the guide, so the programmes belong to
            // the provider that just signed in.
            if let Err(e) = state.set_active_product(crate::state::ActiveProduct::Airtel) {
                tracing::warn!("cannot save the active provider: {e}");
            }
            state.invalidate_context();
            state.airtel.ensure_catalogue(&state.store).await;
            crate::epg::trigger_regeneration(&state);
        }
        match result {
            Ok(_) => {
                playbox_otp_limiter().record_success(&attempt_key);
                Json(json!({"status": true, "airtel": airtel_summary(&state)})).into_response()
            }
            Err(e) => err(StatusCode::BAD_REQUEST, e.to_string()),
        }
    }

    /// `POST /api/airtel/logout`
    pub async fn airtel_logout(State(state): State<SharedState>) -> Response {
        if state.config.disable_logout {
            return err(StatusCode::FORBIDDEN, "logout is disabled");
        }
        state.invalidate_context();
        match state.airtel.logout(&state.store).await {
            Ok(()) => {
                state.invalidate_context();
                crate::epg::trigger_regeneration(&state);
                Json(json!({"status": true})).into_response()
            }
            Err(e) => err(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()),
        }
    }

    /// `GET /api/airtel/channels`
    pub async fn airtel_channels(State(state): State<SharedState>) -> Response {
        if let Some(response) = airtel_enabled(&state) {
            return response;
        }
        if !state.airtel.connected() {
            return err(StatusCode::UNAUTHORIZED, "airtel is not logged in");
        }
        if !state.airtel.ensure_catalogue(&state.store).await {
            return err(
                StatusCode::BAD_GATEWAY,
                "airtel: the channel catalogue could not be loaded",
            );
        }
        let channels: Vec<_> = state
            .airtel
            .channels()
            .into_iter()
            .map(|ch| json!({"id": ch.id, "name": ch.name, "logo": ch.logo_url, "hd": ch.is_hd}))
            .collect();
        Json(json!({"status": true, "channels": channels})).into_response()
    }

    /// `GET /api/airtel/play/:id`
    pub async fn airtel_play(Path(id): Path<String>, State(state): State<SharedState>) -> Response {
        if let Some(response) = airtel_enabled(&state) {
            return response;
        }
        if crate::airtel::parse_channel_id(&id).is_none() {
            return err(StatusCode::NOT_FOUND, "not an airtel channel");
        }
        if !state.channel_allowed(&id).await {
            return err(
                StatusCode::NOT_FOUND,
                format!("Channel {id} is not available for the active account"),
            );
        }
        match state.airtel.live(&id, &state.store).await {
            Ok(out) => {
                let dash = !out.mpd.auto.is_empty();
                Json(json!({"status": true, "dash": dash, "license": out.is_drm})).into_response()
            }
            Err(e) => err(StatusCode::BAD_GATEWAY, e.to_string()),
        }
    }

    /// `GET /api/airtel/epg/:id` — today's programmes for one channel.
    pub async fn airtel_epg(Path(id): Path<String>, State(state): State<SharedState>) -> Response {
        if let Some(response) = airtel_enabled(&state) {
            return response;
        }
        if crate::airtel::parse_channel_id(&id).is_none() {
            return err(StatusCode::NOT_FOUND, "not an airtel channel");
        }
        match state.airtel.web_epg(&state.store, &id, 0).await {
            Ok(programmes) => {
                let rows: Vec<_> = programmes
                    .into_iter()
                    .map(|p| {
                        json!({
                            "start": crate::epg::format_xmltv_time(p.start_millis()),
                            "stop": crate::epg::format_xmltv_time(p.end_millis()),
                            "title": p.title,
                            "desc": p.subtitle,
                        })
                    })
                    .collect();
                Json(json!({"status": true, "programmes": rows})).into_response()
            }
            Err(e) => err(StatusCode::BAD_GATEWAY, e.to_string()),
        }
    }

    fn airtel_enabled(state: &AppState) -> Option<Response> {
        if state.airtel.enabled() {
            None
        } else {
            Some(err(StatusCode::BAD_REQUEST, "airtel is not enabled"))
        }
    }

    fn airtel_summary(state: &AppState) -> serde_json::Value {
        json!({
            "enabled": state.airtel.enabled(),
            "connected": state.airtel.connected(),
        })
    }

    /// Tata Play Smart beta status. The provider is deliberately excluded from
    /// shared catalogue selection and the /live pipeline.
    pub async fn tataplay_status(State(state): State<SharedState>) -> Response {
        Json(json!({
            "status": true,
            "tataplay": crate::tataplay::status(
                state.config.tataplay,
                crate::tataplay::Credentials::load(&state.store).is_some(),
            )
        }))
        .into_response()
    }

    #[derive(Deserialize)]
    pub struct TataplaySendOtpBody {
        pub number: String,
        #[serde(default)]
        pub sid: Option<String>,
    }

    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    pub struct TataplayVerifyOtpBody {
        pub otp: String,
        pub ref_id: String,
        pub ref_id_mode: bool,
    }

    #[derive(Deserialize)]
    pub struct TataplayCatalogueQuery {
        #[serde(default)]
        pub limit: Option<u32>,
        #[serde(default)]
        pub offset: Option<u32>,
    }

    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    pub struct TataplayEntitlementQuery {
        #[serde(default)]
        pub force_refresh: Option<bool>,
    }

    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    pub struct TataplayPlayQuery {
        #[serde(default)]
        pub content_type: Option<String>,
    }

    fn tataplay_enabled(state: &AppState) -> Option<Response> {
        if state.tataplay.enabled() {
            None
        } else {
            Some(err(StatusCode::BAD_REQUEST, "tataplay is not enabled"))
        }
    }

    fn tataplay_connected(state: &AppState) -> Option<Response> {
        if let Some(response) = tataplay_enabled(state) {
            return Some(response);
        }
        if state.tataplay.connected() {
            None
        } else {
            Some(err(StatusCode::UNAUTHORIZED, "tataplay is not logged in"))
        }
    }

    fn tataplay_otp_limiter() -> &'static crate::unlock::AttemptLimiter {
        static LIMITER: OnceLock<crate::unlock::AttemptLimiter> = OnceLock::new();
        LIMITER.get_or_init(crate::unlock::AttemptLimiter::default)
    }

    fn tataplay_otp_attempt(kind: &str, addr: SocketAddr) -> Option<String> {
        let key = format!("{kind}:{}", addr.ip());
        let now = SystemTime::now();
        let limiter = tataplay_otp_limiter();
        if !limiter.allowed(&key, now) {
            return None;
        }
        // Count before forwarding upstream so failed requests are limited too.
        limiter.record_failure(&key, now);
        Some(key)
    }

    pub async fn tataplay_send_otp(
        State(state): State<SharedState>,
        ConnectInfo(addr): ConnectInfo<SocketAddr>,
        Json(body): Json<TataplaySendOtpBody>,
    ) -> Response {
        if let Some(response) = tataplay_enabled(&state) {
            return response;
        }
        if tataplay_otp_attempt("send", addr).is_none() {
            return err(
                StatusCode::TOO_MANY_REQUESTS,
                "too many Tata Play OTP attempts, try again later",
            );
        }
        match state
            .tataplay
            .send_otp(
                &state.http,
                &state.store,
                &body.number,
                body.sid.as_deref().unwrap_or(""),
            )
            .await
        {
            Ok(refs) => Json(json!({"status": true, "accounts": refs})).into_response(),
            Err(e) => err(StatusCode::BAD_REQUEST, e.to_string()),
        }
    }

    pub async fn tataplay_verify_otp(
        State(state): State<SharedState>,
        ConnectInfo(addr): ConnectInfo<SocketAddr>,
        Json(body): Json<TataplayVerifyOtpBody>,
    ) -> Response {
        if let Some(response) = tataplay_enabled(&state) {
            return response;
        }
        let attempt_key = match tataplay_otp_attempt("verify", addr) {
            Some(key) => key,
            None => {
                return err(
                    StatusCode::TOO_MANY_REQUESTS,
                    "too many Tata Play OTP attempts, try again later",
                )
            }
        };
        let installed = std::sync::atomic::AtomicBool::new(false);
        let result = state
            .tataplay
            .verify_otp(
                &state.http,
                &state.store,
                &body.otp,
                &body.ref_id,
                body.ref_id_mode,
                || {
                    installed.store(true, std::sync::atomic::Ordering::SeqCst);
                    state.invalidate_context();
                },
            )
            .await;
        if installed.load(std::sync::atomic::Ordering::SeqCst) {
            // Activate before regenerating the guide, so the programmes belong to
            // the provider that just signed in.
            if let Err(e) = state.set_active_product(crate::state::ActiveProduct::TataPlay) {
                tracing::warn!("cannot save the active provider: {e}");
            }
            state.invalidate_context();
            crate::epg::trigger_regeneration(&state);
        }
        match result {
            Ok(true) => {
                tataplay_otp_limiter().record_success(&attempt_key);
                Json(json!({"status": true, "connected": true})).into_response()
            }
            Ok(false) => err(StatusCode::BAD_REQUEST, "wrong OTP"),
            Err(e) => err(StatusCode::BAD_REQUEST, e.to_string()),
        }
    }

    pub async fn tataplay_refresh(State(state): State<SharedState>) -> Response {
        if let Some(response) = tataplay_connected(&state) {
            return response;
        }
        match state.tataplay.refresh(&state.store).await {
            Ok(()) => {
                state.invalidate_context();
                Json(json!({"status": true})).into_response()
            }
            Err(e) => err(StatusCode::BAD_GATEWAY, e.to_string()),
        }
    }

    pub async fn tataplay_logout(State(state): State<SharedState>) -> Response {
        if state.config.disable_logout {
            return err(StatusCode::FORBIDDEN, "logout is disabled");
        }
        if let Some(response) = tataplay_enabled(&state) {
            return response;
        }
        state.invalidate_context();
        match state.tataplay.logout(&state.store).await {
            Ok(()) => {
                state.invalidate_context();
                crate::epg::trigger_regeneration(&state);
                Json(json!({"status": true})).into_response()
            }
            Err(e) => err(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()),
        }
    }

    /// `GET /api/tataplay/channels` — the provider catalogue in the shared shape.
    pub async fn tataplay_channels(State(state): State<SharedState>) -> Response {
        if let Some(response) = tataplay_connected(&state) {
            return response;
        }
        if !state.tataplay.ensure_catalogue().await {
            return err(
                StatusCode::BAD_GATEWAY,
                "tataplay: the channel catalogue could not be loaded",
            );
        }
        let channels: Vec<_> = state
            .tataplay
            .channels()
            .into_iter()
            .map(|ch| json!({"id": ch.id, "name": ch.name, "logo": ch.logo_url}))
            .collect();
        Json(json!({"status": true, "channels": channels})).into_response()
    }

    pub async fn tataplay_catalogue_seed(
        State(state): State<SharedState>,
        Query(query): Query<TataplayCatalogueQuery>,
    ) -> Response {
        if let Some(response) = tataplay_enabled(&state) {
            return response;
        }
        let client = match crate::tataplay::Client::from_store(state.http.clone(), &state.store) {
            Ok(client) => client,
            Err(e) => return err(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()),
        };
        match client
            .catalogue_seed(query.limit.unwrap_or(100), query.offset.unwrap_or(0))
            .await
        {
            Ok(seed) => Json(json!({"status": true, "seed": seed})).into_response(),
            Err(e) => err(StatusCode::BAD_GATEWAY, e.to_string()),
        }
    }

    pub async fn tataplay_epg(
        State(state): State<SharedState>,
        Query(query): Query<crate::tataplay::GuideQuery>,
    ) -> Response {
        if let Some(response) = tataplay_enabled(&state) {
            return response;
        }
        let client = match crate::tataplay::Client::from_store(state.http.clone(), &state.store) {
            Ok(client) => client,
            Err(e) => return err(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()),
        };
        match client.guide(&query).await {
            Ok(guide) => Json(json!({"status": true, "guide": guide})).into_response(),
            Err(e) => err(StatusCode::BAD_GATEWAY, e.to_string()),
        }
    }

    pub async fn tataplay_entitlement(
        State(state): State<SharedState>,
        Query(query): Query<TataplayEntitlementQuery>,
    ) -> Response {
        if let Some(response) = tataplay_connected(&state) {
            return response;
        }
        let client = match crate::tataplay::Client::from_store(state.http.clone(), &state.store) {
            Ok(client) => client,
            Err(e) => return err(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()),
        };
        match client.entitlement(query.force_refresh).await {
            Ok(entitlement) => {
                Json(json!({"status": true, "entitlement": entitlement})).into_response()
            }
            Err(e) => err(StatusCode::BAD_GATEWAY, e.to_string()),
        }
    }

    pub async fn tataplay_play(
        Path(id): Path<String>,
        State(state): State<SharedState>,
        Query(query): Query<TataplayPlayQuery>,
    ) -> Response {
        if let Some(response) = tataplay_connected(&state) {
            return response;
        }
        let client = match crate::tataplay::Client::from_store(state.http.clone(), &state.store) {
            Ok(client) => client,
            Err(e) => return err(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()),
        };
        match client
            .access_control(&id, query.content_type.as_deref().unwrap_or("LIVE"))
            .await
        {
            Ok(access) => Json(json!({"status": true, "access": access})).into_response(),
            Err(e) => err(StatusCode::BAD_GATEWAY, e.to_string()),
        }
    }
}

#[cfg(feature = "beta")]
pub use beta_api::*;

/// `GET /api/live/play/:id?q=` — resolves a live channel to what the
/// in-app player needs, the same shape `/api/ott/play/:id` gives plus an
/// optional HLS alternative, so `Watch.svelte` can use
/// the same Shaka/hls.js logic instead of the old Go-template `/mpd/:id`
/// iframe. DASH remains the preferred source, matching the TV+ app. When the
/// provider also returned HLS, expose that exact source so the UI can retry it
/// after a DASH player failure. DASH-only channels therefore never fall into a
/// fabricated `/live/...m3u8` request.
pub async fn live_play(
    Path(id): Path<String>,
    Query(q): Query<HashMap<String, String>>,
    State(state): State<SharedState>,
) -> Response {
    let quality = q.get("q").cloned().unwrap_or_else(|| "auto".to_string());

    if !state.channel_allowed(&id).await {
        return err(
            StatusCode::NOT_FOUND,
            format!("Channel {id} is not available for the active account"),
        );
    }

    if let Some(ch) = state.custom_channels.get(&id) {
        return Json(json!({"dash": false, "url": ch.url, "license": null})).into_response();
    }

    // The response URLs are encrypted under the current context epoch, so the
    // data they carry must belong to that epoch from lookup until the last URL
    // is generated. If an account switch lands in between, resolve again.
    for _ in 0..2 {
        let (live, epoch) = match crate::dash::get_live_cached(&state, &id).await {
            Ok(l) => l,
            Err(e) => return err(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()),
        };
        let response = live_play_response_from_live(&state, &live, &id, &quality);
        if state.secure.current_epoch() == epoch {
            state.observe_playback(&id, &live);
            return response;
        }
    }
    err(
        StatusCode::SERVICE_UNAVAILABLE,
        "The active account changed while resolving the stream; retry",
    )
}

fn live_play_response_from_live(
    state: &AppState,
    live: &crate::television::LiveUrlOutput,
    id: &str,
    quality: &str,
) -> Response {
    let hls_quality = crate::stream::hls_quality_for_channel(id, quality);
    let live_url = crate::television::select_best_live_hls_url(live, hls_quality);
    let hls = if live_url.is_empty() {
        serde_json::Value::Null
    } else {
        let abs = crate::stream::to_absolute_stream_url(
            &live_url,
            crate::stream::absolute_base_from_live(live).as_deref(),
        );
        let encrypted = crate::stream::encrypt_root_render_auth(state, &abs, id);
        // Carry a forced quality so a 404 recovery retries it before `auto`.
        let q = if hls_quality == "auto" {
            String::new()
        } else {
            format!("&q={hls_quality}")
        };
        serde_json::Value::String(format!(
            "/render.m3u8?auth={encrypted}&channel_key_id={id}{q}"
        ))
    };

    if let Ok(out) = crate::dash::build_drm_mpd_output(state, live, id, quality) {
        if !out.play_url.is_empty() {
            let license = if out.license_url.is_empty() {
                serde_json::Value::Null
            } else {
                serde_json::Value::String(out.license_url)
            };
            return Json(json!({
                "dash": true,
                "url": out.play_url,
                "license": license,
                "hls": hls
            }))
            .into_response();
        }
    }

    if live_url.is_empty() {
        return err(
            StatusCode::NOT_FOUND,
            format!("No stream found for channel id: {id}"),
        );
    }
    let url = hls.as_str().unwrap_or_default();
    Json(json!({"dash": false, "url": url, "license": null, "hls": null})).into_response()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{access::Access, secureurl::SecureUrl, store::Store, television::Television};
    use http_body_util::BodyExt;

    use crate::config::Config;

    #[cfg(feature = "beta")]
    fn test_connect_info(last_octet: u8) -> ConnectInfo<SocketAddr> {
        ConnectInfo(SocketAddr::from(([127, 0, 0, last_octet], 5000)))
    }

    fn state() -> Arc<AppState> {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        std::mem::forget(dir);
        let extras = Arc::new(crate::extras_state::ExtrasState::new(false, None));
        state_with(store, extras)
    }

    fn state_with(
        store: Arc<Store>,
        extras: Arc<crate::extras_state::ExtrasState>,
    ) -> Arc<AppState> {
        state_with_fastway(
            store,
            extras,
            Arc::new(crate::fastway_state::FastwayState::new(false)),
        )
    }

    fn state_with_fastway(
        store: Arc<Store>,
        extras: Arc<crate::extras_state::ExtrasState>,
        fastway: Arc<crate::fastway_state::FastwayState>,
    ) -> Arc<AppState> {
        Arc::new(AppState {
            config: Config::default(),
            path_prefix: String::new(),
            access: Arc::new(Access::new(store.clone())),
            store,
            tv: Arc::new(Television::new(reqwest::Client::new())),
            secure: Arc::new(SecureUrl::new(false)),
            http: reqwest::Client::new(),
            drm_channels: Default::default(),
            custom_channels: Arc::new(crate::custom_channels::CustomChannels::new()),
            render_caches: Default::default(),
            dash_state: Default::default(),
            epg_state: Default::default(),
            extras,
            fastway,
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
        })
    }

    /// Extras state with a mock auth service. `exchange_ok` decides whether the
    /// token exchange after a verified OTP succeeds; `verify_status` is the
    /// status of the OTP verification itself.
    async fn extras_state_with_mock_auth(
        verify_status: u16,
        exchange_status: u16,
        _exchange_delay_ms: u64,
    ) -> (Arc<AppState>, wiremock::MockServer, wiremock::MockServer) {
        use wiremock::matchers::{method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let auth = MockServer::start().await;
        let user_service = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/apis/v3.2/stbotplogin/sendotp"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "code": 0, "message": "ok", "identifier": "redacted-identifier", "fttxIds": []
            })))
            .mount(&auth)
            .await;
        Mock::given(method("POST"))
            .and(path("/apis/v3.2/stbotplogin/verifyotp"))
            .respond_with(if verify_status == 200 {
                ResponseTemplate::new(200).set_body_json(serde_json::json!({
                    "ssoToken": "redacted-sso",
                    "sessionAttributes": {"user": {"subscriberId": "redacted-sub", "unique": "redacted-uniq"}}
                }))
            } else {
                ResponseTemplate::new(verify_status)
            })
            .mount(&auth)
            .await;
        Mock::given(method("POST"))
            .and(path("/loginotp/exchangetoken"))
            .respond_with(
                if exchange_status == 200 {
                    ResponseTemplate::new(200).set_body_json(serde_json::json!({
                        "authToken": "redacted-at", "refreshToken": "redacted-rt", "userId": "redacted-uid"
                    }))
                } else {
                    ResponseTemplate::new(exchange_status)
                },
            )
            .mount(&user_service)
            .await;

        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        std::mem::forget(dir);
        let extras = Arc::new(crate::extras_state::ExtrasState::new(true, None));
        extras.init(&reqwest::Client::new(), &store);
        extras.set_endpoints_for_test(crate::extras::Endpoints {
            auth: auth.uri(),
            user_service: user_service.uri(),
            ..Default::default()
        });
        let s = state_with(store, extras);
        s.extras.send_otp("9876543210", None).await.unwrap();
        (s, auth, user_service)
    }

    async fn verify(s: &Arc<AppState>) -> Response {
        extras_verify_otp(
            State(s.clone()),
            Json(ExtrasVerifyOtpBody {
                number: "9876543210".into(),
                otp: "123456".into(),
            }),
        )
        .await
    }

    #[tokio::test]
    async fn provider_activation_keeps_exactly_one_catalogue_active() {
        let s = state();
        let resp = providers_activate(
            State(s.clone()),
            Json(ActivateProviderBody {
                provider: "jiotv".into(),
            }),
        )
        .await;
        let body = response_json(resp).await;
        assert_eq!(body["status"], true);
        assert_eq!(body["provider"], "jiotv");
        assert_eq!(body["activeProduct"], "tv");
        assert_eq!(s.preferred_product(), Some(crate::state::ActiveProduct::Tv));
    }

    #[tokio::test]
    async fn provider_activation_rejects_disabled_and_unknown_providers() {
        let s = state();
        for provider in ["fastway", "playbox", "vzy", "tataplay", "unknown"] {
            let resp = providers_activate(
                State(s.clone()),
                Json(ActivateProviderBody {
                    provider: provider.into(),
                }),
            )
            .await;
            assert_eq!(resp.status(), StatusCode::BAD_REQUEST, "{provider}");
        }
        assert_eq!(s.preferred_product(), None);
    }

    #[tokio::test]
    async fn selecting_a_disconnected_provider_persists_but_does_not_take_over() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        std::mem::forget(dir);
        let s = state_with_fastway(
            store.clone(),
            Arc::new(crate::extras_state::ExtrasState::new(false, None)),
            {
                let fastway = Arc::new(crate::fastway_state::FastwayState::new(true));
                fastway.init(&reqwest::Client::new(), &store);
                fastway
            },
        );
        let before = s.secure.current_epoch();
        let resp = providers_activate(
            State(s.clone()),
            Json(ActivateProviderBody {
                provider: "fastway".into(),
            }),
        )
        .await;
        let body = response_json(resp).await;
        assert_eq!(body["activeProduct"], "tv");
        assert_eq!(
            s.preferred_product(),
            Some(crate::state::ActiveProduct::Fastway)
        );
        // The effective provider did not change, so existing playback URLs and
        // the EPG cache must stay valid.
        assert_eq!(s.secure.current_epoch(), before);
    }

    #[tokio::test]
    async fn verified_otp_with_failed_exchange_does_not_publish_a_partial_login() {
        let (s, _auth, _user) = extras_state_with_mock_auth(200, 500, 0).await;
        let before = s.secure.current_epoch();
        let previous = s.extras.credentials_marker();
        let previous_saved = s.store.get_opt(crate::extras::STORE_KEY_CREDENTIALS);
        let resp = verify(&s).await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
        let json = response_json(resp).await;
        assert!(json["message"]
            .as_str()
            .unwrap()
            .contains("accepted the code"));
        assert_eq!(s.secure.current_epoch(), before);
        assert_eq!(s.extras.credentials_marker(), previous);
        assert_eq!(
            s.store.get_opt(crate::extras::STORE_KEY_CREDENTIALS),
            previous_saved
        );
    }

    #[tokio::test]
    async fn slow_otp_exchange_does_not_hold_provider_writer_lock() {
        // The OTP/token exchange is slow, but its network work must not monopolize provider
        // transitions. Credentials and context change only when the candidate can be committed.
        let (s, _auth, _user) = extras_state_with_mock_auth(200, 200, 600).await;
        let gate = std::sync::Arc::new(crate::extras::ExchangeGate::new());
        s.extras.set_exchange_gate_for_test(Some(gate.clone()));
        let before = s.secure.current_epoch();
        let task = tokio::spawn({
            let s = s.clone();
            async move { verify(&s).await }
        });
        gate.wait_entered().await;
        assert!(
            !task.is_finished(),
            "the exchange should still be in flight"
        );
        assert_eq!(
            s.secure.current_epoch(),
            before,
            "uncommitted credentials rotated context"
        );
        let writer = tokio::time::timeout(
            std::time::Duration::from_millis(100),
            crate::provider_lock::acquire(),
        )
        .await
        .expect("slow OTP blocked an unrelated provider transition");
        drop(writer);
        gate.release();
        let resp = task.await.unwrap();
        assert_eq!(response_json(resp).await["status"], true);
        assert!(s.secure.current_epoch() > before);
    }

    #[tokio::test]
    async fn concurrent_otp_verification_is_bounded() {
        let (s, _auth, _user) = extras_state_with_mock_auth(200, 200, 500).await;
        let gate = std::sync::Arc::new(crate::extras::ExchangeGate::new());
        s.extras.set_exchange_gate_for_test(Some(gate.clone()));
        let task = tokio::spawn({
            let s = s.clone();
            async move { verify(&s).await }
        });
        gate.wait_entered().await;
        let competing = verify(&s).await;
        assert_eq!(competing.status(), StatusCode::BAD_REQUEST);
        gate.release();
        let first = task.await.unwrap();
        assert_eq!(response_json(first).await["status"], true);
    }

    #[tokio::test]
    async fn stale_otp_result_cannot_overwrite_a_newer_imported_login() {
        let (s, _auth, _user) = extras_state_with_mock_auth(200, 200, 600).await;
        let gate = std::sync::Arc::new(crate::extras::ExchangeGate::new());
        s.extras.set_exchange_gate_for_test(Some(gate.clone()));
        let task = tokio::spawn({
            let s = s.clone();
            async move { verify(&s).await }
        });
        gate.wait_entered().await;
        let newer = crate::extras::Credentials {
            number: "1234567890".into(),
            sso_token: "newer-import-session".into(),
            auth_token: "newer-import-auth".into(),
            ..Default::default()
        };
        let _provider_guard = crate::provider_lock::acquire().await;
        newer.save(&s.store).unwrap();
        s.extras.init(&s.http, &s.store);
        drop(_provider_guard);
        gate.release();
        let response = task.await.unwrap();
        assert_eq!(response.status(), StatusCode::BAD_REQUEST);
        assert_eq!(s.extras.credentials_marker().unwrap().0, newer.number);
        assert_eq!(
            crate::extras::Credentials::load_read_only(&s.store).unwrap(),
            newer
        );
    }

    #[tokio::test]
    async fn stale_otp_result_cannot_resurrect_a_logged_out_session() {
        let (s, _auth, _user) = extras_state_with_mock_auth(200, 200, 600).await;
        let gate = std::sync::Arc::new(crate::extras::ExchangeGate::new());
        s.extras.set_exchange_gate_for_test(Some(gate.clone()));
        let task = tokio::spawn({
            let s = s.clone();
            async move { verify(&s).await }
        });
        gate.wait_entered().await;
        let logout = extras_logout(State(s.clone())).await;
        assert_eq!(response_json(logout).await["status"], true);
        gate.release();
        let response = task.await.unwrap();
        assert_eq!(response.status(), StatusCode::BAD_REQUEST);
        assert!(!s.extras.connected());
        assert!(crate::extras::Credentials::load_read_only(&s.store).is_none());
    }

    #[tokio::test]
    async fn otp_result_survives_same_account_token_renewal() {
        let (s, _auth, _user) = extras_state_with_mock_auth(200, 200, 0).await;
        s.extras.prime_for_test(
            crate::extras::Credentials {
                number: "9876543210".into(),
                sso_token: "redacted-sso".into(),
                subscriber_id: "redacted-sub".into(),
                unique: "redacted-uniq".into(),
                auth_token: "old-auth".into(),
                refresh_token: "old-refresh".into(),
                ..Default::default()
            },
            Vec::new(),
            None,
        );
        let gate = std::sync::Arc::new(crate::extras::ExchangeGate::new());
        s.extras.set_exchange_gate_for_test(Some(gate.clone()));
        let task = tokio::spawn({
            let s = s.clone();
            async move { verify(&s).await }
        });
        gate.wait_entered().await;
        s.extras.prime_for_test(
            crate::extras::Credentials {
                number: "9876543210".into(),
                sso_token: "redacted-sso".into(),
                subscriber_id: "redacted-sub".into(),
                unique: "redacted-uniq".into(),
                auth_token: "renewed-auth".into(),
                refresh_token: "renewed-refresh".into(),
                ..Default::default()
            },
            Vec::new(),
            None,
        );
        gate.release();
        let response = task.await.unwrap();
        assert_eq!(response_json(response).await["status"], true);
        assert!(s.extras.connected());
    }

    #[tokio::test]
    async fn reverifying_the_same_account_still_finishes_the_cleanup() {
        // The final credentials equal the ones already installed, so only the
        // install hook tells the handler the context was rotated and the
        // post-exchange cleanup is still owed.
        let (s, _auth, _user) = extras_state_with_mock_auth(200, 200, 0).await;
        s.extras.prime_for_test(
            crate::extras::Credentials {
                number: "9876543210".into(),
                sso_token: "redacted-sso".into(),
                auth_token: "redacted-at".into(),
                ..Default::default()
            },
            Vec::new(),
            None,
        );
        let before = s.secure.current_epoch();
        let resp = verify(&s).await;
        assert_eq!(response_json(resp).await["status"], true);
        assert_eq!(
            s.secure.current_epoch(),
            before + 2,
            "install and post-exchange rotations were not both performed"
        );
    }

    #[tokio::test]
    async fn rejected_otp_leaves_the_context_alone() {
        let (s, _auth, _user) = extras_state_with_mock_auth(401, 200, 0).await;
        let before = s.secure.current_epoch();
        let resp = verify(&s).await;
        assert_eq!(response_json(resp).await["status"], false);
        assert_eq!(s.secure.current_epoch(), before);
    }

    #[tokio::test]
    async fn otp_transport_failure_is_not_reported_as_a_rejected_code() {
        let (s, _auth, _user) = extras_state_with_mock_auth(503, 200, 0).await;
        let before = s.secure.current_epoch();
        let response = verify(&s).await;
        let body = response_json(response).await;
        assert!(body.get("status").is_none());
        let message = body["message"].as_str().unwrap();
        assert!(message.contains("could not verify"));
        assert!(!message.contains("Invalid OTP"));
        assert_eq!(s.secure.current_epoch(), before);
    }

    #[tokio::test]
    async fn successful_otp_rotates_the_context() {
        let (s, _auth, _user) = extras_state_with_mock_auth(200, 200, 0).await;
        let before = s.secure.current_epoch();
        let resp = verify(&s).await;
        assert_eq!(response_json(resp).await["status"], true);
        assert!(s.secure.current_epoch() > before);
        assert!(s.extras.connected());
    }

    #[tokio::test]
    async fn failed_extras_otp_does_not_rotate_the_context() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        let extras = Arc::new(crate::extras_state::ExtrasState::new(true, None));
        extras.init(&reqwest::Client::new(), &store);
        let s = state_with(store, extras);
        assert!(s.extras.enabled());
        let before = s.secure.current_epoch();

        // No OTP was sent first, so verification fails without changing the
        // active account; existing viewers' URLs must keep working.
        let resp = extras_verify_otp(
            State(s.clone()),
            Json(ExtrasVerifyOtpBody {
                number: "9876543210".into(),
                otp: "123456".into(),
            }),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
        assert_eq!(s.secure.current_epoch(), before);
    }

    /// Fastway state with a mock login endpoint. The state is enabled but not
    /// connected until a login succeeds.
    async fn fastway_state_with_mock_login(
        login_body: serde_json::Value,
    ) -> (Arc<AppState>, wiremock::MockServer) {
        use wiremock::matchers::{method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/apiv2/credentials/loginMini"))
            .respond_with(ResponseTemplate::new(200).set_body_json(login_body))
            .mount(&server)
            .await;

        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        std::mem::forget(dir);
        let http = reqwest::Client::new();
        let fastway = Arc::new(crate::fastway_state::FastwayState::new(true));
        fastway.init(&http, &store);
        fastway.set_endpoints_for_test(crate::fastway::Endpoints {
            api: server.uri(),
            license: "http://license.test/ri/licenseManager.do".to_string(),
        });
        let s = state_with_fastway(
            store,
            Arc::new(crate::extras_state::ExtrasState::new(false, None)),
            fastway,
        );
        (s, server)
    }

    fn fastway_login_body() -> FastwayLoginBody {
        FastwayLoginBody {
            username: "test-user".into(),
            password: "test-password".into(),
        }
    }

    #[tokio::test]
    async fn fastway_login_connects_and_rotates_the_context() {
        let (s, _server) = fastway_state_with_mock_login(json!({
            "status_code": 200,
            "error_code": 0,
            "error_description": "",
            "extra_data": "",
            "response_object": [{"access_token": "test-token"}]
        }))
        .await;
        let before = s.secure.current_epoch();
        let resp = fastway_login(State(s.clone()), Json(fastway_login_body())).await;
        assert_eq!(resp.status(), StatusCode::OK);
        let body = response_json(resp).await;
        assert_eq!(body["fastway"]["enabled"], true);
        assert_eq!(body["fastway"]["connected"], true);
        assert!(s.fastway.connected());
        assert!(s.secure.current_epoch() > before);
    }

    #[tokio::test]
    async fn fastway_login_rejects_bad_credentials_without_rotating_the_context() {
        let (s, _server) = fastway_state_with_mock_login(json!({
            "status_code": 704,
            "error_code": 0,
            "error_description": "WRONG_PASSWORD",
            "extra_data": "Username and password do not match",
            "response_object": []
        }))
        .await;
        let before = s.secure.current_epoch();
        let resp = fastway_login(State(s.clone()), Json(fastway_login_body())).await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
        assert!(!s.fastway.connected());
        assert_eq!(s.secure.current_epoch(), before);
    }

    #[tokio::test]
    async fn fastway_login_is_rejected_when_the_provider_is_disabled() {
        let s = state();
        let resp = fastway_login(State(s.clone()), Json(fastway_login_body())).await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
        assert!(!s.fastway.connected());
    }

    #[tokio::test]
    async fn fastway_status_reports_enabled_and_connected() {
        let s = state();
        let body = response_json(fastway_status_get(State(s)).await).await;
        assert_eq!(body["fastway"]["enabled"], false);
        assert_eq!(body["fastway"]["connected"], false);
    }

    #[test]
    fn channel_serializes_subscription_requirement_for_the_ui() {
        let channel = ApiChannel {
            id: "1".into(),
            name: "Example".into(),
            logo: String::new(),
            category: String::new(),
            language: String::new(),
            hd: false,
            extras: false,
            fastway: false,
            playbox: false,
            vzy: false,
            catchup: false,
            requires_subscription: true,
            playable: true,
        };
        let json = serde_json::to_value(channel).unwrap();
        assert_eq!(json["requiresSubscription"], true);
        assert!(json.get("requires_subscription").is_none());
    }

    #[tokio::test]
    async fn setup_requires_key_prefix_when_auth_enabled() {
        let s = state();
        let resp = auth_setup(
            State(s.clone()),
            None,
            None,
            Json(PasswordBody {
                password: "longenough".into(),
            }),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn setup_succeeds_with_key_prefix_extension() {
        let s = state();
        let prefix = Some(axum::Extension(KeyPrefix("/k/abc/".to_string())));
        let resp = auth_setup(
            State(s.clone()),
            prefix,
            None,
            Json(PasswordBody {
                password: "longenough".into(),
            }),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        assert!(s.access.has_password());
        let cookie = resp.headers()[header::SET_COOKIE].to_str().unwrap();
        assert!(
            !cookie.contains("Secure"),
            "plain-HTTP setup keeps a non-Secure cookie"
        );
    }

    #[tokio::test]
    async fn setup_over_tls_issues_a_secure_session_cookie() {
        let s = state();
        let prefix = Some(axum::Extension(KeyPrefix("/k/abc/".to_string())));
        let https = Some(axum::Extension(crate::tls::Https));
        let resp = auth_setup(
            State(s.clone()),
            prefix,
            https,
            Json(PasswordBody {
                password: "longenough".into(),
            }),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        let cookie = resp.headers()[header::SET_COOKIE].to_str().unwrap();
        assert!(cookie.ends_with("; Secure"), "{cookie}");
    }

    #[tokio::test]
    async fn status_does_not_claim_unknown_entitlements_were_applied() {
        let response = status(State(state())).await;
        let body = response.into_body().collect().await.unwrap().to_bytes();
        let json: serde_json::Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(json["catalogue"]["tvLinearEntitlement"], "unknown");
        assert_eq!(json["catalogue"]["extrasEntitlementStatus"], "unknown");
        assert_eq!(json["catalogue"]["extrasEntitlementsAvailable"], false);
        assert_eq!(json["catalogue"]["extrasEntitlementsApplied"], false);
    }

    #[tokio::test]
    async fn status_reports_the_listen_ports_once_serve_has_chosen_them() {
        let s = state();
        let json = response_json(status(State(s.clone())).await).await;
        assert!(json["httpPort"].is_null());
        assert!(json["tlsPort"].is_null());

        s.listen
            .set(crate::state::ListenPorts {
                http: 5001,
                tls: Some(5443),
            })
            .unwrap();
        let json = response_json(status(State(s)).await).await;
        assert_eq!(json["httpPort"], 5001);
        assert_eq!(json["tlsPort"], 5443);
    }

    #[tokio::test]
    async fn channels_marks_premium_business_type_as_subscription_required() {
        let s = state();
        s.tv.set_channels_for_test(vec![
            crate::television::Channel {
                id: "154".into(),
                name: "Premium".into(),
                business_type: "premium".into(),
                ..Default::default()
            },
            crate::television::Channel {
                id: "1148".into(),
                name: "Free".into(),
                business_type: "free".into(),
                ..Default::default()
            },
        ]);

        let response = channels(State(s), Query(Default::default())).await;
        let body = response.into_body().collect().await.unwrap().to_bytes();
        let json: serde_json::Value = serde_json::from_slice(&body).unwrap();
        let channels = json["channels"].as_array().unwrap();

        let premium = channels.iter().find(|row| row["id"] == "154").unwrap();
        let free = channels.iter().find(|row| row["id"] == "1148").unwrap();
        assert_eq!(premium["requiresSubscription"], true);
        assert_eq!(free["requiresSubscription"], false);
    }

    async fn response_json(response: Response) -> serde_json::Value {
        let body = response.into_body().collect().await.unwrap().to_bytes();
        serde_json::from_slice(&body).unwrap()
    }

    #[tokio::test]
    async fn live_play_response_keeps_mpd_only_source_on_dash() {
        let s = state();
        let live = crate::television::LiveUrlOutput {
            mpd: crate::television::Mpd {
                auto: "https://media.example/live/manifest.mpd".into(),
                key: "https://license.example/widevine".into(),
                ..Default::default()
            },
            is_drm: true,
            ..Default::default()
        };

        let json = response_json(live_play_response_from_live(&s, &live, "ex_mpd", "auto")).await;
        assert_eq!(json["dash"], true);
        assert!(json["url"].as_str().unwrap().starts_with("/render.mpd?"));
        assert!(json["license"].as_str().unwrap().starts_with("/drm?"));
        assert!(json["hls"].is_null());
    }

    #[tokio::test]
    async fn live_play_response_exposes_provider_hls_as_dash_alternative() {
        let s = state();
        let live = crate::television::LiveUrlOutput {
            bitrates: crate::television::Bitrates {
                auto: "https://media.example/live/master.m3u8".into(),
                ..Default::default()
            },
            mpd: crate::television::Mpd {
                auto: "https://media.example/live/manifest.mpd".into(),
                key: "https://license.example/widevine".into(),
                ..Default::default()
            },
            is_drm: true,
            ..Default::default()
        };

        let json = response_json(live_play_response_from_live(&s, &live, "ex_both", "auto")).await;
        assert_eq!(json["dash"], true);
        assert!(json["url"].as_str().unwrap().starts_with("/render.mpd?"));
        assert!(json["hls"].as_str().unwrap().starts_with("/render.m3u8?"));
    }

    #[tokio::test]
    async fn live_play_response_marks_primary_hls_without_alternative() {
        let s = state();
        let live = crate::television::LiveUrlOutput {
            bitrates: crate::television::Bitrates {
                auto: "https://media.example/live/master.m3u8".into(),
                ..Default::default()
            },
            ..Default::default()
        };

        let json = response_json(live_play_response_from_live(&s, &live, "ex_hls", "auto")).await;
        assert_eq!(json["dash"], false);
        assert!(json["url"].as_str().unwrap().starts_with("/render.m3u8?"));
        assert!(json["license"].is_null());
        assert!(json["hls"].is_null());
    }

    fn two_quality_hls() -> crate::television::LiveUrlOutput {
        crate::television::LiveUrlOutput {
            bitrates: crate::television::Bitrates {
                auto: "https://media.example/live/auto.m3u8".into(),
                high: "https://media.example/live/high.m3u8".into(),
                ..Default::default()
            },
            ..Default::default()
        }
    }

    fn decrypted_hls(s: &AppState, url: &str) -> (String, String, String) {
        let query = url.split_once('?').unwrap().1;
        let param = |name: &str| {
            query
                .split('&')
                .find_map(|kv| kv.strip_prefix(&format!("{name}=")))
                .unwrap_or_default()
                .to_string()
        };
        let (source, _, channel_id) =
            crate::stream::decrypt_render_auth(s, &param("auth")).unwrap();
        (source, param("q"), channel_id.unwrap_or_default())
    }

    #[tokio::test]
    async fn live_play_response_carries_forced_quality_into_the_hls_url() {
        let s = state();
        let json = response_json(live_play_response_from_live(
            &s,
            &two_quality_hls(),
            "ex_hls",
            "high",
        ))
        .await;
        let (source, q, channel_id) = decrypted_hls(&s, json["url"].as_str().unwrap());
        assert!(source.ends_with("/high.m3u8"));
        assert_eq!(q, "high");
        assert_eq!(channel_id, "ex_hls");
    }

    #[tokio::test]
    async fn live_play_response_keeps_audio_only_channels_on_auto() {
        let s = state();
        for id in ["1349", "1322"] {
            let json = response_json(live_play_response_from_live(
                &s,
                &two_quality_hls(),
                id,
                "high",
            ))
            .await;
            let (source, q, channel_id) = decrypted_hls(&s, json["url"].as_str().unwrap());
            assert!(source.ends_with("/auto.m3u8"), "channel {id}");
            assert_eq!(q, "", "channel {id}");
            assert_eq!(channel_id, id);
        }
    }

    #[tokio::test]
    async fn account_transitions_rotate_again_after_the_new_state_is_installed() {
        let s = state();
        let before = s.secure.current_epoch();
        jiotv_logout(State(s.clone())).await;
        assert_eq!(s.secure.current_epoch(), before + 2, "logout");
    }

    fn jiotv_store_credentials() -> crate::television::Credentials {
        crate::television::Credentials {
            sso_token: "redacted-sso".into(),
            crm: "1000000001".into(),
            unique_id: "redacted-unique".into(),
            access_token: "redacted-access".into(),
            refresh_token: "redacted-refresh".into(),
        }
    }

    #[tokio::test]
    async fn a_jiotv_otp_result_cannot_replace_a_login_installed_while_waiting() {
        let s = state();
        let start = s.tv.login_epoch();
        let imported = jiotv_store_credentials();
        crate::login::save(&s.store, &imported, crate::login::TOUCH_ALL).unwrap();
        s.tv.set_credentials(imported.clone());
        let mut delayed = imported.clone();
        delayed.access_token = "synthetic-delayed-otp".into();
        let response = install_verified_jiotv_login(s.clone(), start, delayed).await;
        assert_eq!(response.status(), StatusCode::CONFLICT);
        assert_eq!(
            crate::login::load(&s.store).unwrap().access_token,
            imported.access_token
        );
        assert_eq!(
            s.tv.refresh_snapshot().0.unwrap().access_token,
            imported.access_token
        );
    }

    #[tokio::test]
    async fn a_jiotv_otp_result_can_replace_a_login_that_only_renewed() {
        let s = state();
        let original = jiotv_store_credentials();
        s.tv.set_credentials(original.clone());
        let start = s.tv.login_epoch();
        let mut refreshed = original.clone();
        refreshed.access_token = "synthetic-renewed-access".into();
        s.tv.set_refreshed_credentials(refreshed);
        let response = install_verified_jiotv_login(s.clone(), start, original.clone()).await;
        assert_eq!(response.status(), StatusCode::OK);
        assert_eq!(
            crate::login::load(&s.store).unwrap().access_token,
            original.access_token
        );
    }

    #[tokio::test]
    async fn a_committed_jiotv_logout_clears_runtime_and_reports_durability() {
        let s = state();
        crate::login::save(
            &s.store,
            &jiotv_store_credentials(),
            crate::login::TOUCH_ALL,
        )
        .unwrap();
        s.tv.set_credentials(jiotv_store_credentials());
        s.store.fail_dir_sync_for_test();

        let response = jiotv_logout(State(s.clone())).await;
        assert_eq!(response.status(), StatusCode::INTERNAL_SERVER_ERROR);
        assert!(!s.tv.logged_in());
        assert!(crate::login::load(&s.store).is_none());
        let body = response_json(response).await;
        assert_eq!(body["committed"], true);
        assert_eq!(body["durable"], false);
        let retry = jiotv_logout(State(s.clone())).await;
        assert_eq!(retry.status(), StatusCode::INTERNAL_SERVER_ERROR);
    }

    #[tokio::test]
    async fn a_jiotv_logout_that_never_replaced_the_store_keeps_the_runtime_login() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        let s = state_with(
            store,
            Arc::new(crate::extras_state::ExtrasState::new(false, None)),
        );
        crate::login::save(
            &s.store,
            &jiotv_store_credentials(),
            crate::login::TOUCH_ALL,
        )
        .unwrap();
        s.tv.set_credentials(jiotv_store_credentials());
        std::fs::remove_dir_all(dir.path()).unwrap();

        let response = jiotv_logout(State(s.clone())).await;
        assert_eq!(response.status(), StatusCode::INTERNAL_SERVER_ERROR);
        assert!(s.tv.logged_in(), "the saved login still exists");
        assert!(crate::login::load(&s.store).is_some());
    }

    #[tokio::test]
    async fn a_committed_extras_logout_clears_runtime_and_reports_durability() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        let extras = Arc::new(crate::extras_state::ExtrasState::new(true, None));
        let s = state_with(store, extras);
        let credentials = crate::extras::Credentials {
            number: "9876543210".into(),
            sso_token: "redacted-sso".into(),
            subscriber_id: "redacted-sub".into(),
            unique: "redacted-unique".into(),
            user_id: "redacted-user".into(),
            auth_token: "redacted-access".into(),
            refresh_token: "redacted-refresh".into(),
        };
        credentials.save(&s.store).unwrap();
        s.extras.init(&s.http, &s.store);
        assert!(s.extras.connected());
        s.store.fail_dir_sync_for_test();

        let response = extras_logout(State(s.clone())).await;
        assert_eq!(response.status(), StatusCode::INTERNAL_SERVER_ERROR);
        assert!(!s.extras.connected());
        assert!(crate::extras::Credentials::load(&s.store).is_none());
        let body = response_json(response).await;
        assert_eq!(body["committed"], true);
        assert_eq!(body["durable"], false);
        let retry = extras_logout(State(s.clone())).await;
        assert_eq!(retry.status(), StatusCode::INTERNAL_SERVER_ERROR);
    }

    #[tokio::test]
    async fn an_extras_logout_that_never_replaced_the_store_keeps_the_runtime_login() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        let extras = Arc::new(crate::extras_state::ExtrasState::new(true, None));
        let s = state_with(store, extras);
        let credentials = crate::extras::Credentials {
            number: "9876543210".into(),
            sso_token: "redacted-sso".into(),
            subscriber_id: "redacted-sub".into(),
            unique: "redacted-unique".into(),
            user_id: "redacted-user".into(),
            auth_token: "redacted-access".into(),
            refresh_token: "redacted-refresh".into(),
        };
        credentials.save(&s.store).unwrap();
        s.extras.init(&s.http, &s.store);
        assert!(s.extras.connected());
        std::fs::remove_dir_all(dir.path()).unwrap();

        let response = extras_logout(State(s.clone())).await;
        assert_eq!(response.status(), StatusCode::INTERNAL_SERVER_ERROR);
        assert!(s.extras.connected(), "the saved login still exists");
        assert!(crate::extras::Credentials::load(&s.store).is_some());
    }

    #[test]
    fn session_cookie_is_secure_only_for_tls_logins() {
        assert!(session_cookie_header("abc", true).ends_with("; Secure"));
        assert!(!session_cookie_header("abc", false).contains("Secure"));
        assert!(session_cookie_header("abc", true).contains("HttpOnly; SameSite=Strict"));
    }

    #[tokio::test]
    async fn status_reports_optional_providers() {
        let json = response_json(status(State(state())).await).await;
        #[cfg(feature = "beta")]
        {
            assert!(json.get("playbox").is_some());
            assert!(json.get("tataplay").is_some());
            assert!(json.get("vzy").is_some());
            assert_eq!(json["playbox"]["connected"], false);
            assert_eq!(json["tataplay"]["enabled"], false);
            assert_eq!(json["tataplay"]["sharedPlayback"], true);
            assert_eq!(json["vzy"]["connected"], false);
        }
        #[cfg(not(feature = "beta"))]
        {
            // The keys stay present so the payload shape does not change with
            // the build; a stable build simply reports them disabled.
            for provider in ["airtel", "playbox", "tataplay", "vzy"] {
                assert_eq!(json[provider]["enabled"], false, "{provider} enabled");
                assert_eq!(json[provider]["connected"], false, "{provider} connected");
            }
        }
    }

    #[tokio::test]
    async fn status_does_not_offer_transfer_for_disabled_extras() {
        let s = state();
        crate::extras::Credentials {
            number: "9876543210".into(),
            sso_token: "redacted-sso".into(),
            subscriber_id: "redacted-sub".into(),
            unique: "redacted-unique".into(),
            user_id: "redacted-user".into(),
            auth_token: "redacted-access".into(),
            refresh_token: "redacted-refresh".into(),
        }
        .save(&s.store)
        .unwrap();

        let json = response_json(status(State(s)).await).await;
        assert_eq!(json["providerTransfer"]["jiotv_plus"], false);
    }

    #[tokio::test]
    async fn status_reads_legacy_extras_without_migrating_or_resurrecting_it() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        let extras = Arc::new(crate::extras_state::ExtrasState::new(true, None));
        let s = state_with(store, extras);
        s.extras.init(&s.http, &s.store);
        let credentials = crate::extras::Credentials {
            number: "9876543210".into(),
            sso_token: "redacted-sso".into(),
            subscriber_id: "redacted-sub".into(),
            unique: "redacted-unique".into(),
            user_id: "redacted-user".into(),
            auth_token: "redacted-access".into(),
            refresh_token: "redacted-refresh".into(),
        };
        s.store
            .set(
                crate::extras::STORE_KEY_CREDENTIALS_OLD,
                &serde_json::to_string(&credentials).unwrap(),
            )
            .unwrap();

        let json = response_json(status(State(s.clone())).await).await;
        assert_eq!(json["providerTransfer"]["jiotv_plus"], true);
        assert!(
            s.store
                .get_opt(crate::extras::STORE_KEY_CREDENTIALS)
                .is_none(),
            "status must not migrate a legacy record"
        );

        s.store
            .clear_many(&[
                crate::extras::STORE_KEY_CREDENTIALS,
                crate::extras::STORE_KEY_CREDENTIALS_OLD,
            ])
            .unwrap();
        let json = response_json(status(State(s)).await).await;
        assert_eq!(json["providerTransfer"]["jiotv_plus"], false);
    }

    #[cfg(feature = "beta")]
    #[tokio::test]
    async fn disabled_providers_reject_login() {
        let s = state();
        let resp = playbox_send_otp(
            State(s.clone()),
            test_connect_info(10),
            Json(ProviderSendOtpBody {
                number: "9876543210".into(),
            }),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
        let resp = playbox_play(Path("pb_x".into()), State(s.clone())).await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
        let resp = tataplay_send_otp(
            State(s),
            test_connect_info(11),
            Json(TataplaySendOtpBody {
                number: "9876543210".into(),
                sid: None,
            }),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
    }

    #[cfg(feature = "beta")]
    fn playbox_state_for_api(base: &str) -> Arc<AppState> {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        std::mem::forget(dir);
        let state = crate::playbox_state::PlayboxState::new(true);
        state.set_base_for_test(base);
        let cfg = Config {
            playbox: true,
            ..Default::default()
        };
        Arc::new(AppState {
            config: cfg,
            path_prefix: String::new(),
            access: Arc::new(Access::new(store.clone())),
            store,
            tv: Arc::new(Television::new(reqwest::Client::new())),
            secure: Arc::new(SecureUrl::new(false)),
            http: reqwest::Client::new(),
            drm_channels: Default::default(),
            custom_channels: Arc::new(crate::custom_channels::CustomChannels::new()),
            render_caches: Default::default(),
            dash_state: Default::default(),
            epg_state: Default::default(),
            extras: Arc::new(crate::extras_state::ExtrasState::new(false, None)),
            fastway: Arc::new(crate::fastway_state::FastwayState::new(false)),
            playbox: Arc::new(state),
            tataplay: Arc::new(crate::tataplay_state::TataplayState::new(false)),
            vzy: Arc::new(crate::vzy_state::VzyState::new(false)),
            airtel: Arc::new(crate::airtel_state::AirtelState::new(false)),
            vod_state: Default::default(),
            public_ip: Arc::new(crate::unlock::PublicIp::new(reqwest::Client::new())),
            unlock_limiter: Arc::new(crate::unlock::AttemptLimiter::default()),
            listen: Default::default(),
            tunnel_origin: Default::default(),
            served_tls: Default::default(),
        })
    }

    #[cfg(feature = "beta")]
    #[tokio::test]
    async fn rejected_playbox_otp_does_not_rotate_the_context() {
        use wiremock::matchers::{method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/login/v2/communication/otp/verify"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "statusCode": 401, "message": "invalid OTP"
            })))
            .mount(&server)
            .await;
        let s = playbox_state_for_api(&server.uri());
        let before = s.secure.current_epoch();
        let resp = playbox_verify_otp(
            State(s.clone()),
            test_connect_info(11),
            Json(ProviderVerifyOtpBody {
                number: "9876543210".into(),
                otp: "000000".into(),
            }),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
        assert_eq!(s.secure.current_epoch(), before);
    }

    #[cfg(feature = "beta")]
    #[tokio::test]
    async fn accepted_playbox_otp_rotates_the_context_twice() {
        use wiremock::matchers::{method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/login/v2/communication/otp/verify"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "statusCode": 200,
                "data": {"token": "opaque-session-token", "phone": "9876543210", "customer_id": "cust-1"}
            })))
            .mount(&server)
            .await;
        let s = playbox_state_for_api(&server.uri());
        let before = s.secure.current_epoch();
        let resp = playbox_verify_otp(
            State(s.clone()),
            test_connect_info(12),
            Json(ProviderVerifyOtpBody {
                number: "9876543210".into(),
                otp: "123456".into(),
            }),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(s.secure.current_epoch(), before + 2);
        assert!(s.playbox.connected());
    }

    #[cfg(feature = "beta")]
    #[tokio::test]
    async fn playbox_send_otp_is_rate_limited_before_upstream() {
        use wiremock::matchers::{method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/login/v2/communication"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "statusCode": 200
            })))
            .expect(5)
            .mount(&server)
            .await;
        let s = playbox_state_for_api(&server.uri());
        for _ in 0..5 {
            let resp = playbox_send_otp(
                State(s.clone()),
                test_connect_info(55),
                Json(ProviderSendOtpBody {
                    number: "9876543210".into(),
                }),
            )
            .await;
            assert_eq!(resp.status(), StatusCode::OK);
        }
        let resp = playbox_send_otp(
            State(s),
            test_connect_info(55),
            Json(ProviderSendOtpBody {
                number: "9876543210".into(),
            }),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::TOO_MANY_REQUESTS);
    }

    #[cfg(feature = "beta")]
    #[tokio::test]
    async fn playbox_logout_clears_credentials_and_rotates_twice() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        std::mem::forget(dir);
        store
            .set(
                crate::playbox::STORE_KEY_CREDENTIALS,
                &serde_json::json!({"phone": "9876543210", "token": "AT"}).to_string(),
            )
            .unwrap();
        let cfg = Config {
            playbox: true,
            ..Default::default()
        };
        let s = Arc::new(AppState {
            config: cfg,
            path_prefix: String::new(),
            access: Arc::new(Access::new(store.clone())),
            store: store.clone(),
            tv: Arc::new(Television::new(reqwest::Client::new())),
            secure: Arc::new(SecureUrl::new(false)),
            http: reqwest::Client::new(),
            drm_channels: Default::default(),
            custom_channels: Arc::new(crate::custom_channels::CustomChannels::new()),
            render_caches: Default::default(),
            dash_state: Default::default(),
            epg_state: Default::default(),
            extras: Arc::new(crate::extras_state::ExtrasState::new(false, None)),
            fastway: Arc::new(crate::fastway_state::FastwayState::new(false)),
            playbox: Arc::new(crate::playbox_state::PlayboxState::new(true)),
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
        s.playbox.init(&s.http, &s.store);
        assert!(s.playbox.connected());
        let before = s.secure.current_epoch();
        let resp = playbox_logout(State(s.clone())).await;
        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(s.secure.current_epoch(), before + 2);
        assert!(!s.playbox.connected());
        assert!(store
            .get_opt(crate::playbox::STORE_KEY_CREDENTIALS)
            .is_none());
    }

    #[cfg(feature = "beta")]
    #[tokio::test]
    async fn tataplay_status_reports_a_shared_provider() {
        let s = state();
        let json = response_json(tataplay_status(State(s)).await).await;
        assert_eq!(json["tataplay"]["enabled"], false);
        assert_eq!(json["tataplay"]["sharedPlayback"], true);
        assert_eq!(json["tataplay"]["implemented"]["login"], true);
        assert_eq!(json["tataplay"]["implemented"]["catalogueSeed"], true);
        assert_eq!(json["tataplay"]["implemented"]["sharedCatalogue"], true);
        assert_eq!(json["tataplay"]["implemented"]["liveProxy"], true);
        assert_eq!(json["tataplay"]["implemented"]["licenseProxy"], true);
    }

    #[cfg(feature = "beta")]
    #[tokio::test]
    async fn vzy_status_reports_the_free_tier() {
        let json = response_json(vzy_status(State(state())).await).await;
        assert_eq!(json["vzy"]["enabled"], false);
        assert_eq!(json["vzy"]["tier"], "anonymous-free");
        let status = response_json(status(State(state())).await).await;
        assert_eq!(status["vzy"]["tier"], "anonymous-free");
    }

    #[cfg(feature = "beta")]
    #[tokio::test]
    async fn disabled_vzy_rejects_catalogue_and_playback() {
        let s = state();
        let resp = vzy_channels(State(s.clone())).await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
        let resp = vzy_play(Path("vzy_1".into()), State(s)).await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
    }

    #[cfg(feature = "beta")]
    #[tokio::test]
    async fn playbox_epg_is_explicitly_unavailable() {
        let resp = playbox_epg(Path("pb_ch1".into())).await;
        assert_eq!(resp.status(), StatusCode::NOT_IMPLEMENTED);
        let json = response_json(resp).await;
        assert!(
            json["message"]
                .as_str()
                .unwrap()
                .contains("playbox EPG is unavailable"),
            "{json}"
        );
        assert!(json["message"].as_str().unwrap().contains("startTime"));
    }
}
