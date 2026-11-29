//! Optional HTTPS listener (`serve --tls`).
//!
//! Browsers only expose EME (Widevine) and Web Crypto (AES-128 HLS) in a
//! secure context, so the browser UI needs HTTPS when it is reached over a
//! LAN address. IPTV clients keep using the plain HTTP listener, since
//! most of them reject self-signed certificates.
//!
//! The HTTPS listener serves exactly the same service as the HTTP one. Each
//! request that arrives over it is tagged with the [`Https`] extension so
//! generated links render `https://` (the scheme is never taken from a
//! client-supplied header).

use std::net::{IpAddr, SocketAddr};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use anyhow::{bail, Context};
use axum::body::Body;
use axum::http::Request;
use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine as _;
use hyper::body::Incoming;
use hyper::service::service_fn;
use hyper_util::rt::TokioIo;
use rustls::pki_types::pem::PemObject;
use rustls::pki_types::{CertificateDer, PrivateKeyDer};
use sha2::{Digest, Sha256};
use tokio::net::TcpListener;
use tokio::sync::watch;
use tokio_rustls::TlsAcceptor;
use tower::Service;

pub const DEFAULT_TLS_PORT: &str = "5443";
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
/// Identity record written beside a generated certificate.
const NAMES_FILE: &str = "names";

/// Request extension marking a request that arrived over TLS.
#[derive(Clone, Copy, Debug)]
pub struct Https;

/// A ready-to-serve TLS configuration plus the sanitized public certificate
/// and the leaf identity, all derived from the same successful load.
pub struct Material {
    pub config: Arc<rustls::ServerConfig>,
    /// Upper-case, colon-separated SHA-256 of the leaf certificate (DER).
    pub fingerprint: String,
    /// True when a new self-signed certificate was written by this call.
    pub generated: bool,
    /// Public certificate chain only; never contains private-key blocks.
    pub public_pem: Vec<u8>,
    pub identity: CertIdentity,
    /// Recorded identities for a generated certificate, when available.
    pub names: Option<Vec<String>>,
    /// Validity of a generated self-signed certificate.
    pub validity: Option<(String, String)>,
}

fn generated_validity() -> Option<(String, String)> {
    Some(("2020-01-01".to_string(), "9999-12-31".to_string()))
}

/// Resolves the certificate to serve.
///
/// * both `cert` and `key` given: use them (errors if unusable or mismatched);
/// * neither given: reuse `<data_dir>/tls/{cert,key}.pem`, creating a
///   self-signed pair when missing or unparsable;
/// * only one given: error.
pub fn load_or_create(
    cert: &str,
    key: &str,
    data_dir: &str,
    host: &str,
    extra: &[String],
) -> anyhow::Result<Material> {
    match (cert.is_empty(), key.is_empty()) {
        (false, false) => {
            let loaded = load(Path::new(cert), Path::new(key))
                .with_context(|| format!("loading --tls-cert {cert} / --tls-key {key}"))?;
            Ok(Material {
                config: loaded.config,
                fingerprint: loaded.identity.sha256.clone(),
                generated: false,
                public_pem: loaded.public_pem,
                identity: loaded.identity,
                names: None,
                validity: None,
            })
        }
        (true, true) => {
            let dir = PathBuf::from(data_dir).join("tls");
            let (cert_path, key_path) = (dir.join("cert.pem"), dir.join("key.pem"));
            if cert_path.exists() && key_path.exists() {
                match load(&cert_path, &key_path) {
                    Ok(loaded) => {
                        let names = read_names(&dir, &loaded.identity.sha256);
                        return Ok(Material {
                            config: loaded.config,
                            fingerprint: loaded.identity.sha256.clone(),
                            generated: false,
                            public_pem: loaded.public_pem,
                            identity: loaded.identity,
                            names,
                            validity: generated_validity(),
                        })
                    }
                    Err(e) => eprintln!(
                        "Warning: stored TLS certificate in {} is unusable ({e:#}); regenerating",
                        dir.display()
                    ),
                }
            }
            generate_self_signed(&cert_path, &key_path, &certificate_names(host, extra))?;
            let loaded = load(&cert_path, &key_path)
                .context("loading the freshly generated TLS certificate")?;
            let names = read_names(&dir, &loaded.identity.sha256);
            Ok(Material {
                config: loaded.config,
                fingerprint: loaded.identity.sha256.clone(),
                generated: true,
                public_pem: loaded.public_pem,
                identity: loaded.identity,
                names,
                validity: generated_validity(),
            })
        }
        _ => bail!("--tls-cert and --tls-key must be given together (or neither, for a self-signed certificate)"),
    }
}

struct Loaded {
    config: Arc<rustls::ServerConfig>,
    public_pem: Vec<u8>,
    identity: CertIdentity,
}

fn load(cert_path: &Path, key_path: &Path) -> anyhow::Result<Loaded> {
    let pem =
        std::fs::read(cert_path).with_context(|| format!("reading {}", cert_path.display()))?;
    let certs = parse_certificate_blocks(&pem);
    anyhow::ensure!(
        !certs.is_empty(),
        "no certificate in {}",
        cert_path.display()
    );
    let leaf = &certs[0];
    let identity = CertIdentity {
        sha256: fingerprint(leaf.as_ref()),
        sha1: sha1_thumbprint(leaf.as_ref()),
    };
    let public_pem = encode_certificates(&certs);
    let key = PrivateKeyDer::from_pem_file(key_path)
        .with_context(|| format!("reading the private key {}", key_path.display()))?;
    let mut config = rustls::ServerConfig::builder_with_provider(Arc::new(
        rustls::crypto::ring::default_provider(),
    ))
    .with_safe_default_protocol_versions()?
    .with_no_client_auth()
    .with_single_cert(certs, key)
    .context("the certificate and private key do not match or are unsupported")?;
    config.alpn_protocols = vec![b"http/1.1".to_vec()];
    Ok(Loaded {
        config: Arc::new(config),
        public_pem,
        identity,
    })
}

/// The single authoritative parser for certificate PEM data. It reads only
/// X.509 `CERTIFICATE` blocks, validates each with the existing TLS PEM
/// parser, and ignores every other block (private keys, requests, junk).
fn parse_certificate_blocks(pem: &[u8]) -> Vec<CertificateDer<'static>> {
    let text = String::from_utf8_lossy(pem);
    let mut blocks = Vec::new();
    let mut current: Option<String> = None;
    for raw in text.lines() {
        let line = raw.trim_end_matches('\r');
        let trimmed = line.trim();
        if trimmed == "-----BEGIN CERTIFICATE-----" {
            current = Some(String::from("-----BEGIN CERTIFICATE-----\n"));
        } else if trimmed == "-----END CERTIFICATE-----" {
            if let Some(mut block) = current.take() {
                block.push_str("-----END CERTIFICATE-----\n");
                if let Ok(cert) = CertificateDer::from_pem_slice(block.as_bytes()) {
                    blocks.push(cert.into_owned());
                }
            }
        } else if let Some(block) = current.as_mut() {
            block.push_str(line);
            block.push('\n');
        }
    }
    blocks
}

fn encode_certificates(certs: &[CertificateDer<'_>]) -> Vec<u8> {
    let mut out = String::new();
    for cert in certs {
        out.push_str("-----BEGIN CERTIFICATE-----\n");
        let encoded = BASE64.encode(cert.as_ref());
        for chunk in encoded.as_bytes().chunks(64) {
            out.push_str(std::str::from_utf8(chunk).expect("base64 is ASCII"));
            out.push('\n');
        }
        out.push_str("-----END CERTIFICATE-----\n");
    }
    out.into_bytes()
}

/// Extracts only the public X.509 certificate blocks from arbitrary PEM data
/// and re-encodes them in their original order. Private keys and unknown
/// blocks are never included.
pub fn public_certificate_pem(pem: &[u8]) -> anyhow::Result<Vec<u8>> {
    let certs = parse_certificate_blocks(pem);
    if certs.is_empty() {
        bail!("no certificate found in the supplied PEM");
    }
    Ok(encode_certificates(&certs))
}

pub fn fingerprint(der: &[u8]) -> String {
    Sha256::digest(der)
        .iter()
        .map(|b| format!("{b:02X}"))
        .collect::<Vec<_>>()
        .join(":")
}

/// Subject alternative names for the generated certificate: localhost, the
/// loopback addresses, the machine hostname, the private address of every
/// network interface (so a LAN bridge such as OpenWrt's `br-lan` is covered),
/// the primary outbound address of each family when it is private, `host`
/// when it is a concrete IP, and any explicitly configured extra names.
///
/// Wildcard bind addresses are never identities, and public addresses are
/// excluded so a WAN address is never baked into the certificate.
fn certificate_names(host: &str, extra: &[String]) -> Vec<String> {
    let mut raw: Vec<String> = vec!["localhost".into(), "127.0.0.1".into(), "::1".into()];
    let mut push = |s: String| {
        if !raw.contains(&s) {
            raw.push(s);
        }
    };
    if let Some(h) = hostname() {
        push(h);
    }
    for ip in private_candidate_ips() {
        push(ip.to_string());
    }
    if let Ok(ip) = host
        .trim_matches(|c| c == '[' || c == ']')
        .parse::<IpAddr>()
    {
        if !ip.is_unspecified() {
            push(ip.to_string());
        }
    }
    for name in extra {
        push(name.clone());
    }
    let mut out: Vec<String> = Vec::new();
    for name in raw {
        let canonical = canonical_name(&name);
        if !out.contains(&canonical) {
            out.push(canonical);
        }
    }
    out
}

/// Canonical form used for storage and comparison: an IP is normalised, a DNS
/// name is lower-cased.
fn canonical_name(name: &str) -> String {
    match name.trim().parse::<IpAddr>() {
        Ok(ip) => ip.to_string(),
        Err(_) => name.trim().to_ascii_lowercase(),
    }
}

/// Addresses a client could actually use to reach this machine: the private
/// IPv4 address of each interface, unique-local IPv6 addresses, and the
/// primary outbound address when it is private. Public addresses are dropped.
fn private_candidate_ips() -> Vec<IpAddr> {
    let mut ips = interface_ips();
    ips.retain(is_private_ip);
    ips.sort();
    ips.dedup();
    if ips.is_empty() {
        // Fallback for platforms without interface enumeration (e.g. Android):
        // the primary outbound address, only when it is private.
        ips.extend(
            [
                outbound_ip("0.0.0.0:0", "192.0.2.1:9"),
                outbound_ip("[::]:0", "[2001:db8::1]:9"),
            ]
            .into_iter()
            .flatten()
            .filter(is_private_ip),
        );
        ips.sort();
        ips.dedup();
    }
    ips
}

fn is_private_ip(ip: &IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => v4.is_private() || v4.is_loopback(),
        IpAddr::V6(v6) => v6.is_unique_local() || v6.is_loopback(),
    }
}

#[cfg(not(target_os = "android"))]
fn interface_ips() -> Vec<IpAddr> {
    if_addrs::get_if_addrs()
        .map(|list| {
            list.into_iter()
                .filter(|iface| !is_tunnel_like_interface(&iface.name))
                .map(|iface| iface.ip())
                .collect()
        })
        .unwrap_or_default()
}

/// Interfaces that carry VPN or WAN traffic rather than a LAN address clients
/// actually open the UI by; a certificate should not advertise those.
pub(crate) fn is_tunnel_like_interface(name: &str) -> bool {
    let name = name.to_ascii_lowercase();
    [
        "ppp",
        "wg",
        "tun",
        "utun",
        "tap",
        "ipsec",
        "wwan",
        "rmnet",
        "tailscale",
    ]
    .iter()
    .any(|prefix| name.starts_with(prefix))
}

#[cfg(target_os = "android")]
fn interface_ips() -> Vec<IpAddr> {
    // Android API 21 lacks getifaddrs, so interface enumeration is unavailable
    // there; the primary outbound address still seeds the identity set.
    Vec::new()
}

/// Parses and validates a comma-separated list of extra certificate
/// identities, returning the normalised, comma-joined form. Empty entries and
/// malformed names are rejected with an actionable error.
pub fn parse_extra_sans(raw: &str) -> anyhow::Result<String> {
    let raw = raw.trim();
    if raw.is_empty() {
        return Ok(String::new());
    }
    let mut names = Vec::new();
    for entry in raw.split(',') {
        let entry = entry.trim();
        if entry.is_empty() {
            anyhow::bail!("OPENSTREAM_TLS_EXTRA_SANS has an empty entry in {raw:?}");
        }
        match entry.parse::<IpAddr>() {
            Ok(ip) => names.push(ip.to_string()),
            Err(_) => {
                if !is_dns_name(entry) {
                    anyhow::bail!(
                        "OPENSTREAM_TLS_EXTRA_SANS entry {entry:?} is neither an IP address nor a DNS name"
                    );
                }
                names.push(entry.to_ascii_lowercase());
            }
        }
    }
    Ok(names.join(","))
}

/// The extra SAN names from a normalised `tls_extra_sans` value.
pub fn extra_sans(value: &str) -> Vec<String> {
    value
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .collect()
}

fn is_dns_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 253
        && name.split('.').all(|label| {
            !label.is_empty()
                && label.len() <= 63
                && label
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
                && !label.starts_with('-')
                && !label.ends_with('-')
        })
}

/// The local address the OS would use for outbound traffic. A connected UDP
/// socket sends nothing; it only selects a route.
fn outbound_ip(bind: &str, target: &str) -> Option<IpAddr> {
    let sock = std::net::UdpSocket::bind(bind).ok()?;
    sock.connect(target).ok()?;
    let ip = sock.local_addr().ok()?.ip();
    (!ip.is_loopback() && !ip.is_unspecified()).then_some(ip)
}

fn hostname() -> Option<String> {
    let raw = std::env::var("HOSTNAME")
        .ok()
        .or_else(|| std::fs::read_to_string("/proc/sys/kernel/hostname").ok())
        .or_else(|| std::fs::read_to_string("/etc/hostname").ok())
        .or_else(|| {
            let out = std::process::Command::new("hostname").output().ok()?;
            out.status
                .success()
                .then(|| String::from_utf8_lossy(&out.stdout).into_owned())
        })?;
    let h = raw.trim();
    let valid = !h.is_empty()
        && h.len() <= 253
        && h.chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '.');
    valid.then(|| h.to_string())
}

/// The certificate lives in the data directory and is reused on every start, so
/// it must never become invalid: not because the clock was wrong when it was
/// created (an RTC-less router can boot with a 1970 clock before NTP runs), and
/// not by expiring years later. It is valid from a fixed past date until the
/// last date X.509 can express, 9999-12-31 23:59:59 UTC, the conventional "no
/// expiry" value (RFC 5280, 4.1.2.5).
fn cert_validity() -> (time::OffsetDateTime, time::OffsetDateTime) {
    let start = time::Date::from_calendar_date(2020, time::Month::January, 1)
        .expect("valid calendar date")
        .midnight()
        .assume_utc();
    let end = time::Date::from_calendar_date(9999, time::Month::December, 31)
        .expect("valid calendar date")
        .with_hms(23, 59, 59)
        .expect("valid time")
        .assume_utc();
    (start, end)
}

fn generate_self_signed(cert_path: &Path, key_path: &Path, names: &[String]) -> anyhow::Result<()> {
    use rcgen::{CertificateParams, DnType, ExtendedKeyUsagePurpose, KeyPair, SanType};

    let mut sans = Vec::new();
    for n in names {
        match n.parse::<IpAddr>() {
            Ok(ip) => sans.push(SanType::IpAddress(ip)),
            Err(_) => {
                if let Ok(dns) = n.as_str().try_into() {
                    sans.push(SanType::DnsName(dns));
                }
            }
        }
    }
    let mut params = CertificateParams::new(Vec::<String>::new())?;
    params.subject_alt_names = sans;
    params
        .distinguished_name
        .push(DnType::CommonName, "OpenStream TV");
    params.extended_key_usages = vec![ExtendedKeyUsagePurpose::ServerAuth];
    let (not_before, not_after) = cert_validity();
    params.not_before = not_before;
    params.not_after = not_after;
    let key_pair = KeyPair::generate()?;
    let cert = params.self_signed(&key_pair)?;

    if let Some(dir) = cert_path.parent() {
        std::fs::create_dir_all(dir)?;
    }
    let dir = cert_path
        .parent()
        .map(Path::to_path_buf)
        .unwrap_or_else(|| PathBuf::from("."));
    let names_path = dir.join(NAMES_FILE);
    let key_pem = key_pair.serialize_pem();
    let cert_fingerprint = fingerprint(cert.der().as_ref());
    let cert_pem = cert.pem();
    let names_text = format!("sha256={cert_fingerprint}\n{}", names.join("\n"));
    // Publish key, certificate and identity record as one set so a failure
    // never leaves a new key beside an old certificate (or stale identities).
    write_artifacts(&[
        (key_path, key_pem.as_bytes()),
        (cert_path, cert_pem.as_bytes()),
        (&names_path, names_text.as_bytes()),
    ])?;
    Ok(())
}

/// Writes one file with 0600 permissions and fsyncs it, without renaming.
fn write_private_at(path: &Path, data: &[u8]) -> anyhow::Result<()> {
    use std::io::Write;
    let mut opts = std::fs::OpenOptions::new();
    opts.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut f = opts.open(path)?;
    f.write_all(data)?;
    f.sync_all()?;
    Ok(())
}

fn staged_path(target: &Path, tag: &str) -> PathBuf {
    let name = target
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("file");
    target.with_file_name(format!(".{name}.{tag}.{}", std::process::id()))
}

/// Publishes every `(target, bytes)` as one set: each new file is staged and
/// synced first, the previous files are moved aside, then the staged files are
/// renamed into place. Any failure restores the previous set, so a replacement
/// never leaves a mismatched key, certificate or identity record.
fn write_artifacts(items: &[(&Path, &[u8])]) -> anyhow::Result<()> {
    let count = items.len();
    let mut targets: Vec<PathBuf> = Vec::with_capacity(count);
    let mut temps: Vec<PathBuf> = Vec::with_capacity(count);
    let mut backups: Vec<PathBuf> = Vec::with_capacity(count);
    let mut had_old = vec![false; count];

    for (target, bytes) in items {
        let temp = staged_path(target, "new");
        if let Err(e) = write_private_at(&temp, bytes) {
            // The file may have been created (and partially written) before the
            // failure; remove it as well, not just earlier staged files.
            let _ = std::fs::remove_file(&temp);
            for t in &temps {
                let _ = std::fs::remove_file(t);
            }
            return Err(e).map_err(|e| anyhow::anyhow!("staging {}: {e}", target.display()));
        }
        temps.push(temp);
        backups.push(staged_path(target, "bak"));
        targets.push((*target).to_path_buf());
    }

    for i in 0..count {
        if targets[i].exists() {
            if let Err(e) = std::fs::rename(&targets[i], &backups[i]) {
                for j in 0..i {
                    if had_old[j] {
                        let _ = std::fs::rename(&backups[j], &targets[j]);
                    }
                }
                for t in &temps {
                    let _ = std::fs::remove_file(t);
                }
                return Err(anyhow::anyhow!("backing up {}: {e}", targets[i].display()));
            }
            had_old[i] = true;
        }
    }

    for (published, target) in targets.iter().enumerate() {
        if let Err(e) = std::fs::rename(&temps[published], target) {
            for done in &targets[..published] {
                let _ = std::fs::remove_file(done);
            }
            for (i, target) in targets.iter().enumerate() {
                if had_old[i] {
                    let _ = std::fs::rename(&backups[i], target);
                }
            }
            for t in temps.iter().skip(published) {
                let _ = std::fs::remove_file(t);
            }
            return Err(anyhow::anyhow!("publishing {}: {e}", target.display()));
        }
    }

    for i in 0..count {
        if had_old[i] {
            let _ = std::fs::remove_file(&backups[i]);
        }
    }
    Ok(())
}

async fn stopped(rx: &mut watch::Receiver<bool>) {
    let _ = rx.wait_for(|s| *s).await;
}

/// Accept loop for the HTTPS listener. `make_service` produces the per-
/// connection service (given the peer address and `https = true`); `shutdown`
/// flips to true on shutdown, after which no new connections are accepted and
/// in-flight ones are drained gracefully.
pub async fn serve<S, F>(
    listener: TcpListener,
    config: Arc<rustls::ServerConfig>,
    make_service: F,
    mut shutdown: watch::Receiver<bool>,
) where
    F: Fn(SocketAddr) -> S + Send + Sync + 'static,
    S: Service<
            Request<Body>,
            Response = axum::response::Response,
            Error = std::convert::Infallible,
        > + Clone
        + Send
        + 'static,
    S::Future: Send + 'static,
{
    let acceptor = TlsAcceptor::from(config);
    let make_service = Arc::new(make_service);
    let mut conns = tokio::task::JoinSet::new();
    loop {
        let (tcp, peer) = tokio::select! {
            r = listener.accept() => match r {
                Ok(v) => v,
                Err(e) => {
                    tracing::warn!("TLS accept failed: {e}");
                    tokio::time::sleep(Duration::from_millis(50)).await;
                    continue;
                }
            },
            _ = stopped(&mut shutdown) => break,
        };
        let acceptor = acceptor.clone();
        let make_service = make_service.clone();
        let mut shutdown = shutdown.clone();
        conns.spawn(async move {
            let tls = match tokio::time::timeout(HANDSHAKE_TIMEOUT, acceptor.accept(tcp)).await {
                Ok(Ok(s)) => s,
                Ok(Err(e)) => {
                    tracing::debug!("TLS handshake with {peer} failed: {e}");
                    return;
                }
                Err(_) => {
                    tracing::debug!("TLS handshake with {peer} timed out");
                    return;
                }
            };
            let svc = make_service(peer);
            let hyper_svc = service_fn(move |req: Request<Incoming>| {
                let mut svc = svc.clone();
                async move { svc.call(req.map(Body::new)).await }
            });
            let conn = hyper::server::conn::http1::Builder::new()
                .serve_connection(TokioIo::new(tls), hyper_svc)
                .with_upgrades();
            tokio::pin!(conn);
            let res = tokio::select! {
                r = conn.as_mut() => r,
                _ = stopped(&mut shutdown) => {
                    conn.as_mut().graceful_shutdown();
                    conn.await
                }
            };
            if let Err(e) = res {
                tracing::debug!("TLS connection from {peer} ended: {e}");
            }
        });
        // Reap finished connections so the set does not grow unbounded.
        while conns.try_join_next().is_some() {}
    }
    drop(listener);
    while conns.join_next().await.is_some() {}
}

/// The generated certificate's path inside a data directory.
pub fn generated_cert_path(data_dir: &str) -> PathBuf {
    generated_cert_dir(data_dir).join("cert.pem")
}

fn generated_cert_dir(data_dir: &str) -> PathBuf {
    PathBuf::from(data_dir).join("tls")
}

fn read_names(dir: &Path, expected_sha256: &str) -> Option<Vec<String>> {
    let text = std::fs::read_to_string(dir.join(NAMES_FILE)).ok()?;
    let mut lines = text.lines();
    let recorded = lines.next()?.strip_prefix("sha256=")?;
    if recorded != expected_sha256 {
        return None;
    }
    let names: Vec<String> = lines
        .map(str::trim)
        .filter(|l| !l.is_empty())
        .map(str::to_string)
        .collect();
    (!names.is_empty()).then_some(names)
}

/// Whether the generated certificate records `host` among its identities.
/// `None` when the certificate predates the identity record or the record does
/// not belong to the certificate on disk, so coverage cannot be verified.
pub fn generated_cert_covers(data_dir: &str, host: &str) -> Option<bool> {
    let expected = identity(&generated_cert_path(data_dir)).ok()?.sha256;
    let names = read_names(&generated_cert_dir(data_dir), &expected)?;
    Some(names_cover(&names, host))
}

/// The recorded identities only when they belong to the certificate with
/// `sha256`. Lets callers that already hold a fingerprint avoid mixing a
/// record from another generation.
pub fn names_for_certificate(data_dir: &str, sha256: &str) -> Option<Vec<String>> {
    read_names(&generated_cert_dir(data_dir), sha256)
}

/// Whether any recorded identity covers `host`, using the same canonical
/// comparison as generation.
pub fn names_cover(names: &[String], host: &str) -> bool {
    let want = canonical_name(host);
    names.iter().any(|n| canonical_name(n) == want)
}

/// Ensures a usable self-signed certificate exists and covers `host`, creating
/// or replacing the pair only when it is missing or unusable. A certificate
/// whose identities cannot be verified, or that does not cover `host`, is
/// reported with an actionable error rather than silently trusted.
pub fn ensure_generated_cert(
    data_dir: &str,
    host: &str,
    extra: &[String],
) -> anyhow::Result<PathBuf> {
    let dir = generated_cert_dir(data_dir);
    let (cert_path, key_path) = (dir.join("cert.pem"), dir.join("key.pem"));
    let pair_usable =
        cert_path.exists() && key_path.exists() && load(&cert_path, &key_path).is_ok();
    if !pair_usable {
        generate_self_signed(&cert_path, &key_path, &certificate_names(host, extra))?;
    }
    match generated_cert_covers(data_dir, host) {
        Some(true) => Ok(cert_path),
        Some(false) => bail!(
            "the certificate at {} does not cover {host}; run 'ost tls regenerate' to replace it, then trust again",
            cert_path.display()
        ),
        None => bail!(
            "cannot verify that the certificate at {} covers {host}; run 'ost tls regenerate' to record its identities, then trust again",
            cert_path.display()
        ),
    }
}

/// Generates (or replaces) the self-signed certificate and key for `data_dir`,
/// returning the certificate path. Each file is written via a temporary file
/// and rename, so a failure leaves an existing usable pair untouched.
pub fn regenerate(data_dir: &str, host: &str, extra: &[String]) -> anyhow::Result<PathBuf> {
    let dir = generated_cert_dir(data_dir);
    let (cert_path, key_path) = (dir.join("cert.pem"), dir.join("key.pem"));
    generate_self_signed(&cert_path, &key_path, &certificate_names(host, extra))?;
    Ok(cert_path)
}

/// A certificate's public identity, used to target removal at exactly one
/// certificate rather than by a shared display name.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CertIdentity {
    /// Upper-case, colon-separated SHA-256 of the DER certificate.
    pub sha256: String,
    /// Upper-case, colon-free SHA-1 thumbprint (Windows `certutil`).
    pub sha1: String,
}

impl CertIdentity {
    /// The NSS nickname: a human prefix plus a fingerprint suffix, so it is
    /// unique per certificate and removal cannot hit an unrelated one.
    pub fn nickname(&self) -> String {
        let compact: String = self.sha256.chars().filter(|c| *c != ':').take(16).collect();
        format!("OpenStream TV {compact}")
    }
}

/// The public identity (fingerprints) of the certificate in `path`.
pub fn identity(path: &Path) -> anyhow::Result<CertIdentity> {
    let der = cert_der_from_file(path)?;
    Ok(CertIdentity {
        sha256: fingerprint(&der),
        sha1: sha1_thumbprint(&der),
    })
}

/// The public identity of a certificate held in memory.
pub fn identity_from_pem(pem: &[u8]) -> anyhow::Result<CertIdentity> {
    let der = cert_der_from_pem(pem)?;
    Ok(CertIdentity {
        sha256: fingerprint(&der),
        sha1: sha1_thumbprint(&der),
    })
}

/// The certificate actually loaded by the running HTTPS listener, captured at
/// startup. The onboarding endpoints use it so they describe what clients are
/// served, even when the files have since been regenerated.
#[derive(Clone, Debug)]
pub struct ServedTls {
    /// Sanitized public certificate chain; never contains private-key blocks.
    pub pem: Vec<u8>,
    pub identity: CertIdentity,
    pub names: Option<Vec<String>>,
    pub generated: bool,
    pub validity: Option<(String, String)>,
}

fn cert_der_from_file(path: &Path) -> anyhow::Result<Vec<u8>> {
    let pem =
        std::fs::read(path).with_context(|| format!("reading certificate {}", path.display()))?;
    first_certificate(&pem)
        .map(|cert| cert.as_ref().to_vec())
        .with_context(|| format!("no certificate in {}", path.display()))
}

fn first_certificate(pem: &[u8]) -> anyhow::Result<CertificateDer<'static>> {
    parse_certificate_blocks(pem)
        .into_iter()
        .next()
        .context("no certificate in PEM data")
}

fn cert_der_from_pem(pem: &[u8]) -> anyhow::Result<Vec<u8>> {
    first_certificate(pem).map(|cert| cert.as_ref().to_vec())
}

fn sha1_thumbprint(der: &[u8]) -> String {
    use sha1::{Digest, Sha1};
    Sha1::digest(der)
        .iter()
        .map(|b| format!("{b:02X}"))
        .collect()
}

/// Operating systems whose trust store this command can change.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TrustOs {
    Macos,
    Windows,
    Linux,
}

impl TrustOs {
    pub fn current() -> TrustOs {
        if cfg!(target_os = "macos") {
            TrustOs::Macos
        } else if cfg!(target_os = "windows") {
            TrustOs::Windows
        } else {
            TrustOs::Linux
        }
    }
}

/// A program and arguments for a trust change, kept as data so the
/// platform-specific shape is testable without touching a real keychain.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CommandSpec {
    pub program: String,
    pub args: Vec<String>,
}

impl CommandSpec {
    pub fn run(&self) -> anyhow::Result<()> {
        let status = std::process::Command::new(&self.program)
            .args(&self.args)
            .status()
            .with_context(|| {
                format!(
                    "running `{}` (not found, or its package is not installed)",
                    self.program
                )
            })?;
        if !status.success() {
            bail!("`{}` exited with {status}", self.program);
        }
        Ok(())
    }

    /// Like [`run`], but captures stderr so callers can classify a failure
    /// (for example, a certificate that is absent from one store during
    /// removal) and keep going through the remaining stores.
    pub fn run_captured(&self) -> anyhow::Result<()> {
        let output = std::process::Command::new(&self.program)
            .args(&self.args)
            .output();
        let output = match output {
            Ok(output) => output,
            // A launch failure is not evidence that the certificate is absent.
            Err(e) => bail!("launch failed: `{}`: {e}", self.program),
        };
        if output.status.success() {
            return Ok(());
        }
        let stderr = String::from_utf8_lossy(&output.stderr);
        let stderr = stderr.trim();
        if stderr.is_empty() {
            bail!(
                "command failed: `{}` exited with {}",
                self.program,
                output.status
            );
        }
        bail!(
            "command failed: `{}` exited with {}: {stderr}",
            self.program,
            output.status
        );
    }
}

fn macos_login_keychain(home: &Path) -> String {
    let dir = home.join("Library").join("Keychains");
    let modern = dir.join("login.keychain-db");
    if modern.exists() {
        return modern.display().to_string();
    }
    let legacy = dir.join("login.keychain");
    if legacy.exists() {
        return legacy.display().to_string();
    }
    modern.display().to_string()
}

/// The NSS database Chromium reads: the legacy path when it already exists,
/// otherwise the current default.
fn chromium_nss_db(home: &Path) -> PathBuf {
    let legacy = home.join(".pki").join("nssdb");
    if legacy.exists() {
        return legacy;
    }
    home.join(".local").join("share").join("pki").join("nssdb")
}

/// Firefox stores certificates per profile in `cert9.db`, not in the shared
/// NSS database, so each profile directory is targeted separately.
fn firefox_nss_dbs(home: &Path) -> Vec<PathBuf> {
    let root = home.join(".mozilla").join("firefox");
    let mut dbs = Vec::new();
    if let Ok(entries) = std::fs::read_dir(&root) {
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() && path.join("cert9.db").exists() {
                dbs.push(path);
            }
        }
    }
    dbs.sort();
    dbs.dedup();
    dbs
}

/// Every NSS database to update on Linux, deduplicated. Always includes at
/// least the Chromium default so a fresh install has a target.
fn linux_nss_dbs(home: &Path) -> Vec<PathBuf> {
    let mut dbs = vec![chromium_nss_db(home)];
    dbs.extend(firefox_nss_dbs(home));
    dbs.sort();
    dbs.dedup();
    dbs
}

fn nss_spec(path: &Path) -> String {
    format!("sql:{}", path.display())
}

/// The native commands that make `cert` trusted for the current user: the
/// login keychain on macOS, the user Root store on Windows, and every per-user
/// NSS database (Chromium and each Firefox profile) on Linux.
pub fn trust_commands(
    os: TrustOs,
    cert: &Path,
    identity: &CertIdentity,
    home: &Path,
) -> Vec<CommandSpec> {
    let cert = cert.display().to_string();
    match os {
        TrustOs::Macos => vec![CommandSpec {
            program: "security".into(),
            args: vec![
                "add-trusted-cert".into(),
                "-r".into(),
                "trustRoot".into(),
                "-k".into(),
                macos_login_keychain(home),
                cert,
            ],
        }],
        TrustOs::Windows => vec![CommandSpec {
            program: "certutil".into(),
            args: vec!["-addstore".into(), "-user".into(), "Root".into(), cert],
        }],
        TrustOs::Linux => linux_nss_dbs(home)
            .into_iter()
            .map(|db| CommandSpec {
                program: "certutil".into(),
                args: vec![
                    "-d".into(),
                    nss_spec(&db),
                    "-A".into(),
                    "-t".into(),
                    "C,,".into(),
                    "-n".into(),
                    identity.nickname(),
                    "-i".into(),
                    cert.clone(),
                ],
            })
            .collect(),
    }
}

/// The reverse of [`trust_commands`], matching the certificate by its unique
/// fingerprint rather than by a shared display name.
pub fn untrust_commands(
    os: TrustOs,
    cert: &Path,
    identity: &CertIdentity,
    home: &Path,
) -> Vec<CommandSpec> {
    let cert = cert.display().to_string();
    match os {
        TrustOs::Macos => vec![CommandSpec {
            program: "security".into(),
            args: vec!["remove-trusted-cert".into(), cert],
        }],
        TrustOs::Windows => vec![CommandSpec {
            program: "certutil".into(),
            args: vec![
                "-delstore".into(),
                "-user".into(),
                "Root".into(),
                identity.sha1.clone(),
            ],
        }],
        TrustOs::Linux => linux_nss_dbs(home)
            .into_iter()
            // Only existing databases can hold a certificate; the Chromium
            // default is always listed even when it has never been created.
            .filter(|db| db.exists())
            .map(|db| CommandSpec {
                program: "certutil".into(),
                args: vec![
                    "-d".into(),
                    nss_spec(&db),
                    "-D".into(),
                    "-n".into(),
                    identity.nickname(),
                ],
            })
            .collect(),
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn certificate_never_becomes_invalid_from_clock_or_age() {
        let (from, to) = cert_validity();
        // Valid from before any plausible real or wrongly-set "now" (not 1970).
        assert_eq!(from.year(), 2020);
        // And until the last date X.509 can express.
        assert_eq!(to.year(), 9999);
        assert_eq!((to.month(), to.day()), (time::Month::December, 31));
        assert!(to > from);
    }

    use super::*;

    fn data_dir() -> tempfile::TempDir {
        tempfile::tempdir().unwrap()
    }

    #[test]
    fn generates_persists_and_reuses_a_self_signed_cert() {
        let dir = data_dir();
        let d = dir.path().to_str().unwrap();
        let a = load_or_create("", "", d, "192.168.1.50", &[]).unwrap();
        assert!(a.generated);
        let cert = dir.path().join("tls/cert.pem");
        let key = dir.path().join("tls/key.pem");
        assert!(cert.exists() && key.exists());
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::metadata(&key).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
        }
        assert_eq!(a.fingerprint.split(':').count(), 32);

        let b = load_or_create("", "", d, "192.168.1.50", &[]).unwrap();
        assert!(!b.generated);
        assert_eq!(a.fingerprint, b.fingerprint);
    }

    #[test]
    fn regenerates_when_stored_cert_is_unparsable() {
        let dir = data_dir();
        let d = dir.path().to_str().unwrap();
        let a = load_or_create("", "", d, "localhost", &[]).unwrap();
        std::fs::write(dir.path().join("tls/cert.pem"), "garbage").unwrap();
        let b = load_or_create("", "", d, "localhost", &[]).unwrap();
        assert!(b.generated);
        assert_ne!(a.fingerprint, b.fingerprint);
    }

    #[test]
    fn explicit_pair_is_used_and_mismatch_or_partial_is_an_error() {
        let one = data_dir();
        let two = data_dir();
        load_or_create("", "", one.path().to_str().unwrap(), "localhost", &[]).unwrap();
        load_or_create("", "", two.path().to_str().unwrap(), "localhost", &[]).unwrap();
        let (c1, k1) = (
            one.path().join("tls/cert.pem"),
            one.path().join("tls/key.pem"),
        );
        let k2 = two.path().join("tls/key.pem");
        let (c1s, k1s, k2s) = (
            c1.to_str().unwrap(),
            k1.to_str().unwrap(),
            k2.to_str().unwrap(),
        );

        let ok = load_or_create(c1s, k1s, "/nonexistent", "localhost", &[]).unwrap();
        assert!(!ok.generated);
        assert!(load_or_create(c1s, k2s, "/nonexistent", "localhost", &[]).is_err());

        let err = load_or_create(c1s, "", "/nonexistent", "localhost", &[])
            .err()
            .unwrap();
        assert!(err.to_string().contains("must be given together"));
        let err = load_or_create("", k1s, "/nonexistent", "localhost", &[])
            .err()
            .unwrap();
        assert!(err.to_string().contains("must be given together"));
    }

    #[test]
    fn names_include_loopback_host_and_extra_sans() {
        let extra = extra_sans("openstream.home.arpa,192.168.9.9");
        let n = certificate_names("10.1.2.3", &extra);
        for want in [
            "localhost",
            "127.0.0.1",
            "::1",
            "10.1.2.3",
            "192.168.9.9",
            "openstream.home.arpa",
        ] {
            assert!(n.iter().any(|x| x == want), "missing {want}");
        }
        // Wildcard bind addresses are never identities.
        assert!(!certificate_names("[::]", &[]).iter().any(|x| x == "::"));
        assert!(!certificate_names("0.0.0.0", &[])
            .iter()
            .any(|x| x == "0.0.0.0"));
    }

    #[test]
    fn extra_sans_are_validated_and_normalised() {
        assert_eq!(parse_extra_sans("").unwrap(), "");
        assert_eq!(
            parse_extra_sans(" 192.168.1.1 , NAS.Home ").unwrap(),
            "192.168.1.1,nas.home"
        );
        assert!(parse_extra_sans("192.168.1.1,").is_err());
        assert!(parse_extra_sans("bad name").is_err());
        assert!(parse_extra_sans("http://x").is_err());
    }

    #[test]
    fn coverage_is_unknown_without_a_record() {
        let dir = data_dir();
        let d = dir.path().to_str().unwrap();
        assert_eq!(generated_cert_covers(d, "localhost"), None);
        load_or_create("", "", d, "localhost", &[]).unwrap();
        assert_eq!(generated_cert_covers(d, "localhost"), Some(true));
        assert_eq!(generated_cert_covers(d, "203.0.113.77"), Some(false));
    }

    #[test]
    fn ensure_generated_cert_refuses_to_trust_an_uncovered_host() {
        let dir = data_dir();
        let d = dir.path().to_str().unwrap();
        let first = ensure_generated_cert(d, "localhost", &[]).unwrap();
        assert!(first.exists());
        let stamp = std::fs::metadata(&first).unwrap().modified().unwrap();
        let again = ensure_generated_cert(d, "localhost", &[]).unwrap();
        assert_eq!(first, again);
        assert_eq!(
            stamp,
            std::fs::metadata(&again).unwrap().modified().unwrap(),
            "an existing covering certificate must not be rewritten"
        );

        let err = ensure_generated_cert(d, "203.0.113.7", &[]).unwrap_err();
        assert!(err.to_string().contains("does not cover"), "{err}");
    }

    #[test]
    fn ensure_generated_cert_recovers_a_broken_pair() {
        let dir = data_dir();
        let d = dir.path().to_str().unwrap();
        let first = ensure_generated_cert(d, "localhost", &[]).unwrap();
        std::fs::write(dir.path().join("tls/key.pem"), "broken").unwrap();
        let again = ensure_generated_cert(d, "localhost", &[]).unwrap();
        assert_eq!(first, again);
        assert_eq!(generated_cert_covers(d, "localhost"), Some(true));
    }

    #[test]
    fn regenerate_replaces_the_recorded_identities() {
        let dir = data_dir();
        let d = dir.path().to_str().unwrap();
        ensure_generated_cert(d, "localhost", &[]).unwrap();
        regenerate(d, "10.1.2.3", &extra_sans("nas.home")).unwrap();
        assert_eq!(generated_cert_covers(d, "10.1.2.3"), Some(true));
        assert_eq!(generated_cert_covers(d, "nas.home"), Some(true));
    }

    #[test]
    fn identity_is_stable_and_drives_the_nss_nickname() {
        let dir = data_dir();
        let d = dir.path().to_str().unwrap();
        load_or_create("", "", d, "localhost", &[]).unwrap();
        let cert = dir.path().join("tls/cert.pem");
        let one = identity(&cert).unwrap();
        let two = identity(&cert).unwrap();
        assert_eq!(one, two);
        assert_eq!(one.sha256.split(':').count(), 32);
        assert_eq!(one.sha1.len(), 40);
        assert!(one.nickname().starts_with("OpenStream TV "));
    }

    #[test]
    fn macos_trust_targets_the_login_keychain_and_stays_reversible() {
        let home = Path::new("/Users/example");
        let cert = Path::new("/data/tls/cert.pem");
        let id = CertIdentity {
            sha256: "AA:BB".into(),
            sha1: "CC".into(),
        };
        let trust = trust_commands(TrustOs::Macos, cert, &id, home);
        assert_eq!(trust.len(), 1);
        assert_eq!(trust[0].program, "security");
        assert_eq!(trust[0].args[0], "add-trusted-cert");
        assert!(trust[0].args.contains(&"-r".to_string()));
        assert!(trust[0]
            .args
            .iter()
            .any(|arg| Path::new(arg).ends_with("Library/Keychains/login.keychain-db")));
        assert!(Path::new(trust[0].args.last().unwrap()).ends_with("tls/cert.pem"));

        let untrust = untrust_commands(TrustOs::Macos, cert, &id, home);
        assert_eq!(untrust.len(), 1);
        assert_eq!(untrust[0].program, "security");
        assert_eq!(untrust[0].args[0], "remove-trusted-cert");
        assert!(Path::new(&untrust[0].args[1]).ends_with("tls/cert.pem"));
    }

    #[test]
    fn windows_trust_uses_the_user_root_store_and_thumbprint() {
        let id = CertIdentity {
            sha256: "AA".into(),
            sha1: "DEADBEEF".into(),
        };
        let trust = trust_commands(
            TrustOs::Windows,
            Path::new(r"C:\data\tls\cert.pem"),
            &id,
            Path::new(r"C:\Users\example"),
        );
        assert_eq!(trust.len(), 1);
        assert_eq!(trust[0].program, "certutil");
        assert_eq!(trust[0].args[0], "-addstore");
        assert!(trust[0].args.contains(&"-user".to_string()));
        assert!(trust[0].args.contains(&"Root".to_string()));
        assert_eq!(trust[0].args.last().unwrap(), r"C:\data\tls\cert.pem");

        let untrust = untrust_commands(TrustOs::Windows, Path::new("x"), &id, Path::new("y"));
        assert!(untrust[0].args.contains(&"DEADBEEF".to_string()));
    }

    #[test]
    fn linux_trust_covers_chromium_and_each_firefox_profile() {
        let home = tempfile::tempdir().unwrap();
        let home_path = home.path();
        std::fs::create_dir_all(home_path.join(".pki/nssdb")).unwrap();
        for profile in ["a.default", "b.dev"] {
            let dir = home_path.join(".mozilla/firefox").join(profile);
            std::fs::create_dir_all(&dir).unwrap();
            std::fs::write(dir.join("cert9.db"), b"").unwrap();
        }
        let id = CertIdentity {
            sha256: "ABCD:EF".into(),
            sha1: "FF".into(),
        };
        let dbs = linux_nss_dbs(home_path);
        assert!(dbs.contains(&home_path.join(".pki/nssdb")));
        assert!(dbs.contains(&home_path.join(".mozilla/firefox/a.default")));
        assert!(dbs.contains(&home_path.join(".mozilla/firefox/b.dev")));

        let trust = trust_commands(TrustOs::Linux, Path::new("/d/cert.pem"), &id, home_path);
        assert_eq!(trust.len(), dbs.len());
        for spec in &trust {
            assert!(spec.args.contains(&id.nickname()));
        }
        let untrust = untrust_commands(TrustOs::Linux, Path::new("/d/cert.pem"), &id, home_path);
        assert_eq!(untrust.len(), dbs.len());
        for spec in &untrust {
            assert!(spec.args.contains(&"-D".to_string()));
        }
    }

    #[test]
    fn tunnel_and_wan_interfaces_are_not_identities() {
        for name in [
            "pppoe-wan",
            "wgexit",
            "tun0",
            "utun3",
            "tailscale0",
            "wwan0",
        ] {
            assert!(is_tunnel_like_interface(name), "{name}");
        }
        for name in ["br-lan", "eth0", "en0", "wlan0", "lan"] {
            assert!(!is_tunnel_like_interface(name), "{name}");
        }
    }

    #[test]
    fn a_failed_regeneration_preserves_the_existing_certificate() {
        let dir = data_dir();
        let d = dir.path().to_str().unwrap();
        ensure_generated_cert(d, "localhost", &[]).unwrap();
        let tls_dir = dir.path().join("tls");
        let cert = tls_dir.join("cert.pem");
        let key = tls_dir.join("key.pem");
        let before_cert = std::fs::read(&cert).unwrap();
        let before_key = std::fs::read(&key).unwrap();
        // A directory at the first staged path makes staging fail
        // deterministically, even when the runner can write the directory.
        let blocker = staged_path(&key, "new");
        std::fs::create_dir_all(&blocker).unwrap();
        assert!(
            regenerate(d, "localhost", &[]).is_err(),
            "staging must fail when the staged path cannot be written"
        );
        std::fs::remove_dir_all(&blocker).unwrap();
        assert_eq!(std::fs::read(&cert).unwrap(), before_cert);
        assert_eq!(std::fs::read(&key).unwrap(), before_key);
        assert_eq!(generated_cert_covers(d, "localhost"), Some(true));
    }

    #[test]
    fn chromium_db_falls_back_to_the_new_default() {
        let home = tempfile::tempdir().unwrap();
        assert_eq!(
            chromium_nss_db(home.path()),
            home.path().join(".local/share/pki/nssdb")
        );
        std::fs::create_dir_all(home.path().join(".pki/nssdb")).unwrap();
        assert_eq!(chromium_nss_db(home.path()), home.path().join(".pki/nssdb"));
    }

    fn der_blocks(pem: &[u8]) -> Vec<Vec<u8>> {
        parse_certificate_blocks(pem)
            .into_iter()
            .map(|cert| cert.as_ref().to_vec())
            .collect()
    }

    fn generated_pair(dir: &Path) -> (Vec<u8>, Vec<u8>) {
        load_or_create("", "", dir.to_str().unwrap(), "localhost", &[]).unwrap();
        (
            std::fs::read(dir.join("tls/cert.pem")).unwrap(),
            std::fs::read(dir.join("tls/key.pem")).unwrap(),
        )
    }

    #[test]
    fn public_certificate_extraction_keeps_only_the_chain_in_order() {
        let a = data_dir();
        let b = data_dir();
        let (ca, _) = generated_pair(a.path());
        let (cb, _) = generated_pair(b.path());
        let (_, key) = generated_pair(a.path());
        let mut combined = ca.clone();
        combined.push(b'\n');
        combined.extend_from_slice(&cb);
        combined.push(b'\n');
        combined.extend_from_slice(&key);

        let public = public_certificate_pem(&combined).unwrap();
        let got = der_blocks(&public);
        let want: Vec<Vec<u8>> = der_blocks(&ca).into_iter().chain(der_blocks(&cb)).collect();
        assert_eq!(got, want, "chain order and contents must be preserved");
        assert!(!String::from_utf8_lossy(&public).contains("PRIVATE KEY"));
    }

    #[test]
    fn public_certificate_extraction_drops_every_non_certificate_block() {
        let dir = data_dir();
        let (cert, _) = generated_pair(dir.path());
        let mut input = cert.clone();
        for label in [
            "PRIVATE KEY",
            "RSA PRIVATE KEY",
            "EC PRIVATE KEY",
            "ENCRYPTED PRIVATE KEY",
            "OPENSSH PRIVATE KEY",
            "CERTIFICATE REQUEST",
            "UNKNOWN BLOCK",
        ] {
            input.extend_from_slice(
                format!("\n-----BEGIN {label}-----\nQUJDRA==\n-----END {label}-----\n").as_bytes(),
            );
        }
        let public = String::from_utf8(public_certificate_pem(&input).unwrap()).unwrap();
        assert_eq!(public.matches("BEGIN CERTIFICATE").count(), 1);
        for label in [
            "PRIVATE KEY",
            "RSA PRIVATE KEY",
            "EC PRIVATE KEY",
            "OPENSSH",
            "REQUEST",
            "UNKNOWN",
        ] {
            assert!(!public.contains(label), "leaked {label}");
        }
    }

    #[test]
    fn public_certificate_extraction_fails_safely() {
        assert!(public_certificate_pem(b"").is_err());
        assert!(public_certificate_pem(b"not a pem").is_err());
        assert!(public_certificate_pem(
            b"-----BEGIN PRIVATE KEY-----\nQUJD\n-----END PRIVATE KEY-----\n"
        )
        .is_err());
        assert!(public_certificate_pem(
            b"-----BEGIN CERTIFICATE-----\n!!!\n-----END CERTIFICATE-----\n"
        )
        .is_err());
    }

    #[test]
    fn combined_pem_loads_and_keeps_the_leaf_identity() {
        let dir = data_dir();
        let (cert, key) = generated_pair(dir.path());
        let mut combined = cert.clone();
        combined.push(b'\n');
        combined.extend_from_slice(&key);
        let path = dir.path().join("combined.pem");
        std::fs::write(&path, &combined).unwrap();
        let path = path.to_str().unwrap();

        let material = load_or_create(path, path, "/nonexistent", "localhost", &[]).unwrap();
        assert!(!material.generated);
        let public = String::from_utf8(material.public_pem.clone()).unwrap();
        assert!(!public.contains("PRIVATE KEY"));
        assert_eq!(
            material.fingerprint,
            identity(Path::new(path)).unwrap().sha256
        );
        assert_eq!(
            public_certificate_pem(&material.public_pem).unwrap(),
            material.public_pem,
            "sanitized material must be stable"
        );
    }

    #[test]
    fn recorded_identities_must_match_the_certificate() {
        let dir = data_dir();
        let d = dir.path().to_str().unwrap();
        load_or_create("", "", d, "localhost", &[]).unwrap();
        std::fs::write(
            dir.path().join("tls/names"),
            "sha256=DEADBEEF\nbogus.example\n",
        )
        .unwrap();
        let sha = identity(&generated_cert_path(d)).unwrap().sha256;
        assert_eq!(names_for_certificate(d, &sha), None);
        assert_eq!(generated_cert_covers(d, "bogus.example"), None);
        assert_eq!(generated_cert_covers(d, "localhost"), None);
    }

    #[test]
    fn generated_material_public_pem_has_the_leaf_fingerprint() {
        let dir = data_dir();
        let (cert, _) = generated_pair(dir.path());
        let material =
            load_or_create("", "", dir.path().to_str().unwrap(), "localhost", &[]).unwrap();
        let public = public_certificate_pem(&cert).unwrap();
        assert_eq!(der_blocks(&public), der_blocks(&material.public_pem));
        assert_eq!(
            identity_from_pem(&material.public_pem).unwrap().sha256,
            material.fingerprint
        );
    }
}
