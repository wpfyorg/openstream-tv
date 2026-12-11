---
title: Move a Provider Login Between Installations
description: Export and import a still-valid JioTV or JioTV+ login with one encrypted, versioned file shared by the Android app and the Rust server.
category: Account Setup
keywords: [provider login, transfer, export, import, encrypted, JioTV, JioTV+, Android]
---

# Move a provider login between installations

OpenStream TV can move a still-valid **JioTV** or **JioTV+** login from one of your installations to another without asking for another OTP, **when the provider accepts the transferred session**. The file is encrypted with a passphrase you choose. It is not a settings backup and it does not carry channels, profiles, preferences or the admin password.

Settings locations:

- Android TV, Fire TV and phone: **Settings › Providers & guide › Import/export provider logins**.
- Rust server web UI: **Settings › Move provider login**.
- Rust server CLI: there is no command-line passphrase option. A passphrase in an argument would be visible to other processes and shell history.

## Server-to-server first

Copying an entire data directory between two OpenStream TV servers can work, but it also carries host settings, the admin password hash, the playlist access key, session secret, device identity, TLS material and every provider. The portable transfer deliberately does **not** do that. A server-to-server transfer exports only the JioTV and JioTV+ token fields, and the receiving server keeps its own configuration, access key, admin session, device identity and active-provider choice.

Use **Settings › Move provider login** on the source server, choose the signed-in providers and a passphrase or six-digit PIN, then use the same card on the destination server to preview and import. The destination must not already have a saved login for a selected provider: imports never overwrite a working session. Sign out of that provider on the destination first if you intend to replace it deliberately. The regression test `api_transfer::tests::server_to_server_transfer_moves_only_provider_sessions` seeds two servers with different access keys, admin password hashes, session secrets, device records, host origins and preferences, and proves only the provider sessions move; `an_existing_destination_login_is_never_overwritten` covers the refusal. A real copied data directory or user file is never requested or inspected by the test suite.

### Where provider state lives

- **Configuration** (`config.toml` and `OPENSTREAM_*` / legacy `JIOTV_*` environment): host, ports, TLS, public origin, feature switches, path prefix and similar runtime settings. None of this is in a transfer file.
- **Runtime store** (`store_v4.toml`, the `Store` type): the admin password hash, `access_key`, `session_secret`, the JioTV `deviceId`, `active_provider`, learned playback maps and the provider credentials.
- **JioTV** uses the store keys `ssoToken`, `crm`, `uniqueId`, `accessToken`, `refreshToken` plus refresh timestamps. Only the five token/account fields are portable; the timestamps and device id are not.
- **JioTV+** stores its JSON under `extras_credentials` and its device identity under `extras_device` in the same runtime store. Only the credential JSON's portable fields are exported; `extras_device` and its `androidId`/model fields are not.
- **Android** stores provider sessions separately in the app-private `provider_sessions.bin`, encrypted with an AndroidKeyStore key. That file and key are never exported; the shared transfer format is the only interchange.

The transfer file is therefore provider-session state only. It is not a settings backup, not a data-directory copy, and not a way to move the source server's identity or access URLs.

## Supported transfer matrix

| Direction | JioTV | JioTV+ | Other providers |
| --- | --- | --- | --- |
| Android → Rust server | Supported | Supported | Not supported |
| Rust server → Android | Supported | Supported | Not supported |
| Android → Android | Supported | Supported | Not supported |
| Rust server → Rust server | Supported | Supported | Not supported |

A provider entry is offered only when its stored session is complete and not known to be expired. Device identity is never exported and never accepted:

- JioTV exports `ssoToken`, `accessToken`, `refreshToken`, `crm` and `uniqueId`. It never exports `deviceId` or the refresh timestamps.
- JioTV+ exports `ssoToken`, `authToken`, `refreshToken`, `number`, `subscriberId`, `unique`, `userId`. It never exports `deviceAndroidId`, `deviceModel`, `deviceManufacturer` or `deviceOsVersion`.

On Android, **Signed in** means a login is saved, not necessarily that it can be exported. **Export a login** checks local storage again and lists a reason for each unavailable provider. If a login has expired, try playing a channel from that provider, then reopen Export. If required data is missing or incompatible and you can sign in again, open that provider on the source installation, choose **Sign out**, then **Sign in**. A storage read error is different: retry discovery rather than signing out. Opening Export does not contact the provider or write to the saved logins. If saved data is unreadable, the provider screen may temporarily show you as signed out because the app cannot use that login.

The importer binds the transferred tokens to **its own** installation identity and then uses the provider's ordinary refresh/validation path. A provider may reject a session issued to another installation, revoke it, or find that the account's current entitlements differ. In that case the normal sign-in and entitlement checks still apply; the transfer does not bypass OTP, device binding, revocations or subscriptions. Expired, revoked, incomplete, device-bound and entitlement-incompatible sessions are never treated as newly authorized.

## The encrypted file format (version 1)

The file is a fixed binary header followed by one AES-256-GCM ciphertext. The header is the GCM additional authenticated data, so changing the version, KDF/AEAD identifiers, work factor, salt or nonce makes decryption fail instead of reading an older or different format.

| Offset | Size | Field |
| --- | ---: | --- |
| 0 | 8 | Magic `OSTVXFER` |
| 8 | 1 | Format version: `1` |
| 9 | 1 | KDF: `1` = PBKDF2-HMAC-SHA256 |
| 10 | 1 | AEAD: `1` = AES-256-GCM |
| 11 | 1 | Reserved flags: `0` |
| 12 | 4 | KDF iterations, big-endian: `600000` |
| 16 | 1 | Salt length: `32` |
| 17 | 32 | Random salt |
| 49 | 1 | Nonce length: `12` |
| 50 | 12 | Random nonce |
| 62 | 4 | Ciphertext length (including the 16-byte GCM tag), big-endian |
| 66 | n | Ciphertext and tag |

- KDF: PBKDF2-HMAC-SHA256, 600,000 iterations, 32-byte key, 32-byte salt.
- AEAD: AES-256-GCM, 96-bit nonce, 128-bit tag.
- Additional authenticated data: bytes `0..65` of the header.
- File bounds: at least 82 bytes and at most 256 KiB. The ciphertext length must equal the remaining bytes exactly.
- The importer checks every bound and the fixed parameters **before** running the KDF.
- A different salt and nonce are generated for every export. Only the interoperability fixtures use fixed values.

The authenticated plaintext is compact, canonical JSON. Values are restricted to printable ASCII (0x20–0x7E, excluding `"` and `\`), which keeps header-bearing tokens safe and makes the encoding deterministic across Kotlin and Rust:

```json
{"format":"openstream-provider-login-transfer","version":1,"exportedAt":1700000000,"sessions":[{"provider":"jiotv","issuedAt":1700000000000,"expiresAt":1900000000000,"credentials":{"accessToken":"...","crm":"...","refreshToken":"...","ssoToken":"...","uniqueId":"..."}}]}
```

Limits enforced on decode: at most 8 sessions, at most 16 credential entries per session, at most 4,096 bytes per value, duplicate providers refused, unknown fields refused, unknown providers refused, and sessions must contain every field the importer's provider calls need. Timestamps must be non-negative and no later than year 9999. The importer also requires the plaintext to be byte-for-byte the canonical encoding above, which rejects duplicate keys, comments, single quotes, unquoted keys, extra whitespace and trailing data even where a platform JSON parser would be lenient. Invalid UTF-8 is rejected rather than replaced.

### Interoperability fixtures

Committed deterministic vectors live in `tests/fixtures/provider-login-transfer/`:

- `v1-rust-to-android.ostv`: both providers, exported at `1700000000`, salt bytes `00..1f`, nonce bytes `a0..ab`.
- `v1-android-to-rust.ostv`: JioTV only, exported at `1700000100`, salt bytes `10..2f`, nonce bytes `b0..bb`.

Synthetic passphrase: `correct horse battery staple 2026`; the PIN vector uses `000123`. Every credential is synthetic. Both the Rust and Android tests decrypt each vector and re-encrypt the canonical plaintext with the same fixed parameters; byte equality proves both encoders agree, so the vectors cover both directions and leading zeros.

Regenerate the vectors with:

```sh
cargo test login_transfer::tests::write_interop_fixture -- --ignored
```

## Authorization and transport rules

The Rust endpoints are stricter than the ordinary admin API:

- They require a valid admin session. A playlist access key (`/k/<key>/...`) cannot export or import provider logins.
- They are refused when the server runs without an admin password (`disable_auth`).
- They require **direct listener TLS** or an actual loopback peer talking to a loopback `Host`. A public `Host`, `Forwarded`/`X-Forwarded-Proto`, `public_origin` or tunnel origin is not proof of TLS. The guard rejects known forwarding headers and then checks listener TLS or the loopback conditions, but listener TLS only confirms encryption on the connection to OpenStream TV; it cannot distinguish an intermediary that presents the same request metadata as a direct connection. Reverse-proxy and tunnel deployments are therefore unsupported for provider login transfer until an explicit trusted-proxy indicator exists.
- Mutations require the same-origin `X-OpenStream-CSRF: 1` header, `Sec-Fetch-Site` must not be `cross-site`, and the media type must be `application/json` (parameters such as `charset` are allowed). A cross-site form cannot send the custom header, and the server sends no CORS permission. The admin cookie is `HttpOnly` and `SameSite=Strict`.
- The admin, transport, CSRF and media-type checks run **before** the JSON body is read, so an unauthenticated or cleartext request never allocates a passphrase or ciphertext body. Every failure carries `Cache-Control: no-store`.
- The canonical `Origin` is compared as a parsed URL origin (case and default ports normalised), not as raw text.
- The endpoints live under `POST /api/provider-login-transfer/{export,preview,import}`. PINs and passphrases travel only in the JSON body, never in a URL or query string.
- Expensive PBKDF2 work is limited to two simultaneous operations; extra requests are refused with `429` before a blocking task is spawned. The passphrase is capped at 1,024 UTF-8 bytes before the KDF.

The web UI also fails closed: it requires `/api/auth/state` to confirm an authenticated, password-protected admin session with no playlist key presented, and it refuses to send a passphrase unless the page is actually `https:` or plain HTTP on an exact loopback host **and** `window.isSecureContext` is true. A browser policy that marks a non-loopback HTTP origin as trustworthy therefore still cannot make a transfer POST.

On a phone the Android path uses the platform document picker first; on a television it uses the same TV-safe in-app `StorageBrowser` used by profile pictures as the default, restricted to `.ostv` files, because some STBs expose Music Player/Gallery as document handlers but no usable file picker. Phones also keep **Browse local files** visible beside the system picker, so a resolver that opens a non-file stub or immediately cancels cannot lock the user out. It writes only ciphertext to the chosen document or file, reads at most 256 KiB, keeps the passphrase in memory only, and clears it after the operation. There is no plaintext temporary file and no background upload. The fallback lists the normal storage roots when the app already has storage access, otherwise only app-owned folders, and never sends the user to the all-files permission screen. On scoped storage the app-owned staging folder is `Android/data/org.wpfy.openstreamtv/files/OwnTV`; a supported copy can be placed there and selected from the fallback. Ciphertext and the import preview survive a configuration change in the view model; the passphrase does not, so the person may need to re-enter it. An export picker already launched is not opened a second time after rotation, and cancelling the system save picker writes nothing. If the device has no system save picker, choose **Save in app folder** to save the already-encrypted file under `Android/data/org.wpfy.openstreamtv/files/OwnTV/`. The app shows the filename only after a confirmed save. Each save uses a new filename; it never overwrites a previous export or requests broader storage access.

## Atomicity and preview

- Export is an explicit provider selection. If any selected provider is signed out, expired or incomplete, the export fails instead of writing a partial file.
- Import first decrypts and validates the whole file, then shows a provider-only preview. Expired entries are shown disabled; an existing saved login is shown disabled and is **never overwritten**. It never displays tokens or account identifiers.
- Importing a mixed bundle can select only the still-valid, non-existing entries; an expired or existing entry in the same file does not block a valid sibling.
- Confirming an import writes every selected session in **one** store write. Invalid data, a wrong passphrase, tampering, an unsupported provider, an expired session, an existing destination login or a selected provider missing from the file all leave every stored session unchanged.
- The destination provider must be enabled. A JioTV+ import on a server with that provider disabled is refused instead of persisting unusable credentials.
- On Android, `ProviderSessionManager.importSessions` performs one repository write. A refused write is reconciled with storage and nothing partial is published; a rejected import is shown as an error and the preview is retained for a safe retry.
- Android gives document reads 15 seconds and saves 20 seconds, plus up to 3 seconds for cleanup. It asks the stream to close on cancellation or timeout and ignores late results. At most two reads and one write may be in flight. A provider that remains blocked keeps its slot until it returns or the app restarts; a timed-out destination may contain a partial encrypted file and is not reported as saved.
- JioTV+ transfer discovery, status, preview and export accept the legacy `tvplus_credentials` key but read it without writing. The normal runtime loader migrates that key only with a compare-and-swap under the store lock, so a logout that removes both keys cannot be undone by a read that started earlier.
- Web and Android previews carry a monotonic generation. Choosing another file, clearing the workflow, switching mode, or starting a newer preview invalidates older replies; a stale response is discarded instead of publishing metadata for a file that is no longer selected. Android also refreshes exportable candidates whenever the page is reopened and clears a pending save export on an actual exit, while a rotation keeps it for the same workflow.
- The import's absence check and its write are one `Store::set_many_if_absent` transaction: a login or refresh that lands after the preview makes the import a conflict instead of being overwritten. The store-level regression covers a predecessor session and an empty value.
- Import never rewrites an explicit stored provider preference. If no preference was stored, the server's ordinary first-available selection applies; the effective product is reported separately from `preferredProduct`.
- Imports and credential commits share a writer lock. A JioTV or JioTV+ token renewal requests its new token outside that lock and saves it only if the same session is still current. An older renewal cannot replace an imported login. An interactive provider sign-in can still replace a session after it succeeds.
- If the store has already replaced the file but could not confirm directory durability, the importer still adopts the committed snapshot and reports `saved but not durable`; it does not pretend the old state is still in memory. The HTTP error carries `committed: true` and `code: "not_durable"` so the UI can distinguish this attempt from a later status read that might describe another login. The web UI shows a durability warning only for that structured result, clears the form only on a 2xx or structured commit, and keeps the file and PIN/passphrase with an outcome-unknown message after a timeout or lost response.

## Threat model and non-goals

The PIN or passphrase protects the file at rest, but anyone who has both the file and the secret can use the transferred logins until the provider expires or revokes them. A six-digit PIN is easier to guess offline than a long passphrase, so keep the export private. Rust, Kotlin and the web UI use the same contract: exactly six ASCII digits, or at least 12 Unicode scalar values, at most 1,024 UTF-8 bytes, not only ASCII digits, and not entirely Unicode White_Space. The PIN/passphrase is never stored, logged, put in telemetry, put in a frontend storage key, or placed in a URL or command argument.

Secret lifetime is deliberately bounded where the platform allows it: Rust uses `Zeroizing` keys/plaintext/passphrase buffers, preallocates canonical output, and writes the derived key into a caller-owned zeroizing buffer; Android clears passphrase `CharArray`s, plaintext byte arrays, canonical comparison buffers and derived key bytes on success and early failure; the web and Android document pickers receive ciphertext only. Some copies cannot be reliably wiped: `serde_json`/`org.json`/JVM `String`/`JSONObject` values, browser strings, and transport-owned request-body copies are outside the handler's control. Those residual copies are acknowledged rather than claimed safe. The server authorizes the request before reading the body, caps it, and limits concurrent KDF work with permits held by the blocking job itself.

The format does not:

- copy OS or Keystore device keys, device identifiers, or another app's credentials;
- impersonate the exporting device or make a provider accept a session it would otherwise reject;
- bypass OTP, device binding, provider revocation, subscription entitlement checks or upstream security;
- export the admin password, playlist key, TLS private key, profiles, preferences or channels;
- automatically transfer, upload, sync or retry in the background;
- change an explicit stored provider preference, merge accounts, or synthesize a session for a provider that is not signed in;
- claim compatibility for Fastway, Airtel Xstream, Tata Play, PlayboxTV, VZY or iptv-org. Those providers are rejected as unsupported.

A recipient who should no longer have access cannot be stopped by deleting the file alone. Deleting the transfer file stops nothing that has already been imported. Signing out of JioTV or JioTV+ only clears local state and does not revoke a copied provider login; revoke the session at the provider or wait for it to expire. Rotating the transfer passphrase protects only future exports. A recipient who already has a copy and its passphrase can keep using it until the provider revokes or expires it.

## Test commands

Focused Rust:

```sh
cargo test login_transfer::
cargo test login_transfer::tests::committed_pin_vector_round_trips_with_a_leading_zero
cargo test login_transfer::tests::six_ascii_digits_are_accepted_as_a_pin
cargo test api_transfer::
cargo test api_transfer::tests::server_to_server_transfer_moves_only_provider_sessions
cargo test api_transfer::tests::transport_needs_tls_or_a_real_loopback_peer
cargo test api_transfer::tests::an_existing_destination_login_is_never_overwritten
cargo test api_transfer::tests::a_cancelled_kdf_job_keeps_its_permit_until_the_job_returns
cargo test api_transfer::tests::importing_an_inactive_provider_preserves_active_playback_context
cargo test api_transfer::tests::a_disabled_provider_is_blocked_in_preview
cargo test api_transfer::tests::a_committed_but_not_durable_import_adopts_the_store_and_reports_it
cargo test api_transfer::tests::a_committed_but_not_durable_error_is_machine_readable
cargo test api_transfer::tests::importing_jiotv_plus_drops_the_previous_account_catalogue
cargo test api_transfer::tests::incomplete_credentials_are_not_offered_or_exported
cargo test api::tests::status_does_not_offer_transfer_for_disabled_extras
cargo test extras_state::tests::token_refresh_rechecks_credentials_after_waiting_for_the_provider_lock
cargo test extras_state::tests::a_committed_refresh_save_keeps_the_new_credentials_in_memory
cargo test extras_state::tests::verifying_the_same_account_persists_a_refresh_token_only_change
cargo test api_transfer::tests::an_older_legacy_state_exports_without_migrating_or_reading_a_logged_out_session
cargo test api::tests::status_reads_legacy_extras_without_migrating_or_resurrecting_it
cargo test store::tests::a_legacy_migration_does_not_resurrect_a_logged_out_record
cargo test login::tests::a_committed_clear_reports_durability_but_removes_the_login
cargo test api::tests::a_committed_jiotv_logout_clears_runtime_and_reports_durability
cargo test store::tests::conditional
cargo test server::tests::provider_transfer
```

Rust matrix:

```sh
cargo test
cargo test --no-default-features --features slim
cargo clippy --all-targets -- -D warnings
cargo clippy --all-targets --no-default-features --features slim -- -D warnings
```

Web UI:

```sh
cd web/ui
npm ci
npm test
npm run build
```

Browser/server regression (synthetic local servers and headless Chrome; no provider or real data):

```sh
cargo build
sh scripts/tests/provider-transfer-browser-test.sh
```

It covers a normal import, an explicit committed-but-not-durable response, and a lost response after the server committed, and asserts the form is retained only for the unknown outcome.

Android (debug; no device or live provider is used):

```sh
cd android
# macOS example; use your installed SDK and JDK paths on Linux/Windows.
export ANDROID_HOME="$HOME/Library/Android/sdk"
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
./gradlew :app:testStandardDebugUnitTest
./gradlew :app:assembleStandardDebug
python3 tools/i18n/check_hardcoded_strings.py verify --bootstrap
python3 tools/i18n/check_number_locale.py
python3 tools/i18n/check_text_overflow.py
```
