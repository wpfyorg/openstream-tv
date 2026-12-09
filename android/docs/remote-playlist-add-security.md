# Remote playlist entry: security assessment and available alternative

## Decision

Do not expose the existing LAN companion page as a Settings playlist-add option until its transport and upload controls can be verified from the companion implementation. This checkout consumes `tv.own.owntv:core` as a pinned Maven artifact; the companion server source is not present here. The app-facing API exposes a listener start/stop, QR/address/PIN state and a submitted payload, but that surface alone does not prove TLS, browser trust validation, request-size limits, single-use pairing, or bounded listener lifetime. A PIN does not protect credentials sent over an unverified plain-HTTP LAN connection.

The existing `RemoteSetupScreen` is kept separate from the paired-phone keyboard shortcut. The latter only opens the M3U form and starts no listener. Do not route that shortcut through the companion page or describe it as remote upload.

## Safe available workflow

In **Settings → Playlists → Add a source → Add playlist**, enter the playlist details on the TV, or choose an M3U file through the form's local-storage browser. An optional EPG address can be entered in the same form; then review the values on TV and choose **Start import**. This avoids transmitting playlist credentials through a new LAN endpoint. The chooser now calls out the local M3U-file route.

## Parity limits

This is not parity with the requested phone workflow: it does not provide a TV QR/address, optional New PIN, phone-side form submission of playlist plus EPG, or a remote-to-TV review handoff. URL-based sources still require entering the URL on TV (the separately labeled paired-phone keyboard shortcut may help where the TV/remote supports it). Local-file import covers M3U files only; it does not remotely upload arbitrary files or create a new encrypted pairing protocol.

## Requirements before enabling remote submission

Review and test the exact companion-core implementation and browser page. Require authenticated HTTPS with verified browser trust (not a self-signed warning users are asked to bypass), a high-entropy single-use pairing secret with rate limiting, bounded request bodies and upload types, listener binding limited to trusted interfaces, short expiry plus explicit cancellation, profile-scoped staged data, and a TV review/confirmation before import. Ensure secrets are not placed in URLs/QR query strings or logs. An optional user PIN must only add protection, not replace transport security. Add offline tests for expiry, replay, cancellation, profile changes, malformed/oversized submissions, and the exact import handoff. Until those are satisfied, no new remote-add entry should be shown.

## Verification boundary

This assessment used only checked-out source and local dependency metadata; no endpoint, device, screenshot, network request, or Gradle build was used. Companion-core implementation details and the proposed workflow have not been runtime-verified.
