---
title: Fix DRM and Widevine Playback Errors
description: Diagnose browser secure-context, Widevine and protected-stream license errors.
category: Troubleshooting
keywords: [DRM, Widevine, Shaka, DASH, license, encrypted media, secure connection]
---

# Fix DRM and Widevine Playback Errors

## Symptoms
A protected channel displays **Protected playback unavailable**, asks for a secure connection, or fails to obtain a media license.

## Possible causes
The page is on LAN HTTP, the browser or device lacks a working Widevine Content Decryption Module, the provider denied the license, the account lacks subscription rights, or the server cannot reach its provider.

## Diagnosis
1. Check the browser address and whether the page shows a certificate warning. A plain LAN IP starting with `http://` may prevent encrypted playback, while localhost is treated specially; an `https://` page whose certificate is not trusted is also not a valid secure context for DRM.
2. Open the same OpenStream TV server via configured HTTPS, then retry the channel.
3. Try a non-protected channel and another protected channel, if both are available to your account.
4. Note the player error and browser/device version. Check **Settings** account status and the server's timestamped logs.

## Solution
1. On your trusted LAN, run the server with `ost serve --host 0.0.0.0 --tls` or configure the equivalent TLS-enabled service.
2. Browse to `https://<server-address>:5443/`. The generated self-signed certificate must be trusted on that device. On the server run `ost tls export --output openstream.crt`, copy **only** `openstream.crt` (never `key.pem`) to the device, then run `ost tls trust --cert openstream.crt` there, or import the file into its OS or browser trust store. Clicking through a browser warning does not create a valid secure context. For routine shared access, prefer a publicly trusted certificate (`--tls-cert`/`--tls-key`), a trusted hostname certificate with local DNS, or HTTPS terminated at a tunnel or reverse proxy.
3. Use a browser/device with a working Widevine implementation and an account that can access the channel. A successful API capability check alone does not prove usable DRM playback.
4. If the provider refused the stream or license, retry later or choose permitted content.

## Verification
On the same browser and secure origin, confirm that the protected-player warning disappears and the stream actually plays. Compare with an ordinary channel to isolate the issue.

## Further help
Share the exact displayed error, browser/device version, HTTPS status, and redacted logs. Do **not** share license responses, session tokens, encrypted stream URLs, or try to bypass DRM. For HLS and DASH specifics, read [protected playback troubleshooting](../troubleshooting-protected-playback/index.md).
