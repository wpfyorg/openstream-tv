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

/// Request extension marking a request that arrived over TLS.
#[derive(Clone, Copy, Debug)]
pub struct Https;

/// A ready-to-serve TLS configuration plus the leaf certificate fingerprint.
pub struct Material {
    pub config: Arc<rustls::ServerConfig>,
    /// Upper-case, colon-separated SHA-256 of the leaf certificate (DER).
    pub fingerprint: String,
    /// True when a new self-signed certificate was written by this call.
    pub generated: bool,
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
) -> anyhow::Result<Material> {
    match (cert.is_empty(), key.is_empty()) {
        (false, false) => {
            let (config, fingerprint) = load(Path::new(cert), Path::new(key))
                .with_context(|| format!("loading --tls-cert {cert} / --tls-key {key}"))?;
            Ok(Material {
                config,
                fingerprint,
                generated: false,
            })
        }
        (true, true) => {
            let dir = PathBuf::from(data_dir).join("tls");
            let (cert_path, key_path) = (dir.join("cert.pem"), dir.join("key.pem"));
            if cert_path.exists() && key_path.exists() {
                match load(&cert_path, &key_path) {
                    Ok((config, fingerprint)) => {
                        return Ok(Material {
                            config,
                            fingerprint,
                            generated: false,
                        })
                    }
                    Err(e) => eprintln!(
                        "Warning: stored TLS certificate in {} is unusable ({e:#}); regenerating",
                        dir.display()
                    ),
                }
            }
            generate_self_signed(&cert_path, &key_path, &certificate_names(host))?;
            let (config, fingerprint) = load(&cert_path, &key_path)
                .context("loading the freshly generated TLS certificate")?;
            Ok(Material {
                config,
                fingerprint,
                generated: true,
            })
        }
        _ => bail!("--tls-cert and --tls-key must be given together (or neither, for a self-signed certificate)"),
    }
}

fn load(cert_path: &Path, key_path: &Path) -> anyhow::Result<(Arc<rustls::ServerConfig>, String)> {
    let certs = CertificateDer::pem_file_iter(cert_path)
        .with_context(|| format!("reading {}", cert_path.display()))?
        .collect::<Result<Vec<_>, _>>()
        .with_context(|| format!("parsing {}", cert_path.display()))?;
    let leaf = certs
        .first()
        .with_context(|| format!("no certificate in {}", cert_path.display()))?;
    let fingerprint = fingerprint(leaf.as_ref());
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
    Ok((Arc::new(config), fingerprint))
}

pub fn fingerprint(der: &[u8]) -> String {
    Sha256::digest(der)
        .iter()
        .map(|b| format!("{b:02X}"))
        .collect::<Vec<_>>()
        .join(":")
}

/// Subject alternative names for the generated certificate: localhost, the
/// loopback addresses, the machine hostname, the primary outbound local
/// address of each IP family, and `--host` when it is a concrete IP.
/// (Other interfaces are not enumerated; supply `--tls-cert/--tls-key` for
/// a certificate covering additional names.)
fn certificate_names(host: &str) -> Vec<String> {
    let mut names: Vec<String> = vec!["localhost".into(), "127.0.0.1".into(), "::1".into()];
    let mut push = |s: String| {
        if !names.contains(&s) {
            names.push(s);
        }
    };
    if let Some(h) = hostname() {
        push(h);
    }
    for ip in [
        outbound_ip("0.0.0.0:0", "192.0.2.1:9"),
        outbound_ip("[::]:0", "[2001:db8::1]:9"),
    ]
    .into_iter()
    .flatten()
    {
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
    names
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
    write_private(key_path, key_pair.serialize_pem().as_bytes())?;
    write_private(cert_path, cert.pem().as_bytes())?;
    Ok(())
}

/// Writes via a temp file + rename; mode 0600 on unix.
fn write_private(path: &Path, data: &[u8]) -> anyhow::Result<()> {
    use std::io::Write;
    let tmp = path.with_extension("pem.tmp");
    let mut opts = std::fs::OpenOptions::new();
    opts.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut f = opts.open(&tmp)?;
    f.write_all(data)?;
    f.sync_all()?;
    std::fs::rename(&tmp, path)?;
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
    PathBuf::from(data_dir).join("tls").join("cert.pem")
}

/// Creates the self-signed certificate if the data directory has none yet and
/// returns its path. `host` seeds the subject alternative names exactly as
/// `serve --tls` would, so a certificate trusted here matches what the server
/// later loads instead of regenerating.
pub fn ensure_generated_cert(data_dir: &str, host: &str) -> anyhow::Result<PathBuf> {
    let dir = PathBuf::from(data_dir).join("tls");
    let (cert_path, key_path) = (dir.join("cert.pem"), dir.join("key.pem"));
    if !(cert_path.exists() && key_path.exists()) {
        generate_self_signed(&cert_path, &key_path, &certificate_names(host))?;
    }
    Ok(cert_path)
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
}

const CERT_COMMON_NAME: &str = "OpenStream TV";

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

fn nss_db(home: &Path) -> String {
    format!("sql:{}", home.join(".pki").join("nssdb").display())
}

/// The native command that makes the generated certificate trusted for the
/// current user: the login keychain on macOS, the user Root store on Windows,
/// and the per-user NSS database Chromium/Firefox read on Linux.
pub fn trust_command(os: TrustOs, cert: &Path, home: &Path) -> CommandSpec {
    let cert = cert.display().to_string();
    match os {
        TrustOs::Macos => CommandSpec {
            program: "security".into(),
            args: vec![
                "add-trusted-cert".into(),
                "-r".into(),
                "trustRoot".into(),
                "-k".into(),
                macos_login_keychain(home),
                cert,
            ],
        },
        TrustOs::Windows => CommandSpec {
            program: "certutil".into(),
            args: vec!["-addstore".into(), "-user".into(), "Root".into(), cert],
        },
        TrustOs::Linux => CommandSpec {
            program: "certutil".into(),
            args: vec![
                "-d".into(),
                nss_db(home),
                "-A".into(),
                "-t".into(),
                "C,,".into(),
                "-n".into(),
                CERT_COMMON_NAME.into(),
                "-i".into(),
                cert,
            ],
        },
    }
}

/// The reverse of [`trust_command`].
pub fn untrust_command(os: TrustOs, cert: &Path, home: &Path) -> CommandSpec {
    let cert = cert.display().to_string();
    match os {
        TrustOs::Macos => CommandSpec {
            program: "security".into(),
            args: vec!["remove-trusted-cert".into(), cert],
        },
        TrustOs::Windows => CommandSpec {
            program: "certutil".into(),
            args: vec![
                "-delstore".into(),
                "-user".into(),
                "Root".into(),
                CERT_COMMON_NAME.into(),
            ],
        },
        TrustOs::Linux => CommandSpec {
            program: "certutil".into(),
            args: vec![
                "-d".into(),
                nss_db(home),
                "-D".into(),
                "-n".into(),
                CERT_COMMON_NAME.into(),
            ],
        },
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
        let a = load_or_create("", "", d, "192.168.1.50").unwrap();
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

        let b = load_or_create("", "", d, "192.168.1.50").unwrap();
        assert!(!b.generated);
        assert_eq!(a.fingerprint, b.fingerprint);
    }

    #[test]
    fn regenerates_when_stored_cert_is_unparsable() {
        let dir = data_dir();
        let d = dir.path().to_str().unwrap();
        let a = load_or_create("", "", d, "localhost").unwrap();
        std::fs::write(dir.path().join("tls/cert.pem"), "garbage").unwrap();
        let b = load_or_create("", "", d, "localhost").unwrap();
        assert!(b.generated);
        assert_ne!(a.fingerprint, b.fingerprint);
    }

    #[test]
    fn explicit_pair_is_used_and_mismatch_or_partial_is_an_error() {
        let one = data_dir();
        let two = data_dir();
        load_or_create("", "", one.path().to_str().unwrap(), "localhost").unwrap();
        load_or_create("", "", two.path().to_str().unwrap(), "localhost").unwrap();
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

        let ok = load_or_create(c1s, k1s, "/nonexistent", "localhost").unwrap();
        assert!(!ok.generated);
        assert!(load_or_create(c1s, k2s, "/nonexistent", "localhost").is_err());

        let err = load_or_create(c1s, "", "/nonexistent", "localhost")
            .err()
            .unwrap();
        assert!(err.to_string().contains("must be given together"));
        let err = load_or_create("", k1s, "/nonexistent", "localhost")
            .err()
            .unwrap();
        assert!(err.to_string().contains("must be given together"));
    }

    #[test]
    fn names_include_loopback_and_concrete_host_ip() {
        let n = certificate_names("10.1.2.3");
        for want in ["localhost", "127.0.0.1", "::1", "10.1.2.3"] {
            assert!(n.iter().any(|x| x == want), "missing {want}");
        }
        assert!(!certificate_names("[::]").iter().any(|x| x == "::"));
    }

    #[test]
    fn macos_trust_targets_the_login_keychain_and_stays_reversible() {
        let home = Path::new("/Users/example");
        let cert = Path::new("/data/tls/cert.pem");
        let trust = trust_command(TrustOs::Macos, cert, home);
        assert_eq!(trust.program, "security");
        assert_eq!(trust.args[0], "add-trusted-cert");
        assert!(trust.args.contains(&"-r".to_string()));
        assert!(trust
            .args
            .contains(&"/Users/example/Library/Keychains/login.keychain-db".to_string()));
        assert_eq!(trust.args.last().unwrap(), "/data/tls/cert.pem");

        let untrust = untrust_command(TrustOs::Macos, cert, home);
        assert_eq!(untrust.program, "security");
        assert_eq!(untrust.args, vec!["remove-trusted-cert", "/data/tls/cert.pem"]);
    }

    #[test]
    fn windows_trust_uses_the_user_root_store() {
        let trust = trust_command(
            TrustOs::Windows,
            Path::new(r"C:\data\tls\cert.pem"),
            Path::new(r"C:\Users\example"),
        );
        assert_eq!(trust.program, "certutil");
        assert_eq!(trust.args[0], "-addstore");
        assert!(trust.args.contains(&"-user".to_string()));
        assert!(trust.args.contains(&"Root".to_string()));
        assert_eq!(trust.args.last().unwrap(), r"C:\data\tls\cert.pem");
    }

    #[test]
    fn linux_trust_uses_the_per_user_nss_database_by_name() {
        let home = Path::new("/home/example");
        let trust = trust_command(TrustOs::Linux, Path::new("/d/tls/cert.pem"), home);
        assert_eq!(trust.program, "certutil");
        assert!(trust.args.contains(&"sql:/home/example/.pki/nssdb".to_string()));
        assert!(trust.args.contains(&"-n".to_string()));
        assert!(trust.args.contains(&CERT_COMMON_NAME.to_string()));
        assert_eq!(trust.args.last().unwrap(), "/d/tls/cert.pem");

        let untrust = untrust_command(TrustOs::Linux, Path::new("/d/tls/cert.pem"), home);
        assert_eq!(untrust.args[0], "-d");
        assert!(untrust.args.contains(&"-D".to_string()));
        assert!(untrust.args.contains(&CERT_COMMON_NAME.to_string()));
    }

    #[test]
    fn ensure_generated_cert_creates_once_and_reuses() {
        let dir = data_dir();
        let d = dir.path().to_str().unwrap();
        let first = ensure_generated_cert(d, "localhost").unwrap();
        assert!(first.exists());
        let stamp = std::fs::metadata(&first).unwrap().modified().unwrap();
        let second = ensure_generated_cert(d, "localhost").unwrap();
        assert_eq!(first, second);
        let again = std::fs::metadata(&second).unwrap().modified().unwrap();
        assert_eq!(stamp, again, "an existing certificate must not be rewritten");
    }
}
