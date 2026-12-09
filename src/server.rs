//! HTTP server wiring: the access gate, the JSON API, playlist/channels,
//! logo proxy and (full build) the Svelte UI's static assets. The access
//! behavior follows the original Go implementation's server/access layers.
//!
//! The gate strips a `/k/<key>` prefix by hand, as a plain `tower::Service`
//! wrapped *outside* the axum `Router`, rather than as `Router::layer()`
//! middleware or a `Router::nest("/k/:key", ...)`. Both of those were tried
//! and both are wrong for this: `.layer()` middleware runs after axum's own
//! route matching, so mutating the request's URI there never changes which
//! handler gets picked (see the git history for the first, discarded fix).
//! `.nest("/k/:key", ...)` *does* route to the right handler, but it does so
//! by adding `key` as an extra captured path parameter on every matched
//! route — which silently breaks any handler using a positional extractor
//! (`Path<String>`, `Path<(String, String)>`), since axum requires an exact
//! parameter count for those and now sees one more than the handler
//! declared. That shipped, undetected by tests that only ever exercised
//! `/playlist.m3u` (no path parameters), and broke every IPTV stream route
//! in production. Stripping the prefix before the request ever reaches the
//! `Router::call` that does matching avoids both problems: the router only
//! ever sees a request shaped exactly like the unkeyed one.

use crate::api::KeyPrefix;
use crate::state::AppState;
use axum::body::Body;
use axum::extract::{Query, Request, State};
use axum::http::{header, Method, StatusCode};
use axum::response::{IntoResponse, Redirect, Response};
use axum::routing::{get, post};
use axum::Router;
use std::collections::HashMap;
use std::convert::Infallible;
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};
use tower::Service;

/// Serve the public certificate for onboarding. Never exposes the private key,
/// and only the managed generated certificate is downloadable here.
async fn tls_cert(State(state): State<Arc<AppState>>) -> Response {
    match state.served_tls.get() {
        Some(served) => {
            let mut resp = served.pem.clone().into_response();
            resp.headers_mut().insert(
                header::CONTENT_TYPE,
                header::HeaderValue::from_static("application/x-pem-file"),
            );
            resp.headers_mut().insert(
                header::CONTENT_DISPOSITION,
                header::HeaderValue::from_static("attachment; filename=\"openstream.crt\""),
            );
            resp
        }
        None => (
            StatusCode::NOT_FOUND,
            "HTTPS is not enabled on this server, or the certificate is not available",
        )
            .into_response(),
    }
}

/// Report HTTPS readiness for the onboarding panel, describing the certificate
/// the running listener actually serves. Public certificate details only; no
/// key material and no authentication bypass.
async fn tls_status(State(state): State<Arc<AppState>>) -> Response {
    let served = state.served_tls.get();
    let (mut dns, mut ips) = (Vec::new(), Vec::new());
    if let Some(names) = served.and_then(|s| s.names.as_ref()) {
        for name in names {
            if name.parse::<std::net::IpAddr>().is_ok() {
                ips.push(name.clone());
            } else {
                dns.push(name.clone());
            }
        }
    }
    let ports = state.listen.get();
    axum::Json(serde_json::json!({
        "tls": served.is_some(),
        "httpPort": ports.map(|p| p.http),
        "tlsPort": ports.and_then(|p| p.tls),
        "publicOrigin": if state.config.public_origin.is_empty() {
            state.tunnel_origin.get().map(String::as_str)
        } else {
            Some(state.config.public_origin.as_str())
        },
        "fingerprint": served.map(|s| s.identity.sha256.clone()),
        "generated": served.map(|s| s.generated),
        "validFrom": served.and_then(|s| s.validity.as_ref().map(|v| v.0.clone())),
        "validTo": served.and_then(|s| s.validity.as_ref().map(|v| v.1.clone())),
        "dnsSans": dns,
        "ipSans": ips,
    }))
    .into_response()
}

fn content_routes(state: Arc<AppState>) -> Router<Arc<AppState>> {
    Router::new()
        .route("/tls/cert.pem", get(tls_cert))
        .route("/tls/status", get(tls_status))
        .route("/playlist.m3u", get(playlist_redirect))
        .route("/channels", get(channels_or_playlist))
        .route("/jtvimage/:file", get(jtvimage))
        .route("/jtvposter/:date/:file", get(crate::epg::poster_handler))
        .route("/live/:id", get(crate::stream::live_handler))
        .route(
            "/live/:quality/:id",
            get(crate::stream::live_quality_handler),
        )
        .route("/live/mpd/:channelId", get(crate::dash::live_mpd_handler))
        .route(
            "/live/key/:channelId",
            axum::routing::any(crate::dash::live_key_handler),
        )
        .route(
            "/catchup/stream/:id",
            get(crate::catchup::catchup_stream_handler),
        )
        .route("/epg.xml.gz", get(crate::epg::epg_handler))
        .route("/epg/:channelId/:offset", get(crate::epg::web_epg_handler))
        .with_state(state)
}

/// Provider-login transfer routes. They are merged into the admin API but keep a smaller request
/// limit than the global default so a hostile body cannot make the server allocate a large base64
/// string before the format's own bound is checked.
fn provider_transfer_routes() -> Router<Arc<AppState>> {
    Router::new()
        .route(
            "/api/provider-login-transfer/export",
            post(crate::api_transfer::export),
        )
        .route(
            "/api/provider-login-transfer/preview",
            post(crate::api_transfer::preview),
        )
        .route(
            "/api/provider-login-transfer/import",
            post(crate::api_transfer::import),
        )
        .layer(axum::extract::DefaultBodyLimit::max(450_000))
}

fn api_routes(state: Arc<AppState>) -> Router<Arc<AppState>> {
    let router = Router::new()
        .route("/api/auth/state", get(crate::api::auth_state))
        .route("/api/auth/setup", post(crate::api::auth_setup))
        .route("/api/auth/login", post(crate::api::auth_login))
        .route("/api/auth/logout", post(crate::api::auth_logout))
        .route("/api/status", get(crate::api::status))
        .route(
            "/api/providers/activate",
            post(crate::api::providers_activate),
        )
        .route("/api/extras/status", get(crate::api::extras_status_get))
        .route("/api/fastway/status", get(crate::api::fastway_status_get))
        .route("/api/fastway/login", post(crate::api::fastway_login))
        .route("/api/fastway/logout", post(crate::api::fastway_logout))
        .route("/api/channels", get(crate::api::channels))
        .route("/api/account/password", post(crate::api::account_password))
        .route("/api/key/rotate", post(crate::api::rotate_key))
        .route("/api/jiotv/logout", post(crate::api::jiotv_logout))
        .merge(provider_transfer_routes())
        .route("/login/sendOTP", post(crate::api::jiotv_send_otp))
        .route("/login/verifyOTP", post(crate::api::jiotv_verify_otp))
        .route("/extras/login/sendOTP", post(crate::api::extras_send_otp))
        .route(
            "/extras/login/verifyOTP",
            post(crate::api::extras_verify_otp),
        )
        .route(
            "/api/extras/login/sendOTP",
            post(crate::api::extras_send_otp),
        )
        .route(
            "/api/extras/login/verifyOTP",
            post(crate::api::extras_verify_otp),
        )
        .route("/api/extras/logout", post(crate::api::extras_logout))
        .route("/api/extras/unlock", post(crate::api::extras_unlock))
        .route("/api/ott/search", get(crate::vod::api_ott_search))
        .route("/api/ott/screen/:id", get(crate::vod::api_ott_screen))
        .route("/api/ott/show/:id", get(crate::vod::api_ott_episodes))
        .route("/api/ott/play/:id", get(crate::vod::api_ott_play))
        .route("/api/live/play/:id", get(crate::api::live_play))
        .route("/api/ott/license/:id", post(crate::vod::ott_license));
    beta_api_routes(router).with_state(state)
}

/// Beta provider routes. Stable builds compile this to the router unchanged,
/// so the four beta providers have no HTTP surface at all.
#[cfg(feature = "beta")]
fn beta_api_routes(router: Router<Arc<AppState>>) -> Router<Arc<AppState>> {
    router
        .route("/api/playbox/status", get(crate::api::playbox_status))
        .route(
            "/api/playbox/login/sendOTP",
            post(crate::api::playbox_send_otp),
        )
        .route(
            "/api/playbox/login/verifyOTP",
            post(crate::api::playbox_verify_otp),
        )
        .route("/api/playbox/logout", post(crate::api::playbox_logout))
        .route("/api/playbox/channels", get(crate::api::playbox_channels))
        .route("/api/playbox/play/:id", get(crate::api::playbox_play))
        .route(
            "/api/playbox/subscription",
            get(crate::api::playbox_subscription),
        )
        .route("/api/playbox/epg/:id", get(crate::api::playbox_epg))
        .route("/api/vzy/status", get(crate::api::vzy_status))
        .route("/api/vzy/channels", get(crate::api::vzy_channels))
        .route("/api/vzy/play/:id", get(crate::api::vzy_play))
        .route("/api/vzy/epg/:id", get(crate::api::vzy_epg))
        .route("/api/vzy/logout", post(crate::api::vzy_logout))
        .route("/api/airtel/status", get(crate::api::airtel_status))
        .route(
            "/api/airtel/login/sendOTP",
            post(crate::api::airtel_send_otp),
        )
        .route(
            "/api/airtel/login/verifyOTP",
            post(crate::api::airtel_verify_otp),
        )
        .route("/api/airtel/logout", post(crate::api::airtel_logout))
        .route("/api/airtel/channels", get(crate::api::airtel_channels))
        .route("/api/airtel/play/:id", get(crate::api::airtel_play))
        .route("/api/airtel/epg/:id", get(crate::api::airtel_epg))
        .route("/api/tataplay/status", get(crate::api::tataplay_status))
        .route(
            "/api/tataplay/login/sendOTP",
            post(crate::api::tataplay_send_otp),
        )
        .route(
            "/api/tataplay/login/verifyOTP",
            post(crate::api::tataplay_verify_otp),
        )
        .route("/api/tataplay/refresh", post(crate::api::tataplay_refresh))
        .route("/api/tataplay/logout", post(crate::api::tataplay_logout))
        .route(
            "/api/tataplay/catalogue-seed",
            get(crate::api::tataplay_catalogue_seed),
        )
        .route("/api/tataplay/epg", get(crate::api::tataplay_epg))
        .route(
            "/api/tataplay/entitlement",
            get(crate::api::tataplay_entitlement),
        )
        .route("/api/tataplay/channels", get(crate::api::tataplay_channels))
        .route("/api/tataplay/play/:id", get(crate::api::tataplay_play))
}

#[cfg(not(feature = "beta"))]
fn beta_api_routes(router: Router<Arc<AppState>>) -> Router<Arc<AppState>> {
    router
}

/// On-demand playback: manifests/segments come straight from the
/// providers' own CDNs, but the playlist, the stream redirect and the
/// license proxy are ours. Kept behind the key/session gate like the live
/// routes above (`content_routes`).
fn vod_routes(state: Arc<AppState>) -> Router<Arc<AppState>> {
    Router::new()
        .route("/vod.m3u", get(crate::vod::vod_playlist_handler))
        .route("/vod/:id", get(crate::vod::vod_stream_handler))
        .route("/vod/license/:id", post(crate::vod::ott_license))
        .with_state(state)
}

/// Stream-proxy routes that never need the access key: their parameters are
/// AES-encrypted with a key generated fresh on every start (see
/// `secureurl`), so they cannot be forged and are only ever handed out
/// through a gated route. Mirrors the Go gate's `openPaths` for
/// `/render.*`, `/drm` and `/dashtime`.
fn open_stream_routes(state: Arc<AppState>) -> Router<Arc<AppState>> {
    Router::new()
        .route("/render.m3u8", get(crate::stream::render_m3u8_handler))
        .route("/render.ts", get(crate::stream::render_ts_handler))
        .route("/render.aac", get(crate::stream::render_ts_handler))
        .route("/render.key", get(crate::stream::render_key_handler))
        .route("/render.mpd", get(crate::dash::render_mpd_handler))
        .route("/render.dash/*rest", get(crate::dash::render_dash_handler))
        .route("/drm", axum::routing::any(crate::dash::drm_license_handler))
        .route("/dashtime", get(crate::dash::dashtime_handler))
        .with_state(state)
}

/// Builds the plain (un-gated) router: every route at its bare path, no
/// `/k/:key` involved at all. `GatedService` strips the prefix before a
/// request ever reaches this router's own matching.
fn build_router(state: Arc<AppState>) -> Router {
    let mut router = Router::new()
        .merge(content_routes(state.clone()))
        .merge(api_routes(state.clone()))
        .merge(vod_routes(state.clone()))
        .merge(open_stream_routes(state.clone()));

    #[cfg(feature = "full")]
    {
        router = router.fallback(crate::ui_assets::serve_ui);
    }
    #[cfg(not(feature = "full"))]
    {
        router = router.fallback(|| async { (StatusCode::NOT_FOUND, "not found") });
    }

    router.with_state(state)
}

type BoxRespFuture = Pin<Box<dyn Future<Output = Result<Response, Infallible>> + Send>>;

/// The whole app as one `tower::Service`: the access gate wrapping the
/// plain router from the outside, so prefix-stripping happens before the
/// router ever sees the request.
#[derive(Clone)]
pub struct GatedService {
    router: Router,
    state: Arc<AppState>,
}

impl GatedService {
    pub fn new(state: Arc<AppState>) -> GatedService {
        GatedService {
            router: build_router(state.clone()),
            state,
        }
    }
}

impl Service<Request> for GatedService {
    type Response = Response;
    type Error = Infallible;
    type Future = BoxRespFuture;

    fn poll_ready(&mut self, _cx: &mut Context<'_>) -> Poll<Result<(), Infallible>> {
        Poll::Ready(Ok(()))
    }

    fn call(&mut self, req: Request) -> Self::Future {
        let mut router = self.router.clone();
        let state = self.state.clone();
        Box::pin(async move {
            let path = req.uri().path();
            let transfer = path.starts_with("/api/provider-login-transfer/")
                || path
                    .strip_prefix(crate::access::KEY_PREFIX)
                    .and_then(|rest| rest.split_once('/'))
                    .is_some_and(|(_, route)| route.starts_with("api/provider-login-transfer/"));
            let mut response = route_request(state, &mut router, req).await;
            if transfer {
                response.headers_mut().insert(
                    header::CACHE_CONTROL,
                    header::HeaderValue::from_static("no-store"),
                );
            }
            Ok(response)
        })
    }
}

/// A `MakeService` that inserts a real `ConnectInfo<SocketAddr>` per
/// connection, without going through `Router::into_make_service_with_
/// connect_info` (not usable here since `GatedService` isn't a `Router`;
/// its constructor is private to axum). Mirrors that helper's own logic,
/// which is public in spirit — `axum::extract::connect_info::Connected` and
/// `axum::serve::IncomingStream::remote_addr` are both public API.
#[derive(Clone)]
pub struct WithConnectInfo<S> {
    inner: S,
}

impl<S> WithConnectInfo<S> {
    pub fn new(inner: S) -> WithConnectInfo<S> {
        WithConnectInfo { inner }
    }
}

impl<'a, S> Service<axum::serve::IncomingStream<'a>> for WithConnectInfo<S>
where
    S: Clone + Send + 'static,
{
    type Response = ConnectInfoService<S>;
    type Error = Infallible;
    type Future = std::future::Ready<Result<Self::Response, Infallible>>;

    fn poll_ready(&mut self, _cx: &mut Context<'_>) -> Poll<Result<(), Infallible>> {
        Poll::Ready(Ok(()))
    }

    fn call(&mut self, target: axum::serve::IncomingStream<'a>) -> Self::Future {
        let addr = target.remote_addr();
        std::future::ready(Ok(connection_service(self.inner.clone(), addr, false)))
    }
}

#[derive(Clone)]
pub struct ConnectInfoService<S> {
    inner: S,
    addr: std::net::SocketAddr,
    https: bool,
}

/// Wraps `inner` for one connection: inserts `ConnectInfo` and, for TLS
/// connections, the [`crate::tls::Https`] marker used to render `https://`
/// links.
pub fn connection_service<S>(
    inner: S,
    addr: std::net::SocketAddr,
    https: bool,
) -> ConnectInfoService<S> {
    ConnectInfoService { inner, addr, https }
}

impl<S> Service<Request> for ConnectInfoService<S>
where
    S: Service<Request, Response = Response, Error = Infallible>,
{
    type Response = Response;
    type Error = Infallible;
    type Future = S::Future;

    fn poll_ready(&mut self, cx: &mut Context<'_>) -> Poll<Result<(), Infallible>> {
        self.inner.poll_ready(cx)
    }

    fn call(&mut self, mut req: Request) -> Self::Future {
        req.extensions_mut()
            .insert(axum::extract::ConnectInfo(self.addr));
        if self.https {
            req.extensions_mut().insert(crate::tls::Https);
        }
        self.inner.call(req)
    }
}

/// A top-level browser navigation (typed URL, reload, link click). Modern
/// browsers mark these with `Sec-Fetch-Mode: navigate`; older ones fall back to
/// `Accept: text/html`. IPTV clients send neither, so their playlist and
/// stream requests keep using the plain-HTTP listener.
fn is_browser_navigation(req: &Request) -> bool {
    if req.method() != Method::GET && req.method() != Method::HEAD {
        return false;
    }
    match req
        .headers()
        .get("sec-fetch-mode")
        .and_then(|v| v.to_str().ok())
    {
        Some(mode) => mode.eq_ignore_ascii_case("navigate"),
        None => req
            .headers()
            .get(header::ACCEPT)
            .and_then(|v| v.to_str().ok())
            .map(|accept| accept.contains("text/html"))
            .unwrap_or(false),
    }
}

/// Strip a port from a `Host` header value, keeping IPv6 brackets.
pub(crate) fn host_without_port(host: &str) -> &str {
    let host = host.trim();
    if let Some(rest) = host.strip_prefix('[') {
        return match rest.find(']') {
            Some(end) => &host[..end + 2],
            None => host,
        };
    }
    match host.rfind(':') {
        Some(i) if !host[..i].contains(':') => &host[..i],
        _ => host,
    }
}

/// True for names that resolve to this machine. These keep the plain-HTTP
/// listener: `http://localhost` is already a secure context, and avoiding TLS
/// avoids the self-signed warning entirely.
pub(crate) fn is_loopback_host(host: &str) -> bool {
    let h = host.trim();
    let h = h.strip_prefix('[').unwrap_or(h);
    let h = h.strip_suffix(']').unwrap_or(h);
    h.eq_ignore_ascii_case("localhost") || h == "127.0.0.1" || h == "::1" || h == "0:0:0:0:0:0:0:1"
}

/// The configured or tunnel-discovered public HTTPS origin, if any.
fn configured_public_origin(state: &AppState) -> Option<&str> {
    if state.config.public_origin.is_empty() {
        state.tunnel_origin.get().map(String::as_str)
    } else {
        Some(state.config.public_origin.as_str())
    }
}

/// The `https://` location for a browser navigation on the HTTP listener, or
/// `None` when TLS is not enabled, the redirect is disabled, the request is
/// for this machine itself (localhost/loopback, which stays on HTTP), or the
/// request arrives on a configured public origin (an HTTPS-terminating proxy
/// or tunnel, which already serves HTTPS — redirecting to the internal TLS
/// port would break it).
fn https_redirect_uri(state: &AppState, req: &Request) -> Option<String> {
    if !state.config.redirect_http_to_https {
        return None;
    }
    let tls_port = state.listen.get()?.tls?;
    if let Some(origin) = configured_public_origin(state) {
        // Forwarded headers are untrusted; `for_request` returns the external
        // origin only for an exact Host match.
        if crate::public_origin::for_request(false, req.headers(), Some(origin))
            .starts_with("https://")
        {
            return None;
        }
    }
    let host = req
        .headers()
        .get(header::HOST)
        .and_then(|v| v.to_str().ok())
        .map(host_without_port)
        .filter(|h| !h.is_empty())
        .unwrap_or("localhost");
    if is_loopback_host(host) {
        return None;
    }
    let path = req
        .uri()
        .path_and_query()
        .map(|pq| pq.as_str())
        .unwrap_or("/");
    Some(format!("https://{host}:{tls_port}{path}"))
}

/// The access gate: `/k/<key>/...` needs a matching key, some paths are
/// always open, and everything else (the admin UI's own API surface) needs a
/// valid session cookie once a password is set. See
/// `internal/access/access.go` in the Go tree; `crate::access::OPEN_PATHS`
/// mirrors its `openPaths` list.
async fn route_request(state: Arc<AppState>, router: &mut Router, mut req: Request) -> Response {
    let path = req.uri().path().to_string();

    // Send non-localhost browser navigations to the HTTPS listener so the page
    // is a secure context (DRM, Web Crypto). Playlist and stream clients are
    // not navigations, and this machine keeps localhost over plain HTTP, so
    // both stay on this listener.
    if req.extensions().get::<crate::tls::Https>().is_none() && is_browser_navigation(&req) {
        if let Some(target) = https_redirect_uri(&state, &req) {
            return Redirect::temporary(&target).into_response();
        }
    }

    if let Some(rest) = path.strip_prefix(crate::access::KEY_PREFIX) {
        let (given, tail) = rest.split_once('/').unwrap_or((rest, ""));
        let want = match state.access.key() {
            Ok(k) => k,
            Err(_) => {
                return (StatusCode::INTERNAL_SERVER_ERROR, "access key unavailable")
                    .into_response();
            }
        };
        use subtle::ConstantTimeEq;
        if given.as_bytes().ct_eq(want.as_bytes()).unwrap_u8() != 1 {
            return (StatusCode::UNAUTHORIZED, "invalid access key").into_response();
        }

        // Strip the /k/<key> prefix from the URI *before* handing the
        // request to the router, so its own matching (and every handler's
        // Path extractor) sees exactly the same shape it would for an
        // unkeyed request.
        let new_path = format!("/{tail}");
        let mut parts = req.uri().clone().into_parts();
        let path_and_query = match req.uri().query() {
            Some(q) => format!("{new_path}?{q}"),
            None => new_path,
        };
        parts.path_and_query = Some(path_and_query.parse().expect("valid path+query"));
        *req.uri_mut() = axum::http::Uri::from_parts(parts).expect("valid uri");
        req.extensions_mut()
            .insert(KeyPrefix(format!("{}{given}", crate::access::KEY_PREFIX)));

        return call_router(router, req).await;
    }

    if crate::access::is_open(&path) || state.config.disable_auth {
        return call_router(router, req).await;
    }

    let cookie = req
        .headers()
        .get(header::COOKIE)
        .and_then(|v| v.to_str().ok())
        .map(str::to_string);
    if crate::api::has_session(&state, cookie.as_deref()) {
        return call_router(router, req).await;
    }

    (StatusCode::UNAUTHORIZED, "unauthorized").into_response()
}

async fn call_router(router: &mut Router, req: Request) -> Response {
    match router.call(req).await {
        Ok(resp) => resp,
        Err(never) => match never {},
    }
}

async fn playlist_redirect(Query(q): Query<HashMap<String, String>>) -> Redirect {
    let query = url::form_urlencoded::Serializer::new("type=m3u".to_string())
        .extend_pairs(q)
        .finish();
    Redirect::permanent(&format!("channels?{query}"))
}

async fn channels_or_playlist(
    State(state): State<Arc<AppState>>,
    Query(q): Query<HashMap<String, String>>,
    prefix: Option<axum::Extension<KeyPrefix>>,
    https: Option<axum::Extension<crate::tls::Https>>,
    headers: axum::http::HeaderMap,
) -> Response {
    let all = q.get("availability").is_some_and(|v| v == "all");
    let channels = match state.visible_channels(all).await {
        Ok(l) => l,
        Err(e) => return (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()).into_response(),
    };

    if q.get("type").map(String::as_str) != Some("m3u") {
        return axum::Json(channels).into_response();
    }

    #[cfg(feature = "beta")]
    if matches!(state.active_product(), crate::state::ActiveProduct::Playbox) {
        state.playbox.prepare_playlist_metadata().await;
    }
    #[cfg(feature = "beta")]
    if matches!(state.active_product(), crate::state::ActiveProduct::Airtel) {
        state
            .airtel
            .prepare_playlist_metadata(state.store.clone())
            .await;
    }
    #[cfg(feature = "beta")]
    if matches!(
        state.active_product(),
        crate::state::ActiveProduct::TataPlay
    ) {
        state.tataplay.ensure_catalogue().await;
    }

    let host_url = base_url(&state, &https, &prefix, &headers);
    let empty = String::new();
    let opts = crate::television::PlaylistOptions {
        host_url: &host_url,
        quality: q.get("q").unwrap_or(&empty),
        split_category: q.get("c").unwrap_or(&empty),
        languages: q.get("l").unwrap_or(&empty),
        skip_genres: q.get("sg").unwrap_or(&empty),
        sub_filter: q.get("sub").unwrap_or(&empty),
        all_channels: all,
    };
    let m3u = crate::television::generate_m3u_playlist(
        &channels,
        &opts,
        |id| state.is_drm_channel(id),
        |id| state.is_dash_channel(id),
        |id| state.provider_playlist_ready(id),
    );

    Response::builder()
        .header(header::CONTENT_TYPE, "application/vnd.apple.mpegurl")
        .header(
            header::CONTENT_DISPOSITION,
            "attachment; filename=jiotv_playlist.m3u",
        )
        .body(Body::from(m3u))
        .unwrap()
}

fn base_url(
    state: &AppState,
    https: &Option<axum::Extension<crate::tls::Https>>,
    prefix: &Option<axum::Extension<KeyPrefix>>,
    headers: &axum::http::HeaderMap,
) -> String {
    // The configured origin is administrator-controlled. Forwarded headers are
    // untrusted; only an exact Host match can select the external HTTPS origin.
    let origin = crate::public_origin::for_request(
        https.is_some(),
        headers,
        if state.config.public_origin.is_empty() {
            state.tunnel_origin.get().map(String::as_str)
        } else {
            Some(&state.config.public_origin)
        },
    );
    let p = prefix.as_ref().map(|e| e.0 .0.clone()).unwrap_or_default();
    format!("{origin}{p}")
}

#[derive(serde::Deserialize)]
struct FileParam {
    file: String,
}

async fn jtvimage(
    axum::extract::Path(p): axum::extract::Path<FileParam>,
    State(state): State<Arc<AppState>>,
) -> Response {
    let url = format!(
        "https://jiotv.catchup.cdn.jio.com/dare_images/images/{}",
        p.file
    );
    proxy_get(&state.http, &url).await
}

async fn proxy_get(client: &reqwest::Client, url: &str) -> Response {
    match client.get(url).send().await {
        Ok(resp) => {
            let status =
                StatusCode::from_u16(resp.status().as_u16()).unwrap_or(StatusCode::BAD_GATEWAY);
            let content_type = resp
                .headers()
                .get(header::CONTENT_TYPE)
                .cloned()
                .unwrap_or_else(|| header::HeaderValue::from_static("application/octet-stream"));
            match resp.bytes().await {
                Ok(bytes) => Response::builder()
                    .status(status)
                    .header(header::CONTENT_TYPE, content_type)
                    .body(Body::from(bytes))
                    .unwrap(),
                Err(_) => (StatusCode::BAD_GATEWAY, "upstream read error").into_response(),
            }
        }
        Err(_) => (StatusCode::BAD_GATEWAY, "upstream request failed").into_response(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        access::Access, config::Config, secureurl::SecureUrl, store::Store, television::Television,
    };
    use tower::ServiceExt;

    /// A client that can never reach the real internet: every one of Jio's
    /// hostnames used anywhere in this crate resolves to a closed local
    /// port, so any handler that gets far enough to attempt an upstream
    /// call fails instantly with a connection error instead of making a
    /// live request. Used to prove a handler's `Path`/`Query` extraction
    /// succeeded (it ran at all) without the test ever touching the real
    /// JioTV/extras APIs, per the project's rule against live calls in tests.
    fn blackholed_client() -> reqwest::Client {
        let sink: std::net::SocketAddr = "127.0.0.1:1".parse().unwrap();
        let hosts = [
            "jiotvapi.media.jio.com",
            "jiotvapi.cdn.jio.com",
            "jiotv.data.cdn.jio.com",
            "jiotv.catchup.cdn.jio.com",
            "auth.media.jio.com",
            "tv.media.jio.com",
            "content-jiotvplus.media.jio.com",
            "api-jiotvplus.media.jio.com",
            "jiotvapi.media.jio.com",
        ];
        let mut builder = reqwest::Client::builder().timeout(std::time::Duration::from_millis(500));
        for h in hosts {
            builder = builder.resolve(h, sink);
        }
        builder.build().unwrap()
    }

    fn test_state() -> Arc<AppState> {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::open(dir.path().to_str().unwrap()).unwrap());
        std::mem::forget(dir);
        let http = blackholed_client();
        Arc::new(AppState {
            config: Config::default(),
            path_prefix: String::new(),
            access: Arc::new(Access::new(store.clone())),
            store,
            tv: Arc::new(Television::with_device_id(
                http.clone(),
                "test-device".to_string(),
            )),
            secure: Arc::new(SecureUrl::new(false)),
            http,
            drm_channels: Default::default(),
            custom_channels: Arc::new(crate::custom_channels::CustomChannels::new()),
            render_caches: Default::default(),
            dash_state: Default::default(),
            epg_state: Default::default(),
            extras: Arc::new(crate::extras_state::ExtrasState::new(false, None)),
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
        })
    }

    async fn send(state: Arc<AppState>, uri: &str) -> Response {
        let mut svc = GatedService::new(state);
        let req = Request::builder().uri(uri).body(Body::empty()).unwrap();
        svc.ready().await.unwrap();
        svc.call(req).await.unwrap()
    }

    async fn body_text(resp: Response) -> String {
        let bytes = axum::body::to_bytes(resp.into_body(), 1_000_000)
            .await
            .unwrap();
        String::from_utf8_lossy(&bytes).to_string()
    }

    fn prime_tv_channel(state: &AppState, id: &str) {
        state.tv.set_credentials(crate::television::Credentials {
            sso_token: "test-sso".into(),
            crm: "test-crm".into(),
            unique_id: "test-user".into(),
            access_token: "test-access".into(),
            refresh_token: "test-refresh".into(),
        });
        state
            .tv
            .set_channels_for_test(vec![crate::television::Channel {
                id: id.into(),
                name: "Test".into(),
                ..Default::default()
            }]);
    }

    /// The transfer routes are admin-only: a playlist key, an open server, a missing CSRF header
    /// and a cleartext non-loopback request are all refused before a credential is read.
    #[tokio::test]
    async fn provider_transfer_routes_reach_the_admin_handler_only() {
        use axum::http::header::CONTENT_TYPE;
        use base64::Engine;
        use tower::ServiceExt;

        let state = test_state();
        state.access.set_password("long enough password").unwrap();
        state.store.set("ssoToken", "synthetic-sso").unwrap();
        state.store.set("crm", "1000000001").unwrap();
        state.store.set("uniqueId", "synthetic-unique").unwrap();
        state.store.set("accessToken", "synthetic-access").unwrap();
        state
            .store
            .set("refreshToken", "synthetic-refresh")
            .unwrap();
        let session = state
            .access
            .new_session(std::time::SystemTime::now())
            .unwrap();
        let body = serde_json::json!({
            "passphrase": "correct horse battery staple 2026",
            "providers": ["jiotv"],
        })
        .to_string();

        async fn post(
            state: Arc<AppState>,
            uri: &str,
            body: String,
            session: Option<&str>,
            csrf: bool,
        ) -> Response {
            let mut builder = Request::builder()
                .method("POST")
                .uri(uri)
                .header(header::HOST, "localhost:5001")
                .header(CONTENT_TYPE, "application/json");
            if let Some(session) = session {
                builder = builder.header(
                    header::COOKIE,
                    format!("{}={session}", crate::access::SESSION_COOKIE),
                );
            }
            if csrf {
                builder = builder.header("x-openstream-csrf", "1");
            }
            let mut req = builder.body(Body::from(body)).unwrap();
            req.extensions_mut().insert(axum::extract::ConnectInfo(
                "127.0.0.1:5001".parse::<std::net::SocketAddr>().unwrap(),
            ));
            let mut svc = GatedService::new(state);
            svc.ready().await.unwrap();
            svc.call(req).await.unwrap()
        }

        let path = "/api/provider-login-transfer/export";
        let unauthorized = post(state.clone(), path, body.clone(), None, true).await;
        assert_eq!(unauthorized.status(), StatusCode::UNAUTHORIZED);
        assert_eq!(unauthorized.headers()[header::CACHE_CONTROL], "no-store");
        assert_eq!(
            post(state.clone(), path, body.clone(), Some(&session), false)
                .await
                .status(),
            StatusCode::FORBIDDEN
        );

        let key = state.access.key().unwrap();
        let keyed = format!("/k/{key}{path}");
        assert_eq!(
            post(state.clone(), &keyed, body.clone(), Some(&session), true)
                .await
                .status(),
            StatusCode::FORBIDDEN,
            "a playlist key must never export provider logins"
        );

        let mut open = test_state();
        Arc::get_mut(&mut open).unwrap().config.disable_auth = true;
        assert_eq!(
            post(open, path, body.clone(), None, true).await.status(),
            StatusCode::FORBIDDEN,
            "an open server must never export provider logins"
        );

        let exported = post(state.clone(), path, body, Some(&session), true).await;
        assert_eq!(exported.status(), StatusCode::OK);
        let bytes = axum::body::to_bytes(exported.into_body(), 512 * 1024)
            .await
            .unwrap();
        assert!(bytes.starts_with(b"OSTVXFER"));

        let preview_body = serde_json::json!({
            "passphrase": "correct horse battery staple 2026",
            "file": base64::engine::general_purpose::STANDARD.encode(bytes),
        })
        .to_string();
        let preview = post(
            state.clone(),
            "/api/provider-login-transfer/preview",
            preview_body,
            Some(&session),
            true,
        )
        .await;
        assert_eq!(preview.status(), StatusCode::OK);
        let text = body_text(preview).await;
        assert!(text.contains("\"provider\":\"jiotv\""));
        assert!(!text.contains("synthetic-access"));
    }

    /// Exercise the same keyed requests an IPTV client makes after fetching
    /// the playlist from an HTTP listener behind an HTTPS proxy. The offline
    /// upstream is intentionally unreachable; a route may fail playback, but
    /// must never redirect to repair an incorrectly generated HTTP URL.
    #[tokio::test]
    async fn cloudflare_iptv_playlist_epg_stream_and_drm_chain() {
        let mut state = test_state();
        Arc::get_mut(&mut state).unwrap().config.public_origin =
            "https://tv.example.com".to_string();
        prime_tv_channel(&state, "154");
        state.tv.set_channels_for_test(vec![
            crate::television::Channel {
                id: "154".into(),
                name: "Protected".into(),
                ..Default::default()
            },
            crate::television::Channel {
                id: "999999".into(),
                name: "Free".into(),
                ..Default::default()
            },
            crate::television::Channel {
                id: "999998".into(),
                name: "Clear DASH".into(),
                ..Default::default()
            },
        ]);
        state.learn_playback("154", true);
        // A clear DASH channel learns the container without a license.
        state.learn_playback("999998", false);
        let key = state.access.key().unwrap();
        let playlist_path = format!("/k/{key}/channels?type=m3u");

        async fn client_get(state: Arc<AppState>, path: &str, host: &str) -> Response {
            let mut svc = GatedService::new(state);
            let req = Request::builder()
                .uri(path)
                .header(header::HOST, host)
                .header("x-forwarded-proto", "https")
                .header("forwarded", "proto=https;host=attacker.example")
                .body(Body::empty())
                .unwrap();
            svc.ready().await.unwrap();
            svc.call(req).await.unwrap()
        }

        let playlist = client_get(state.clone(), &playlist_path, "tv.example.com").await;
        assert_eq!(playlist.status(), StatusCode::OK);
        let m3u = body_text(playlist).await;
        let base = format!("https://tv.example.com/k/{key}");
        for item in [
            format!("x-tvg-url=\"{base}/epg.xml.gz\""),
            format!("{base}/live/mpd/154"),
            format!("{base}/live/key/154"),
            format!("{base}/live/mpd/999998"),
            format!("{base}/live/999999.m3u8"),
        ] {
            assert!(m3u.contains(&item), "missing {item} from {m3u}");
        }
        // The clear DASH channel is MPD without a license key.
        assert!(
            !m3u.contains("/live/key/999998"),
            "clear DASH channel advertised a license: {m3u}"
        );
        assert!(
            !m3u.contains("http://tv.example.com"),
            "mixed-content URL in {m3u}"
        );

        // Simulated IPTV client requests each absolute URL's path using the
        // proxy's public Host; the router must accept every keyed endpoint.
        for path in [
            format!("/k/{key}/epg.xml.gz"),
            format!("/k/{key}/live/mpd/154"),
            format!("/k/{key}/live/key/154"),
            format!("/k/{key}/live/999999.m3u8"),
        ] {
            let response = client_get(state.clone(), &path, "tv.example.com").await;
            assert_ne!(response.status(), StatusCode::MOVED_PERMANENTLY, "{path}");
            assert_ne!(response.status(), StatusCode::NOT_FOUND, "{path}");
        }

        let lan = client_get(state.clone(), &playlist_path, "192.168.1.10:5001").await;
        assert_eq!(lan.status(), StatusCode::OK);
        let lan_m3u = body_text(lan).await;
        assert!(lan_m3u.contains(&format!("http://192.168.1.10:5001/k/{key}/live/mpd/154")));
        assert!(!lan_m3u.contains("https://tv.example.com"));
    }

    /// Fetch an OpenStream-generated keyed playlist over TLS, then let ffprobe
    /// follow its live route through a controlled HLS origin and decode a
    /// generated MPEG-TS fixture. This verifies the playable playlist path,
    /// unlike the separate DRM route-shape assertions above.
    #[ignore = "requires ffmpeg and ffprobe binaries"]
    #[tokio::test]
    async fn https_generated_iptv_playlist_decodes_fixture_stream() {
        use wiremock::matchers::{method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let temp = tempfile::tempdir().unwrap();
        let segment_path = temp.path().join("fixture.ts");
        let ffmpeg = std::process::Command::new("ffmpeg")
            .args([
                "-hide_banner",
                "-loglevel",
                "error",
                "-f",
                "lavfi",
                "-i",
                "testsrc=size=160x90:rate=10",
                "-t",
                "2",
                "-an",
                "-c:v",
                "mpeg2video",
                "-f",
                "mpegts",
            ])
            .arg(&segment_path)
            .output()
            .expect("ffmpeg must be installed to create the deterministic media fixture");
        assert!(
            ffmpeg.status.success(),
            "ffmpeg fixture generation failed: {}",
            String::from_utf8_lossy(&ffmpeg.stderr)
        );
        let segment = std::fs::read(&segment_path).unwrap();

        let upstream = MockServer::start().await;
        let manifest = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\nfixture.ts\n#EXT-X-ENDLIST\n".to_string();
        Mock::given(method("GET"))
            .and(path("/fixture.m3u8"))
            .respond_with(
                ResponseTemplate::new(200)
                    .insert_header("Content-Type", "application/vnd.apple.mpegurl")
                    .set_body_string(manifest),
            )
            .expect(1)
            .mount(&upstream)
            .await;
        Mock::given(method("GET"))
            .and(path("/fixture.ts"))
            .respond_with(
                ResponseTemplate::new(200)
                    .insert_header("Content-Type", "video/mp2t")
                    .set_body_bytes(segment),
            )
            .expect(1)
            .mount(&upstream)
            .await;

        let mut state = test_state();
        prime_tv_channel(&state, "154");
        let custom_path = temp.path().join("custom-channels.json");
        std::fs::write(
            &custom_path,
            serde_json::json!({"channels": [{
                "id": "fixture-iptv",
                "name": "Fixture IPTV",
                "url": format!("{}/fixture.m3u8", upstream.uri())
            }]})
            .to_string(),
        )
        .unwrap();
        state
            .custom_channels
            .load(custom_path.to_str().unwrap())
            .unwrap();

        let key = state.access.key().unwrap();
        let tls_dir = temp.path().join("tls");
        let material =
            crate::tls::load_or_create("", "", tls_dir.to_str().unwrap(), "127.0.0.1", &[])
                .unwrap();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        Arc::get_mut(&mut state).unwrap().config.public_origin =
            format!("https://127.0.0.1:{port}");
        let (stop_tx, stop_rx) = tokio::sync::watch::channel(false);
        let svc = GatedService::new(state.clone());
        let task = tokio::spawn(crate::tls::serve(
            listener,
            material.config,
            // Model TLS termination at the edge proxy: the public playlist is
            // HTTPS while the connection reaching this service is HTTP.
            move |peer| connection_service(svc.clone(), peer, false),
            stop_rx,
        ));

        let cert = std::fs::read(tls_dir.join("tls/cert.pem")).unwrap();
        let client = reqwest::Client::builder()
            .add_root_certificate(reqwest::Certificate::from_pem(&cert).unwrap())
            .build()
            .unwrap();
        let playlist_url = format!("https://127.0.0.1:{port}/k/{key}/channels?type=m3u");
        let response = client.get(&playlist_url).send().await.unwrap();
        assert_eq!(response.status(), StatusCode::OK);
        let playlist = response.text().await.unwrap();
        let stream_url = playlist
            .lines()
            .find(|line| line.contains("/live/fixture-iptv.m3u8"))
            .expect("generated playlist must contain fixture channel")
            .to_string();
        assert!(stream_url.starts_with(&format!("https://127.0.0.1:{port}/k/{key}/")));

        let ffprobe = tokio::process::Command::new("ffprobe")
            .args(["-v", "error", "-tls_verify", "1", "-ca_file"])
            .arg(tls_dir.join("tls/cert.pem"))
            .args([
                "-show_entries",
                "stream=codec_name,codec_type,width,height",
                "-of",
                "json",
            ])
            .arg(&stream_url)
            .output();
        let ffprobe = tokio::time::timeout(std::time::Duration::from_secs(30), ffprobe)
            .await
            .expect("ffprobe timed out while fetching the generated playlist")
            .expect("ffprobe must be installed to verify IPTV playback");
        assert!(
            ffprobe.status.success(),
            "ffprobe failed: {}",
            String::from_utf8_lossy(&ffprobe.stderr)
        );
        let probe: serde_json::Value = serde_json::from_slice(&ffprobe.stdout).unwrap();
        let video = probe["streams"]
            .as_array()
            .unwrap()
            .iter()
            .find(|stream| stream["codec_type"] == "video")
            .expect("ffprobe must decode a video stream");
        assert_eq!(video["codec_name"], "mpeg2video");
        assert_eq!(video["width"], 160);
        assert_eq!(video["height"], 90);

        upstream.verify().await;
        stop_tx.send(true).unwrap();
        drop(client);
        tokio::time::timeout(std::time::Duration::from_secs(10), task)
            .await
            .unwrap()
            .unwrap();
    }

    #[tokio::test]
    async fn https_listener_serves_the_same_router_and_renders_https_links() {
        let state = test_state();
        prime_tv_channel(&state, "154");
        let key = state.access.key().unwrap();

        let dir = tempfile::tempdir().unwrap();
        let material =
            crate::tls::load_or_create("", "", dir.path().to_str().unwrap(), "127.0.0.1", &[])
                .unwrap();
        let cert_pem = std::fs::read(dir.path().join("tls/cert.pem")).unwrap();

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let (stop_tx, stop_rx) = tokio::sync::watch::channel(false);
        let svc = GatedService::new(state.clone());
        let task = tokio::spawn(crate::tls::serve(
            listener,
            material.config,
            move |peer| connection_service(svc.clone(), peer, true),
            stop_rx,
        ));

        let client = reqwest::Client::builder()
            .add_root_certificate(reqwest::Certificate::from_pem(&cert_pem).unwrap())
            .timeout(std::time::Duration::from_secs(10))
            .build()
            .unwrap();

        // A garbage connection must not break the accept loop.
        {
            use tokio::io::AsyncWriteExt;
            let mut raw = tokio::net::TcpStream::connect(("127.0.0.1", port))
                .await
                .unwrap();
            raw.write_all(b"GET / HTTP/1.1\r\n\r\n").await.unwrap();
        }

        // Keyed route over TLS: gate passes, links are https and keep the prefix.
        let url = format!("https://127.0.0.1:{port}/k/{key}/channels?type=m3u");
        let resp = client.get(&url).send().await.unwrap();
        assert_eq!(resp.status(), 200);
        let body = resp.text().await.unwrap();
        let want = format!("https://127.0.0.1:{port}/k/{key}/live/mpd/154");
        assert!(body.contains(&want), "missing {want} in {body}");
        assert!(!body.contains("http://127.0.0.1"));

        // The gate still applies: no key, no session.
        let resp = client
            .get(format!("https://127.0.0.1:{port}/playlist.m3u"))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), 401);

        // The same request over the plain-HTTP service renders http://.
        let mut svc = GatedService::new(state);
        let req = Request::builder()
            .uri(format!("/k/{key}/channels?type=m3u"))
            .header(header::HOST, "h:5001")
            .body(Body::empty())
            .unwrap();
        svc.ready().await.unwrap();
        let plain = body_text(svc.call(req).await.unwrap()).await;
        assert!(plain.contains(&format!("http://h:5001/k/{key}/live/mpd/154")));

        stop_tx.send(true).unwrap();
        drop(client);
        tokio::time::timeout(std::time::Duration::from_secs(10), task)
            .await
            .unwrap()
            .unwrap();
    }

    #[tokio::test]
    async fn media_paths_reject_by_url_not_by_catalogue_lookup() {
        // No channel is primed: a catalogue lookup would fail upstream and
        // answer "not available" (404). The encrypted, epoch-bound URL is what
        // authorizes media requests, so a bad one is rejected as such, with no
        // per-segment catalogue fetch.
        let state = test_state();
        for uri in [
            "/render.m3u8?auth=bogus&channel_key_id=154",
            "/render.ts?auth=bogus&channel_key_id=154",
            "/render.key?auth=bogus&channel_key_id=154",
            "/drm?auth=bogus&channel_id=154",
        ] {
            let resp = send(state.clone(), uri).await;
            assert_ne!(resp.status(), StatusCode::NOT_FOUND, "{uri}");
            let text = body_text(resp).await;
            assert!(
                !text.contains("not available for the active account"),
                "{uri}: {text}"
            );
        }
    }

    #[tokio::test]
    async fn rotated_epoch_preserves_stale_manifest_and_license_rejections() {
        let state = test_state();
        prime_tv_channel(&state, "154");
        let stale_manifest = state.secure.encrypt("https://example.invalid/live.m3u8");
        let stale_license = state.secure.encrypt("https://example.invalid/license");
        state.invalidate_context();

        let manifest = send(
            state.clone(),
            &format!("/render.m3u8?auth={stale_manifest}&channel_key_id=154"),
        )
        .await;
        assert_eq!(manifest.status(), StatusCode::BAD_REQUEST);

        let license = send(state, &format!("/drm?auth={stale_license}&channel_id=154")).await;
        assert_eq!(license.status(), StatusCode::BAD_REQUEST);
    }

    /// Never again: a request rewritten to strip `/k/<key>` must reach the
    /// exact same handler, with the exact same extracted path parameters,
    /// as the equivalent unkeyed request — this is the bug the lead's live
    /// check found (`nest("/k/:key", ...)` added an extra captured
    /// parameter, breaking every `Path<String>`/`Path<(String,String)>`
    /// handler under the prefix with a 500 "Wrong number of path arguments").
    const PATH_EXTRACTION_FAILURE: &str = "Wrong number of path arguments";

    async fn assert_reaches_handler(
        state: Arc<AppState>,
        key: &str,
        session_cookie: Option<&str>,
        path: &str,
    ) {
        // Keyed form.
        let resp = send(state.clone(), &format!("/k/{key}{path}")).await;
        let status = resp.status();
        let body = body_text(resp).await;
        assert!(
            !body.contains(PATH_EXTRACTION_FAILURE),
            "keyed {path} hit the path-extraction bug: {body}"
        );
        assert_ne!(
            status,
            StatusCode::NOT_FOUND,
            "keyed {path} didn't match any route"
        );

        // Unkeyed form, with an admin session standing in for the browser UI.
        let mut svc = GatedService::new(state.clone());
        let mut req = Request::builder().uri(path).body(Body::empty()).unwrap();
        if let Some(c) = session_cookie {
            req.headers_mut().insert(header::COOKIE, c.parse().unwrap());
        }
        svc.ready().await.unwrap();
        let resp = svc.call(req).await.unwrap();
        let status = resp.status();
        let body = body_text(resp).await;
        assert!(
            !body.contains(PATH_EXTRACTION_FAILURE),
            "unkeyed {path} hit the path-extraction bug: {body}"
        );
        assert_ne!(
            status,
            StatusCode::NOT_FOUND,
            "unkeyed {path} didn't match any route"
        );
    }

    #[tokio::test]
    async fn extras_status_is_session_gated_and_reports_local_state() {
        let state = test_state();
        state.access.set_password("hunter22hunter").unwrap();

        let resp = send(state.clone(), "/api/extras/status").await;
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        let session = state
            .access
            .new_session(std::time::SystemTime::now())
            .unwrap();
        let mut svc = GatedService::new(state);
        let mut req = Request::builder()
            .uri("/api/extras/status")
            .body(Body::empty())
            .unwrap();
        req.headers_mut().insert(
            header::COOKIE,
            format!("{}={session}", crate::access::SESSION_COOKIE)
                .parse()
                .unwrap(),
        );
        svc.ready().await.unwrap();
        let resp = svc.call(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let body: serde_json::Value = serde_json::from_str(&body_text(resp).await).unwrap();
        assert_eq!(body["status"], true);
        assert_eq!(body["extras"]["enabled"], false);
        assert_eq!(body["extras"]["connected"], false);
    }

    #[tokio::test]
    async fn keyed_content_route_rejects_wrong_key_before_calling_out() {
        let state = test_state();
        let resp = send(state, "/k/0000000000000000000000000000000000/channels").await;
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);
    }

    #[tokio::test]
    async fn keyed_and_bare_playlist_routes_both_resolve_past_the_gate() {
        let state = test_state();
        let key = state.access.key().unwrap();

        let resp = send(state.clone(), &format!("/k/{key}/playlist.m3u")).await;
        assert_eq!(resp.status(), StatusCode::PERMANENT_REDIRECT);

        // The bare path with no key and no session is rejected by the gate.
        let resp = send(state, "/playlist.m3u").await;
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);
    }

    #[tokio::test]
    async fn every_parameterised_iptv_route_survives_the_key_prefix() {
        let state = test_state();
        let key = state.access.key().unwrap();
        state.access.set_password("hunter22hunter").unwrap();
        let session = state
            .access
            .new_session(std::time::SystemTime::now())
            .unwrap();
        let cookie = format!("{}={session}", crate::access::SESSION_COOKIE);

        // Custom channels short-circuit before any network call, so they
        // exercise real extraction+handler logic with zero upstream I/O.
        let custom_json =
            r#"{"channels":[{"id":"custom1","name":"Custom","url":"https://example.com/x.m3u8"}]}"#;
        let dir = tempfile::tempdir().unwrap();
        let custom_path = dir.path().join("custom.json");
        std::fs::write(&custom_path, custom_json).unwrap();
        state
            .custom_channels
            .load(custom_path.to_str().unwrap())
            .unwrap();

        let paths = [
            "/live/custom1",
            "/live/high/custom1",
            "/live/mpd/custom1",
            // These do not all have a custom-channel fast path, but using a
            // known local ID gets them past the catalogue authorization gate
            // before their own handler validation/upstream work.
            "/live/key/custom1",
            "/catchup/stream/custom1?start=1700000000000&end=1700000100000",
            "/epg/custom1/0",
            "/jtvimage/does-not-exist.png",
            "/jtvposter/2024-01-01/does-not-exist.png",
            // extras is off in this test state, so these resolve at
            // require_client()'s check, never touching the network either.
            "/vod/999999",
            "/api/ott/screen/1",
            "/api/live/play/custom1",
            "/api/ott/show/999999",
        ];
        for path in paths {
            assert_reaches_handler(state.clone(), &key, Some(&cookie), path).await;
        }
    }

    #[tokio::test]
    async fn render_dash_survives_the_key_prefix_against_a_local_mock() {
        use wiremock::matchers::path as wm_path;
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let mock = MockServer::start().await;
        Mock::given(wm_path("/seg/init.mp4"))
            .respond_with(ResponseTemplate::new(200).set_body_bytes(b"ok".to_vec()))
            .mount(&mock)
            .await;
        let mock_addr = mock.uri().trim_start_matches("http://").to_string();

        let state = test_state();
        let custom_json =
            r#"{"channels":[{"id":"custom1","name":"Custom","url":"https://example.com/x.m3u8"}]}"#;
        let dir = tempfile::tempdir().unwrap();
        let custom_path = dir.path().join("custom.json");
        std::fs::write(&custom_path, custom_json).unwrap();
        state
            .custom_channels
            .load(custom_path.to_str().unwrap())
            .unwrap();
        let key = state.access.key().unwrap();
        let enc_host = crate::dash::encrypt_dash_route_value(&state.secure, "custom1", &mock_addr);
        let enc_path = crate::dash::encrypt_dash_route_value(&state.secure, "custom1", "/seg/");
        let path = format!("/render.dash/channel/custom1/host/{enc_host}/path/{enc_path}/init.mp4");

        // /render.dash is an open path (no key needed), but it's still a
        // parameterised route, so confirm it also works fine reached
        // through the /k/<key> prefix, matching how a real client always
        // reaches it via a URL this server itself generated (from /render.mpd).
        // The handler always proxies over https, and wiremock only serves
        // plain http, so this can't reach 200 end to end here; a 502 (a
        // failed *upstream connection*, from inside the handler) still
        // proves the host/path decryption and extraction both ran, which is
        // what this test is actually checking.
        let resp = send(state, &format!("/k/{key}{path}")).await;
        let status = resp.status();
        let body = body_text(resp).await;
        assert!(!body.contains(PATH_EXTRACTION_FAILURE));
        assert_eq!(
            status,
            StatusCode::BAD_GATEWAY,
            "expected a failed https connection to the plain-http mock: {body}"
        );
    }

    #[tokio::test]
    async fn render_proxies_require_channel_identity() {
        let state = test_state();
        for path in [
            "/render.m3u8?auth=x",
            "/render.ts?auth=x",
            "/render.aac?auth=x",
            "/render.key?auth=x",
            "/render.mpd?auth=x",
            "/drm?auth=x",
        ] {
            let resp = send(state.clone(), path).await;
            assert_eq!(
                resp.status(),
                StatusCode::BAD_REQUEST,
                "{path} must not proxy without a channel id"
            );
        }
    }

    #[tokio::test]
    async fn ott_play_route_reaches_its_handler_through_the_key_prefix() {
        let state = test_state();
        let key = state.access.key().unwrap();
        // extras is off in the test state, so this can't get past "connect
        // extras in Settings" — but that response, not a routing 404 or the
        // path-extraction bug, is exactly what proves /api/ott/play/:id was
        // reached through the /k/<key> prefix.
        let resp = send(state, &format!("/k/{key}/api/ott/play/999")).await;
        let status = resp.status();
        let body = body_text(resp).await;
        assert!(!body.contains(PATH_EXTRACTION_FAILURE));
        assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
    }

    #[test]
    fn host_without_port_keeps_ipv6_brackets() {
        assert_eq!(host_without_port("192.168.1.9:5001"), "192.168.1.9");
        assert_eq!(host_without_port("example.com"), "example.com");
        assert_eq!(host_without_port("[::1]:5001"), "[::1]");
        assert_eq!(host_without_port("[::1]"), "[::1]");
        assert_eq!(host_without_port("example.com:5001"), "example.com");
    }

    async fn request(state: Arc<AppState>, req: Request) -> Response {
        let mut svc = GatedService::new(state);
        svc.ready().await.unwrap();
        svc.call(req).await.unwrap()
    }

    #[tokio::test]
    async fn browser_navigation_on_http_is_redirected_to_https() {
        let mut state = test_state();
        state
            .listen
            .set(crate::state::ListenPorts {
                http: 5001,
                tls: Some(5443),
            })
            .unwrap();
        Arc::get_mut(&mut state)
            .unwrap()
            .config
            .redirect_http_to_https = true;

        // A modern browser navigation.
        let resp = request(
            state.clone(),
            Request::builder()
                .uri("/channels?type=m3u")
                .header(header::HOST, "192.168.1.9:5001")
                .header("sec-fetch-mode", "navigate")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::TEMPORARY_REDIRECT);
        assert_eq!(
            resp.headers().get(header::LOCATION).unwrap(),
            "https://192.168.1.9:5443/channels?type=m3u"
        );

        // An older browser with no Sec-Fetch header but an HTML Accept.
        let resp = request(
            state.clone(),
            Request::builder()
                .uri("/")
                .header(header::HOST, "192.168.1.9:5001")
                .header(header::ACCEPT, "text/html,application/xhtml+xml")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::TEMPORARY_REDIRECT);

        // This machine's own browser stays on HTTP: localhost is already a
        // secure context, and no certificate warning is needed.
        let resp = request(
            state.clone(),
            Request::builder()
                .uri("/")
                .header(header::HOST, "localhost:5001")
                .header("sec-fetch-mode", "navigate")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_ne!(resp.status(), StatusCode::TEMPORARY_REDIRECT);

        // An IPTV client fetching the playlist is not a navigation.
        let resp = request(
            state,
            Request::builder()
                .uri("/k/whatever/playlist.m3u")
                .header(header::HOST, "192.168.1.9:5001")
                .header(header::ACCEPT, "*/*")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_ne!(resp.status(), StatusCode::TEMPORARY_REDIRECT);
    }

    #[test]
    fn loopback_hosts_are_detected() {
        for h in [
            "localhost",
            "LOCALHOST",
            "127.0.0.1",
            "[::1]",
            "::1",
            "0:0:0:0:0:0:0:1",
        ] {
            assert!(is_loopback_host(h), "{h} should be loopback");
        }
        for h in ["192.168.1.9", "[::2]", "example.com", "0.0.0.0"] {
            assert!(!is_loopback_host(h), "{h} should not be loopback");
        }
    }

    #[tokio::test]
    async fn no_https_redirect_without_tls() {
        let mut state = test_state();
        state
            .listen
            .set(crate::state::ListenPorts {
                http: 5001,
                tls: None,
            })
            .unwrap();
        Arc::get_mut(&mut state)
            .unwrap()
            .config
            .redirect_http_to_https = true;
        let resp = request(
            state,
            Request::builder()
                .uri("/")
                .header(header::HOST, "192.168.1.9:5001")
                .header("sec-fetch-mode", "navigate")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_ne!(resp.status(), StatusCode::TEMPORARY_REDIRECT);
    }

    #[tokio::test]
    async fn redirect_is_off_by_default() {
        let state = test_state();
        state
            .listen
            .set(crate::state::ListenPorts {
                http: 5001,
                tls: Some(5443),
            })
            .unwrap();
        let resp = request(
            state,
            Request::builder()
                .uri("/")
                .header(header::HOST, "192.168.1.9:5001")
                .header("sec-fetch-mode", "navigate")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_ne!(resp.status(), StatusCode::TEMPORARY_REDIRECT);
    }

    #[tokio::test]
    async fn public_origin_is_not_redirected_to_the_tls_port() {
        let mut state = test_state();
        state
            .listen
            .set(crate::state::ListenPorts {
                http: 5001,
                tls: Some(5443),
            })
            .unwrap();
        Arc::get_mut(&mut state)
            .unwrap()
            .config
            .redirect_http_to_https = true;
        Arc::get_mut(&mut state).unwrap().config.public_origin =
            "https://tv.example.com".to_string();

        // The proxy forwards the public host over plain HTTP upstream: keep it.
        let resp = request(
            state.clone(),
            Request::builder()
                .uri("/")
                .header(header::HOST, "tv.example.com")
                .header("sec-fetch-mode", "navigate")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_ne!(resp.status(), StatusCode::TEMPORARY_REDIRECT);

        // A LAN host is still redirected.
        let resp = request(
            state,
            Request::builder()
                .uri("/")
                .header(header::HOST, "192.168.1.9:5001")
                .header("sec-fetch-mode", "navigate")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::TEMPORARY_REDIRECT);
    }

    #[tokio::test]
    async fn tls_onboarding_endpoints_serve_only_the_public_certificate() {
        let mut state = test_state();
        let dir = tempfile::tempdir().unwrap();
        let prefix = format!("{}/", dir.path().to_str().unwrap());
        Arc::get_mut(&mut state).unwrap().path_prefix = prefix.clone();
        crate::tls::load_or_create("", "", &prefix, "localhost", &[]).unwrap();
        // The listener snapshots the certificate it will serve.
        let pem = std::fs::read(crate::tls::generated_cert_path(&prefix)).unwrap();
        let identity = crate::tls::identity_from_pem(&pem).unwrap();
        let names = crate::tls::names_for_certificate(&prefix, &identity.sha256);
        let _ = state.served_tls.set(crate::tls::ServedTls {
            pem: pem.clone(),
            identity,
            names,
            generated: true,
            validity: Some(("2020-01-01".into(), "9999-12-31".into())),
        });

        let resp = request(
            state.clone(),
            Request::builder()
                .uri("/tls/cert.pem")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(
            resp.headers().get(header::CONTENT_TYPE).unwrap(),
            "application/x-pem-file"
        );
        let body = body_text(resp).await;
        let cert_path = crate::tls::generated_cert_path(&prefix);
        let expected = std::fs::read_to_string(&cert_path).unwrap();
        let expected_fp = crate::tls::identity(&cert_path).unwrap().sha256;
        assert_eq!(
            body, expected,
            "the endpoint must serve the exact certificate file"
        );
        assert!(!body.contains("PRIVATE KEY"));

        let resp = request(
            state,
            Request::builder()
                .uri("/tls/status")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        let body = body_text(resp).await;
        assert!(
            body.contains(&expected_fp),
            "status fingerprint must match the file"
        );
        assert!(!body.contains("PRIVATE"));
    }

    #[tokio::test]
    async fn onboarding_describes_the_served_certificate_after_regeneration() {
        let mut state = test_state();
        let dir = tempfile::tempdir().unwrap();
        let prefix = format!("{}/", dir.path().to_str().unwrap());
        Arc::get_mut(&mut state).unwrap().path_prefix = prefix.clone();
        crate::tls::load_or_create("", "", &prefix, "localhost", &[]).unwrap();
        let served_pem = std::fs::read(crate::tls::generated_cert_path(&prefix)).unwrap();
        let served_id = crate::tls::identity_from_pem(&served_pem).unwrap();
        let served_fp = served_id.sha256.clone();
        let names = crate::tls::names_for_certificate(&prefix, &served_id.sha256);
        let _ = state.served_tls.set(crate::tls::ServedTls {
            pem: served_pem.clone(),
            identity: served_id,
            names,
            generated: true,
            validity: Some(("2020-01-01".into(), "9999-12-31".into())),
        });

        // Regenerate on disk; the running listener still serves the snapshot.
        crate::tls::regenerate(&prefix, "localhost", &[]).unwrap();
        let new_fp = crate::tls::identity(&crate::tls::generated_cert_path(&prefix))
            .unwrap()
            .sha256;
        assert_ne!(served_fp, new_fp);

        let resp = request(
            state.clone(),
            Request::builder()
                .uri("/tls/cert.pem")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(
            body_text(resp).await,
            String::from_utf8(served_pem).unwrap(),
            "the download must be the served certificate, not the regenerated file"
        );

        let resp = request(
            state,
            Request::builder()
                .uri("/tls/status")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        let body = body_text(resp).await;
        assert!(body.contains(&served_fp));
        assert!(!body.contains(&new_fp));
    }

    #[tokio::test]
    async fn tls_cert_endpoint_never_serves_a_combined_private_key() {
        let mut state = test_state();
        let dir = tempfile::tempdir().unwrap();
        let d = dir.path().to_str().unwrap();
        crate::tls::load_or_create("", "", d, "localhost", &[]).unwrap();
        let cert = std::fs::read(dir.path().join("tls/cert.pem")).unwrap();
        let key = std::fs::read(dir.path().join("tls/key.pem")).unwrap();
        let combined = dir.path().join("combined.pem");
        let mut bytes = cert.clone();
        bytes.push(b'\n');
        bytes.extend_from_slice(&key);
        std::fs::write(&combined, &bytes).unwrap();
        let c = combined.to_str().unwrap();
        let material = crate::tls::load_or_create(c, c, d, "localhost", &[]).unwrap();
        Arc::get_mut(&mut state).unwrap().path_prefix = format!("{d}/");
        let _ = state.served_tls.set(crate::tls::ServedTls {
            pem: material.public_pem.clone(),
            identity: material.identity.clone(),
            names: material.names.clone(),
            generated: false,
            validity: None,
        });

        // No session: the open onboarding route must still expose only certs.
        let resp = request(
            state,
            Request::builder()
                .uri("/tls/cert.pem")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        let body = body_text(resp).await;
        assert!(body.contains("BEGIN CERTIFICATE"));
        assert!(!body.contains("PRIVATE KEY"));
        assert_eq!(body, String::from_utf8(material.public_pem).unwrap());
    }

    #[tokio::test]
    async fn served_snapshot_survives_certificate_file_removal() {
        let state = test_state();
        let dir = tempfile::tempdir().unwrap();
        let d = dir.path().to_str().unwrap();
        let material = crate::tls::load_or_create("", "", d, "localhost", &[]).unwrap();
        let cert_path = crate::tls::generated_cert_path(d);
        let pem = material.public_pem.clone();
        let fp = material.identity.sha256.clone();
        let _ = state.served_tls.set(crate::tls::ServedTls {
            pem: pem.clone(),
            identity: material.identity,
            names: material.names,
            generated: material.generated,
            validity: material.validity,
        });
        std::fs::remove_dir_all(dir.path().join("tls")).unwrap();
        assert!(!cert_path.exists());

        let resp = request(
            state.clone(),
            Request::builder()
                .uri("/tls/cert.pem")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(body_text(resp).await, String::from_utf8(pem).unwrap());
        let resp = request(
            state,
            Request::builder()
                .uri("/tls/status")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert!(body_text(resp).await.contains(&fp));
    }
}
