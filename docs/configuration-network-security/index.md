---
title: Network Access, Ports and HTTPS
description: Make the OpenStream TV web interface reachable and protect streams and account access.
category: Configuration
keywords: [host, port 5001, TLS 5443, public, LAN, authentication, security, DRM]
---

# Network Access, Ports and HTTPS

By default OpenStream TV listens on `localhost:5001` so only the server can connect. A TV or phone on your home network needs an address the TV can reach.

## Open the web interface on your network

1. Find your server's private LAN address (for example, `192.168.1.20`).
2. Start `ost serve --host 0.0.0.0 --port 5001` on a trusted network.
3. On another device on the same LAN, visit `http://192.168.1.20:5001/` with **your own server address**.
4. Sign in with your admin password. Ensure any local firewall permits only the devices you intend.

When the listener is bound to an IPv4 wildcard such as `0.0.0.0`, the server also prints a **LAN playlist** URL for each detected private IPv4 address. The option `--public` sets the bind host to `[::]`, which is broader than “allow my TV” and can behave differently across operating systems. Avoid router port-forwarding for this service.

## HTTPS and protected browser playback

Run `ost serve --tls` to add HTTPS on port **5443** while retaining the HTTP IPTV listener on **5001**. Browsers may require a secure origin for DRM/Widevine or encrypted media APIs.

OpenStream TV keeps **one persistent self-signed server certificate** — not a CA — in the data directory as `tls/cert.pem` with its private key `tls/key.pem`. It is reused across restarts and replaced only by `ost tls regenerate`, or when it is missing or unusable. The server loads the certificate at startup, so after `ost tls regenerate` restart it; the listener and the onboarding endpoints keep describing the certificate they loaded until then. On the server itself, `http://localhost:5001/` is already a secure context, so it stays on HTTP and needs no certificate.

### Regenerating the certificate

`ost tls regenerate` produces a new certificate identity and SHA-256 fingerprint. Trust in the previous certificate does not carry over:

1. Restart OpenStream so the listener loads the replacement certificate.
2. Export or download the new public certificate: `ost tls export --output openstream.crt`, or the **Download certificate** link on the HTTPS onboarding card.
3. Verify its fingerprint independently with `ost tls info` over a trusted channel such as SSH.
4. Trust the new certificate on every viewing device that relied on the old one: `ost tls trust --cert openstream.crt` where the `ost` binary is available, or import the file into that device's OS or browser trust store.
5. Remove the previous trust entry where appropriate, for example in Keychain Access or with `ost tls untrust --cert` pointing at the previous certificate file if you still have it.

Trusting a certificate is a one-time step for that specific certificate, not for the lifetime of the installation. A replacement certificate must be trusted again, and an old trust entry does not protect the new one.

For another device, copy the server's **public** certificate there and trust it once. On the server run `ost tls export --output openstream.crt`, copy **only** `openstream.crt` (never `key.pem`) to the device, then run `ost tls trust --cert openstream.crt` on that device, or import the file into its OS or browser trust store. Running a plain `ost tls trust` on a different machine is wrong: it trusts that machine's own generated certificate, not the server's. `ost tls untrust` removes a trust entry matched by fingerprint and leaves the certificate and key files in place. Trust applies only where you install it; Android TV and some iOS/iPadOS setups cannot directly trust a self-signed server certificate, and clicking through a browser warning does not create a valid secure context. Where that matters, prefer a publicly trusted certificate (`--tls-cert`/`--tls-key`), a trusted hostname certificate with local DNS, a Cloudflare Tunnel, or an HTTPS-terminating reverse proxy. Never disable browser security.

The certificate covers `localhost`, `127.0.0.1`, `::1`, the host name, the private IPv4 addresses of the LAN interfaces (including OpenWrt `br-lan`), unique-local IPv6, the concrete bind IP and any configured extras. Public/WAN addresses and wildcard binds (`0.0.0.0`, `::`) are excluded, and VPN/WAN-like interfaces (`ppp*`, `wg*`, `tun*`, `utun*`, `tap*`, `ipsec*`, `wwan*`, `rmnet*`, `tailscale*`) are skipped. Add more names with `tls_extra_sans` (`OPENSTREAM_TLS_EXTRA_SANS`), for example a Docker host IP; it applies on generate/regenerate.

Redirecting non-localhost browser navigations from HTTP to HTTPS is **opt-in** through `redirect_http_to_https` (`OPENSTREAM_REDIRECT_HTTP_TO_HTTPS`), off by default so an untrusted certificate never locks a device out of the HTTP onboarding page. Localhost is never redirected. A request is not redirected only when its `Host` matches the configured `public_origin`; a reverse proxy must forward the public `Host` header, or the request is redirected to the internal TLS port. Only browser navigations are redirected; IPTV playlist, API and stream clients, which are not navigations, keep using HTTP. `--tls-cert`/`--tls-key` supply your own server certificate and key; they are separate from `ost tls trust --cert`, which only adds a certificate to a trust store. Supplying certificate flags alone, without `--tls`, has no effect.

When you open **Settings → IPTV playlist**, the UI offers plain-HTTP playlist/EPG links when accessed over OpenStream TV's HTTPS listener because some IPTV players do not trust a self-signed certificate.

## Cloudflare HTTPS tunnel or reverse proxy

If Cloudflare or another trusted proxy accepts HTTPS and forwards HTTP to port 5001, set the public hostname explicitly:

```sh
OPENSTREAM_PUBLIC_ORIGIN=https://tv.example.com ost serve --host 127.0.0.1 --port 5001
```

Only requests whose `Host` matches `tv.example.com` then receive HTTPS links in the playlist, EPG, live-stream and DRM license URLs. Requests from LAN clients (for example `192.168.1.20:5001`) continue to receive HTTP links; the direct TLS listener also retains its own HTTPS origin. The server ignores client-supplied `Forwarded` and `X-Forwarded-*` headers for URL generation. The proxy must pass the public hostname in `Host` and protect access to the local HTTP listener. Because the proxy terminates HTTPS, those requests reach OpenStream over HTTP with the public Host while the browser is already on HTTPS; with a direct `--tls` listener they are **not** redirected to `<public-host>:5443`, and external HTTPS termination does not require local TLS.

Run `ost tunnel setup --domain example.com --subdomain tv --port 5001` with a scoped `CLOUDFLARE_API_TOKEN` to create a managed tunnel and save its connector token and public origin privately. Grant the token **Zone Read**, **DNS Edit**, and **Cloudflare Tunnel Edit** for the intended zone/account. Then start `ost serve --host 127.0.0.1 --port 5001 --tunnel --tunnel-saved` (use the port you supplied during setup). Quick tunnels started with `--tunnel --tunnel-quick` discover their temporary HTTPS origin automatically. For a manually created named tunnel using `--tunnel-token` or `OPENSTREAM_TUNNEL_TOKEN`, set `OPENSTREAM_PUBLIC_ORIGIN` yourself. A configured origin takes precedence over the discovered tunnel hostname.

## Account and playlist security

- Keep `disable_auth = false` and `disable_url_encryption = false`.
- Store your server data directory privately. It contains sessions, login tokens and access keys.
- Never paste an `/k/<key>/...` playlist URL into public forums, screenshots or issue reports.
- **Make a new key** in Settings invalidates old IPTV links on all clients; update those clients afterwards.
- An admin password change signs other browser sessions out.
- Sign out of the web interface when using a shared browser.

The access key protects the key-scoped playlist and stream routes such as `/k/<key>/...`; it is not a blanket password for every HTTP path. Browser administration uses its own session/password checks, and the server also has intentionally public bootstrap/static/auth endpoints. Do not describe the access key as protecting the entire server.

Fastway has an additional upstream transport limitation: its provider API and configured PallyCon license endpoint are plain `http://` URLs. Enabling HTTPS on your local OpenStream TV listener does not encrypt those upstream Fastway hops. See [Fastway account setup](../account-fastway/index.md) and [Fastway troubleshooting](../troubleshooting-fastway/index.md).

For config values, see [Configuration Reference](../configuration-reference/index.md); for lost access, see [troubleshooting](../troubleshooting/index.md).
