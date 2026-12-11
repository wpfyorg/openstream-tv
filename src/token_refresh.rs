//! Proactive JioTV access-token refresh, a reduced version of
//! `EnsureFreshCredentials`/`ForceRefreshCredentials` in
//! `internal/handlers/drm.go`. This rewrite skips the fallback-TTL path for
//! tokens that aren't JWTs (the Go version's SSO-token handling in
//! particular) and the "next validation time" scheduling cache — every
//! stream request just checks the access token's own `exp` claim and
//! refreshes when it's near.

use crate::state::AppState;
use base64::Engine;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const JWT_REFRESH_LEAD: Duration = Duration::from_secs(30);
const ACCESS_FALLBACK_TTL: u64 = 2 * 60 * 60;
const ACCESS_FALLBACK_LEAD: u64 = 10 * 60;
const SSO_FALLBACK_TTL: u64 = 24 * 60 * 60;
const SSO_FALLBACK_LEAD: u64 = 60 * 60;

fn jwt_exp(token: &str) -> Option<u64> {
    let mut parts = token.split('.');
    let (_h, payload, _s) = (parts.next()?, parts.next()?, parts.next()?);
    let mut padded = payload.to_string();
    while padded.len() % 4 != 0 {
        padded.push('=');
    }
    let decoded = base64::engine::general_purpose::URL_SAFE
        .decode(&padded)
        .or_else(|_| base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(payload))
        .ok()?;
    let json: serde_json::Value = serde_json::from_slice(&decoded).ok()?;
    json.get("exp")?.as_u64()
}

/// Mirrors `shouldRefreshToken`: a JWT is refreshed shortly before its
/// `exp`; any other token once `fallback_ttl - fallback_lead` has passed
/// since it was last refreshed (or when that time is unknown).
fn should_refresh(
    token: &str,
    last_refresh: Option<u64>,
    fallback_ttl: u64,
    fallback_lead: u64,
    now: u64,
) -> bool {
    if token.is_empty() {
        return true;
    }
    if let Some(exp) = jwt_exp(token) {
        return exp <= now + JWT_REFRESH_LEAD.as_secs();
    }
    match last_refresh {
        Some(last) => last + fallback_ttl - fallback_lead <= now,
        None => true,
    }
}

/// Whether a failed save already replaced the store. The in-memory snapshot must follow a
/// committed replacement even though durability could not be confirmed.
fn apply_saved_credentials(
    tv: &crate::television::Television,
    credentials: crate::television::Credentials,
    result: Result<(), crate::store::StoreError>,
    label: &str,
) -> bool {
    match result {
        Ok(()) => {
            tv.set_refreshed_credentials(credentials);
            true
        }
        Err(error) if error.committed() => {
            // Keep memory on the same tokens the store already published; rolling back would make
            // playback use an older access token than a restart.
            tracing::warn!("JioTV {label} refresh was saved but not made durable: {error}");
            tv.set_refreshed_credentials(credentials);
            true
        }
        Err(error) => {
            tracing::warn!("JioTV {label} refresh was not saved: {error}");
            false
        }
    }
}

/// True when the live credentials are still the exact session a refresh was started for. A login,
/// logout or transfer import that replaced them keeps its own session; an older refresh result
/// must not be persisted over it.
fn session_matches(
    current: &Option<crate::television::Credentials>,
    expected: &crate::television::Credentials,
) -> bool {
    current.as_ref().is_some_and(|current| {
        current.sso_token == expected.sso_token
            && current.crm == expected.crm
            && current.unique_id == expected.unique_id
            && current.access_token == expected.access_token
            && current.refresh_token == expected.refresh_token
    })
}

/// Refreshes the JioTV access and SSO tokens when they are due, like
/// `EnsureFreshTokens`. Failures are logged and the request carries on with
/// the tokens it has.
pub async fn ensure_fresh(state: &AppState) {
    let client = crate::login::LoginClient::new(state.http.clone());
    ensure_fresh_with(&state.tv, &state.store, &client).await;
}

/// The refresh itself, split out so tests can point the client at a mock server.
///
/// The provider lock guards credential transitions, not network waits: it is held only while
/// checking that the session is unchanged and committing the result. The provider requests run
/// with it released, so a login import never has to wait behind a slow renewal, and a renewal that
/// returns after an import or login replaced the session is discarded instead of overwriting it.
/// `refresh_lock` still makes this single-flight per process.
async fn ensure_fresh_with(
    tv: &crate::television::Television,
    store: &crate::store::Store,
    client: &crate::login::LoginClient,
) {
    let _guard = tv.refresh_lock.lock().await;
    let (Some(mut creds), epoch) = tv.refresh_snapshot() else {
        return;
    };
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs();
    let device_id = tv.device_id.clone();

    let access_due = !creds.refresh_token.is_empty()
        && should_refresh(
            &creds.access_token,
            crate::login::last_refresh(store, false),
            ACCESS_FALLBACK_TTL,
            ACCESS_FALLBACK_LEAD,
            now,
        );
    if access_due {
        // The provider lock is deliberately not held here; see the function docs.
        let result = client.refresh(&creds, &device_id).await;
        let _provider_guard = crate::provider_lock::acquire().await;
        // A login, logout or transfer import may have replaced the session while the request ran.
        // Compare under the same lock that protects the write, then keep that newer session.
        let unchanged = {
            let current = tv.creds.read().unwrap();
            tv.login_epoch() == epoch && session_matches(&current, &creds)
        };
        if !unchanged {
            tracing::debug!("JioTV access token refresh discarded: the provider session changed");
            return;
        }
        match result {
            Ok(refreshed) => {
                let result = crate::login::save(
                    store,
                    &refreshed,
                    crate::login::Touch {
                        access: true,
                        sso: false,
                    },
                );
                // Carry only a committed access token into the SSO refresh. Otherwise a later SSO
                // save could persist a token this process deliberately kept out of memory.
                if apply_saved_credentials(tv, refreshed.clone(), result, "access token") {
                    creds = refreshed;
                }
            }
            Err(e) => tracing::warn!("JioTV access token refresh failed: {e}"),
        }
    }

    let sso_due = !creds.sso_token.is_empty()
        && should_refresh(
            &creds.sso_token,
            crate::login::last_refresh(store, true),
            SSO_FALLBACK_TTL,
            SSO_FALLBACK_LEAD,
            now,
        );
    if sso_due && tv.login_epoch() == epoch {
        // Remember exactly which session this request belongs to; the result is only applied while
        // that session is still the live one.
        let expected = creds.clone();
        let result = client.refresh_sso(&expected, &device_id).await;
        let _provider_guard = crate::provider_lock::acquire().await;
        let unchanged = {
            let current = tv.creds.read().unwrap();
            tv.login_epoch() == epoch && session_matches(&current, &expected)
        };
        if !unchanged {
            tracing::debug!("JioTV SSO token refresh discarded: the provider session changed");
            return;
        }
        match result {
            Ok(refreshed) => {
                let result = crate::login::save(
                    store,
                    &refreshed,
                    crate::login::Touch {
                        access: false,
                        sso: true,
                    },
                );
                apply_saved_credentials(tv, refreshed, result, "SSO token");
            }
            Err(e) => tracing::warn!("JioTV SSO token refresh failed: {e}"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use wiremock::matchers::method;
    use wiremock::{Mock, MockServer, ResponseTemplate};

    #[test]
    fn decodes_exp_from_a_jwt() {
        // header.payload.signature, payload = {"exp":1700000000}, unsigned
        // (a signature isn't needed since this only reads the claim).
        let payload =
            base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(br#"{"exp":1700000000}"#);
        let token = format!("eyJhbGciOiJIUzI1NiJ9.{payload}.sig");
        assert_eq!(jwt_exp(&token), Some(1700000000));
    }

    #[test]
    fn refresh_policy_matches_go() {
        let now = 1_000_000;
        assert!(should_refresh("", None, 7200, 600, now));
        assert!(should_refresh("opaque", None, 7200, 600, now));
        assert!(!should_refresh("opaque", Some(now - 60), 7200, 600, now));
        assert!(should_refresh("opaque", Some(now - 6700), 7200, 600, now));
    }

    #[test]
    fn non_jwt_token_has_no_exp() {
        assert_eq!(jwt_exp("not-a-jwt"), None);
    }

    fn refreshed(access: &str) -> crate::television::Credentials {
        crate::television::Credentials {
            sso_token: "sso".into(),
            crm: "crm".into(),
            unique_id: "unique".into(),
            access_token: access.into(),
            refresh_token: "refresh".into(),
        }
    }

    #[test]
    fn a_replaced_session_does_not_match_the_refresh_snapshot() {
        let expected = refreshed("access");
        assert!(session_matches(&Some(expected.clone()), &expected));
        let mut imported = refreshed("access");
        imported.access_token = "imported".into();
        assert!(!session_matches(&Some(imported), &expected));
        assert!(!session_matches(&None, &expected));
    }

    fn test_store() -> (tempfile::TempDir, crate::store::Store) {
        let dir = tempfile::tempdir().unwrap();
        let store = crate::store::Store::open(dir.path().to_str().unwrap()).unwrap();
        (dir, store)
    }

    /// Access-only credentials: an empty SSO token keeps each test to one refresh request.
    fn access_only(access: &str) -> crate::television::Credentials {
        crate::television::Credentials {
            sso_token: String::new(),
            crm: "synthetic-crm".into(),
            unique_id: "synthetic-unique".into(),
            access_token: access.into(),
            refresh_token: "synthetic-refresh".into(),
        }
    }

    async fn wait_for_request(server: &MockServer) {
        for _ in 0..400 {
            if !server.received_requests().await.unwrap().is_empty() {
                return;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        panic!("the mock refresh endpoint was not called");
    }

    #[tokio::test]
    async fn a_refresh_never_holds_the_provider_lock_across_its_network_request() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_json(serde_json::json!({"authToken": "refreshed-access"})),
            )
            .mount(&server)
            .await;
        let (_dir, store) = test_store();
        let store = Arc::new(store);
        let tv = Arc::new(crate::television::Television::with_device_id(
            reqwest::Client::new(),
            "test-device".to_string(),
        ));
        tv.set_credentials(access_only("old-access"));
        let client = crate::login::LoginClient::with_base(reqwest::Client::new(), &server.uri());

        // Another writer (a login import) holds the provider lock while the renewal runs.
        let guard = crate::provider_lock::acquire().await;
        let task = {
            let tv = tv.clone();
            let store = store.clone();
            tokio::spawn(async move { ensure_fresh_with(&tv, &store, &client).await })
        };
        // The request reaches the provider even though the lock is still held, so an import is
        // never blocked behind the full network timeout.
        wait_for_request(&server).await;
        drop(guard);
        task.await.unwrap();

        assert_eq!(
            crate::login::load(&store).unwrap().access_token,
            "refreshed-access"
        );
        assert_eq!(
            tv.creds.read().unwrap().as_ref().unwrap().access_token,
            "refreshed-access"
        );
    }

    #[tokio::test]
    async fn a_refresh_result_is_discarded_when_a_transfer_replaced_the_session() {
        check_replaced_session("imported-access").await;
    }

    #[tokio::test]
    async fn logout_and_reimport_of_identical_credentials_still_invalidates_old_refresh() {
        check_replaced_session("old-access").await;
    }

    async fn check_replaced_session(replacement: &str) {
        let started = Arc::new(tokio::sync::Notify::new());
        let release = Arc::new(tokio::sync::Notify::new());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let app = axum::Router::new().fallback(axum::routing::post({
            let started = started.clone();
            let release = release.clone();
            move || async move {
                started.notify_one();
                release.notified().await;
                axum::Json(serde_json::json!({"authToken": "stale-refreshed-access"}))
            }
        }));
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let (_dir, store) = test_store();
        let store = Arc::new(store);
        let tv = Arc::new(crate::television::Television::with_device_id(
            reqwest::Client::new(),
            "test-device".to_string(),
        ));
        tv.set_credentials(access_only("old-access"));
        let client = crate::login::LoginClient::with_base(reqwest::Client::new(), &base);

        let task = {
            let tv = tv.clone();
            let store = store.clone();
            tokio::spawn(async move { ensure_fresh_with(&tv, &store, &client).await })
        };
        tokio::time::timeout(Duration::from_secs(5), started.notified())
            .await
            .expect("refresh request did not enter the fixture");
        // A logout and reimport replace the session. The credential bytes may be identical.
        {
            let _provider_guard = crate::provider_lock::acquire().await;
            tv.clear_credentials();
            tv.set_credentials(access_only(replacement));
        }
        release.notify_one();
        tokio::time::timeout(Duration::from_secs(5), task)
            .await
            .expect("refresh did not finish after releasing the response")
            .unwrap();
        server.abort();

        // The newer session survives and the stale renewal is never written over it.
        assert!(crate::login::load(&store).is_none());
        assert_eq!(
            tv.creds.read().unwrap().as_ref().unwrap().access_token,
            replacement
        );
    }

    #[test]
    fn a_committed_refresh_save_is_adopted_in_memory() {
        let tv = crate::television::Television::new(reqwest::Client::new());
        apply_saved_credentials(
            &tv,
            refreshed("new-access"),
            Err(crate::store::StoreError::NotDurable(std::io::Error::other(
                "injected directory sync failure",
            ))),
            "access token",
        );
        assert_eq!(
            tv.creds.read().unwrap().as_ref().unwrap().access_token,
            "new-access"
        );
    }

    #[test]
    fn an_uncommitted_refresh_save_leaves_memory_on_the_previous_token() {
        let tv = crate::television::Television::new(reqwest::Client::new());
        tv.set_credentials(refreshed("old-access"));
        apply_saved_credentials(
            &tv,
            refreshed("new-access"),
            Err(crate::store::StoreError::Io(std::io::Error::other(
                "injected write failure",
            ))),
            "access token",
        );
        assert_eq!(
            tv.creds.read().unwrap().as_ref().unwrap().access_token,
            "old-access"
        );
    }
}
