mod access;
#[cfg(feature = "beta")]
mod airtel;
#[cfg(feature = "beta")]
mod airtel_state;
#[cfg(not(feature = "beta"))]
#[path = "beta_stub_airtel_state.rs"]
mod airtel_state;
mod api;
mod api_transfer;
mod autostart;
mod availability;
mod catchup;
mod cli;
mod config;
mod custom_channels;
mod dash;
mod drm_channels;
mod epg;
mod extras;
mod extras_state;
mod fastway;
mod fastway_state;
mod http_client;
mod keyed_locks;
mod login;
mod login_transfer;
#[cfg(feature = "beta")]
mod playbox;
#[cfg(feature = "beta")]
mod playbox_state;
#[cfg(not(feature = "beta"))]
#[path = "beta_stub_playbox_state.rs"]
mod playbox_state;
mod provider_lock;
mod public_origin;
mod secureurl;
mod server;
mod state;
mod store;
mod stream;
#[cfg(feature = "beta")]
mod tataplay;
#[cfg(feature = "beta")]
mod tataplay_state;
#[cfg(not(feature = "beta"))]
#[path = "beta_stub_tataplay_state.rs"]
mod tataplay_state;
mod television;
mod tls;
mod token_refresh;
mod tunnel;
mod tunnel_setup;
mod unlock;
mod update;
mod vod;
#[cfg(feature = "beta")]
mod vzy;
#[cfg(feature = "beta")]
mod vzy_state;
#[cfg(not(feature = "beta"))]
#[path = "beta_stub_vzy_state.rs"]
mod vzy_state;

#[cfg(feature = "full")]
mod ui_assets;

use std::io::Write;
use std::net::{IpAddr, Ipv4Addr};
use std::sync::Arc;

fn main() -> anyhow::Result<()> {
    // Must run before any other thread exists (see `unlock::init_local_offset`).
    unlock::init_local_offset();

    let args = cli::parse()?;

    if let cli::Command::Help = args.command {
        print_help();
        return Ok(());
    }

    let mut cfg = config::Config::load(args.config.as_deref())?;
    init_logging(&cfg);
    #[cfg(not(feature = "beta"))]
    warn_ignored_beta_config(&cfg);

    let path_prefix = resolve_path_prefix(&cfg)?;
    let store = Arc::new(store::Store::open(&path_prefix)?);
    let force_epg = std::env::var(epg::COMPANION_APP_ENV).as_deref() == Ok("1");
    cfg.epg = epg::enabled_with_override(
        cfg.epg,
        store.get_opt(epg::STORE_KEY_ENABLED).as_deref(),
        force_epg,
    );
    let access = Arc::new(access::Access::new(store.clone()));
    let secure = Arc::new(secureurl::SecureUrl::new(cfg.disable_url_encryption));
    if cfg.disable_url_encryption {
        eprintln!(
            "Warning! URL encryption is disabled. Anyone can pass modified URLs to your server."
        );
    }

    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;

    match args.command {
        cli::Command::Serve(serve_args) => {
            if !args.skip_update_check {
                runtime.spawn(update::check_quietly());
            }
            runtime.block_on(serve(cfg, path_prefix, store, access, secure, serve_args))
        }
        cli::Command::LoginOtp => runtime.block_on(login_otp(store)),
        cli::Command::LoginReset => login_reset(&store),
        cli::Command::ExtrasLogin => runtime.block_on(extras_login_cli(&store)),
        cli::Command::ExtrasLogout => extras_logout_cli(&store),
        cli::Command::FastwayLogin => runtime.block_on(fastway_login_cli(&store)),
        cli::Command::FastwayLogout => fastway_logout_cli(&store),
        #[cfg(feature = "beta")]
        cli::Command::AirtelLogin => runtime.block_on(airtel_login_cli(&store)),
        #[cfg(feature = "beta")]
        cli::Command::AirtelLogout => airtel_logout_cli(&store),
        #[cfg(feature = "beta")]
        cli::Command::PlayboxLogin => runtime.block_on(playbox_login_cli(&store)),
        #[cfg(feature = "beta")]
        cli::Command::PlayboxLogout => playbox_logout_cli(&store),
        #[cfg(feature = "beta")]
        cli::Command::TataplayLogin => runtime.block_on(tataplay_login_cli(&store)),
        #[cfg(feature = "beta")]
        cli::Command::TataplayLogout => runtime.block_on(tataplay_logout_cli(&store)),
        cli::Command::ProviderUse(id) => provider_use(&store, &id),
        cli::Command::AdminPassword => admin_password(&access, &path_prefix),
        cli::Command::KeyShow => show_key(&access),
        cli::Command::KeyRotate => rotate_key(&access),
        cli::Command::EpgGenerate => {
            runtime.block_on(epg_generate(&cfg, &path_prefix, store, access, secure))
        }
        cli::Command::EpgDelete => epg_delete(&path_prefix),
        cli::Command::EpgOn => set_epg_enabled(&store, &access, &cfg, true),
        cli::Command::EpgOff => set_epg_enabled(&store, &access, &cfg, false),
        cli::Command::BackgroundStart { args } => background_start(&args, &path_prefix),
        cli::Command::BackgroundStop => background_stop(&path_prefix),
        cli::Command::Update { version } => runtime.block_on(update::run(version.as_deref())),
        cli::Command::Autostart { args: serve_args } => {
            autostart::install(&serve_args, args.config.as_deref(), &path_prefix)
        }
        cli::Command::AutostartRemove => autostart::remove(),
        cli::Command::TlsTrust { host, cert } => tls_trust(
            &path_prefix,
            &host,
            &cert,
            &tls::extra_sans(&cfg.tls_extra_sans),
        ),
        cli::Command::TlsUntrust { cert } => tls_untrust(&path_prefix, &cert),
        cli::Command::TlsInfo { cert } => tls_info(&path_prefix, &cert),
        cli::Command::TlsExport {
            cert,
            output,
            force,
        } => tls_export(&path_prefix, &cert, &output, force),
        cli::Command::TlsRegenerate { host, yes } => tls_regenerate(
            &path_prefix,
            &host,
            &tls::extra_sans(&cfg.tls_extra_sans),
            yes,
        ),
        cli::Command::TunnelSetup {
            domain,
            subdomain,
            port,
        } => {
            if !access.has_password() && cfg!(feature = "full") {
                anyhow::bail!(
                    "set an admin password with 'ost admin password' before publishing OpenStream TV"
                );
            }
            let api_token = std::env::var("CLOUDFLARE_API_TOKEN").map_err(|_| {
                anyhow::anyhow!(
                    "set CLOUDFLARE_API_TOKEN with a scoped Cloudflare API token before setup"
                )
            })?;
            let port: u16 = port.parse()?;
            runtime.block_on(tunnel_setup::setup(
                &api_token,
                &domain,
                &subdomain,
                port,
                &path_prefix,
            ))
        }
        cli::Command::Help => unreachable!(),
    }
}

/// Keeps the active context's XMLTV cache fresh. Identity validation happens
/// before the age check, so a young cache from another account or mode is
/// never reused.
async fn epg_task_loop(state: Arc<state::AppState>) {
    loop {
        if let Err(e) = epg::ensure_current_cache(&state).await {
            tracing::warn!("EPG generation failed: {e}");
        }

        let jitter_secs: i64 = {
            let mut b = [0u8; 8];
            rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut b);
            (i64::from_le_bytes(b) % (2 * 60 * 60)) - 60 * 60 // +/- 1h
        };
        let sleep_secs = (24 * 60 * 60 + jitter_secs).max(60 * 60) as u64;
        tokio::time::sleep(std::time::Duration::from_secs(sleep_secs)).await;
    }
}

async fn epg_generate(
    cfg: &config::Config,
    path_prefix: &str,
    store: Arc<store::Store>,
    access: Arc<access::Access>,
    secure: Arc<secureurl::SecureUrl>,
) -> anyhow::Result<()> {
    let path = format!("{path_prefix}epg.xml.gz");
    println!("Deleting existing EPG file if exists");
    epg_delete_files(&path)?;
    println!("Generating new EPG file... this can take a few minutes.");
    let state = build_app_state(cfg, path_prefix, store, access, secure)?;
    epg::regenerate_for_state(&state).await?;
    println!("EPG file generated successfully at {path}");
    Ok(())
}

const PID_FILE_NAME: &str = ".openstream.pid";
const LEGACY_PID_FILE_NAME: &str = ".jiotv.pid";

/// Starts `serve` as a detached child process (re-invoking this same
/// binary) and records its PID, so `background stop` can find it later.
/// Mirrors `RunInBackground`.
fn background_start(args: &str, path_prefix: &str) -> anyhow::Result<()> {
    println!("Starting OpenStream TV server in background...");
    let pid_path = format!("{path_prefix}{PID_FILE_NAME}");
    let exe = std::env::current_exe()?;

    let mut cmd_args: Vec<String> = vec!["--skip-update-check".to_string(), "serve".to_string()];
    cmd_args.extend(args.split_whitespace().map(str::to_string));

    let mut child = std::process::Command::new(&exe)
        .args(&cmd_args)
        .stdin(std::process::Stdio::null())
        .spawn()
        .map_err(|e| anyhow::anyhow!("failed to start command: {e}"))?;

    std::fs::write(&pid_path, child.id().to_string())?;

    // Surface an immediate crash (bad flags, port in use) instead of
    // reporting success for a process that's already gone.
    std::thread::sleep(std::time::Duration::from_secs(1));
    if let Some(status) = child.try_wait()? {
        let _ = std::fs::remove_file(&pid_path);
        anyhow::bail!("server exited immediately after start: {status}");
    }

    println!("OpenStream TV server started successfully in background.");
    Ok(())
}

/// Reads the PID file `background_start` wrote and kills that process.
/// Mirrors `StopBackground`.
fn background_stop(path_prefix: &str) -> anyhow::Result<()> {
    println!("Stopping OpenStream TV server running in background...");
    let new_pid_path = format!("{path_prefix}{PID_FILE_NAME}");
    let legacy_pid_path = format!("{path_prefix}{LEGACY_PID_FILE_NAME}");
    let pid_path = if std::path::Path::new(&new_pid_path).exists() {
        new_pid_path
    } else {
        legacy_pid_path
    };
    let pid_str = std::fs::read_to_string(&pid_path)
        .map_err(|e| anyhow::anyhow!("failed to read PID file: {e}"))?;
    let pid: u32 = pid_str
        .trim()
        .parse()
        .map_err(|_| anyhow::anyhow!("failed to parse PID file"))?;

    #[cfg(unix)]
    {
        // SAFETY: libc::kill with a valid PID and SIGTERM is the standard,
        // side-effect-contained way to ask another process to exit; no
        // pointers or shared memory are involved.
        let ret = unsafe { libc_kill(pid as i32, 15) };
        if ret != 0 {
            anyhow::bail!("failed to kill OpenStream TV process {pid}");
        }
    }
    #[cfg(not(unix))]
    {
        std::process::Command::new("taskkill")
            .args(["/PID", &pid.to_string(), "/F"])
            .status()
            .map_err(|e| anyhow::anyhow!("failed to kill OpenStream TV process {pid}: {e}"))?;
    }

    std::fs::remove_file(&pid_path)?;
    println!("OpenStream TV server stopped successfully.");
    Ok(())
}

#[cfg(unix)]
extern "C" {
    #[link_name = "kill"]
    fn libc_kill(pid: i32, sig: i32) -> i32;
}

fn epg_delete(path_prefix: &str) -> anyhow::Result<()> {
    let path = format!("{path_prefix}epg.xml.gz");
    println!("Deleting existing EPG file if exists");
    let existed = std::path::Path::new(&path).exists();
    epg_delete_files(&path)?;
    println!(
        "{}",
        if existed {
            "EPG file deleted"
        } else {
            "EPG file does not exist"
        }
    );
    Ok(())
}

fn set_epg_enabled(
    store: &store::Store,
    access: &access::Access,
    cfg: &config::Config,
    enabled: bool,
) -> anyhow::Result<()> {
    store.set(
        epg::STORE_KEY_ENABLED,
        if enabled { "true" } else { "false" },
    )?;
    match restart_managed_service()? {
        autostart::RestartOutcome::Restarted => println!(
            "EPG {} permanently. OpenStream TV service restarted.",
            if enabled { "enabled" } else { "disabled" }
        ),
        autostart::RestartOutcome::Stopped => println!(
            "EPG {} permanently. The managed OpenStream TV service is stopped; the setting will apply on its next start.",
            if enabled { "enabled" } else { "disabled" }
        ),
        autostart::RestartOutcome::NotInstalled => println!(
            "EPG {} permanently. Restart OpenStream TV to apply it.",
            if enabled { "enabled" } else { "disabled" }
        ),
    }
    if enabled {
        print_epg_urls(access, cfg)?;
    }
    Ok(())
}

fn restart_managed_service() -> anyhow::Result<autostart::RestartOutcome> {
    if is_openwrt() {
        let mut found = false;
        for init in ["/etc/init.d/openstream", "/etc/init.d/jiotv"] {
            let init = std::path::Path::new(init);
            if init.exists() {
                found = true;
                if restart_init_service_if_running(init)? == autostart::RestartOutcome::Restarted {
                    return Ok(autostart::RestartOutcome::Restarted);
                }
            }
        }
        if found {
            return Ok(autostart::RestartOutcome::Stopped);
        }
    }
    autostart::restart_if_running()
}

fn restart_init_service_if_running(
    init: &std::path::Path,
) -> anyhow::Result<autostart::RestartOutcome> {
    let running = std::process::Command::new(init)
        .arg("running")
        .status()
        .map_err(|e| anyhow::anyhow!("cannot query OpenStream TV service state: {e}"))?;
    if !running.success() {
        return Ok(autostart::RestartOutcome::Stopped);
    }
    let status = std::process::Command::new(init)
        .arg("restart")
        .status()
        .map_err(|e| anyhow::anyhow!("cannot restart OpenStream TV service: {e}"))?;
    if !status.success() {
        anyhow::bail!("OpenStream TV service restart failed: {status}");
    }
    Ok(autostart::RestartOutcome::Restarted)
}

fn epg_url_path(access: &access::Access, disable_auth: bool) -> anyhow::Result<String> {
    if disable_auth {
        return Ok("/epg.xml.gz".to_string());
    }
    let playlist = access.playlist_path()?;
    Ok(format!(
        "{}epg.xml.gz",
        playlist.trim_end_matches("playlist.m3u")
    ))
}

fn uci_get(option: &str) -> Option<String> {
    for package in ["openstream", "jiotv"] {
        let key = format!("{package}.main.{option}");
        let output = std::process::Command::new("uci")
            .args(["-q", "get", &key])
            .output()
            .ok()?;
        if output.status.success() {
            let value = String::from_utf8_lossy(&output.stdout).trim().to_string();
            if !value.is_empty() {
                return Some(value);
            }
        }
    }
    None
}

fn parse_uci_bool(value: &str) -> Option<bool> {
    match value.trim().to_ascii_lowercase().as_str() {
        "1" | "true" | "yes" | "on" => Some(true),
        "0" | "false" | "no" | "off" => Some(false),
        _ => None,
    }
}

fn print_epg_urls(access: &access::Access, cfg: &config::Config) -> anyhow::Result<()> {
    let (host, port, disable_auth) = if is_openwrt() {
        (
            uci_get("host").unwrap_or_else(|| "0.0.0.0".to_string()),
            uci_get("port").unwrap_or_else(|| "5001".to_string()),
            uci_get("disable_auth")
                .as_deref()
                .and_then(parse_uci_bool)
                .unwrap_or(cfg.disable_auth),
        )
    } else {
        (
            "<server-ip>".to_string(),
            autostart::service_port().unwrap_or_else(|| "<port>".to_string()),
            cfg.disable_auth,
        )
    };
    let path = epg_url_path(access, disable_auth)?;

    if is_wildcard_host(&host) {
        match lan_ipv4_addresses() {
            Ok(addresses) if !addresses.is_empty() => {
                for address in addresses {
                    println!("EPG: http://{address}:{port}{path}");
                }
                return Ok(());
            }
            Ok(_) => {}
            Err(error) => tracing::warn!("cannot detect LAN IPv4 addresses: {error}"),
        }
    }
    println!("EPG: http://{}:{port}{path}", reachable_host(&host));
    Ok(())
}

fn epg_delete_files(path: &str) -> anyhow::Result<()> {
    for candidate in [path.to_string(), format!("{path}.context.json")] {
        match std::fs::remove_file(candidate) {
            Ok(()) => {}
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(e) => return Err(e.into()),
        }
    }
    Ok(())
}

/// A stable per-install device ID, matching the Go version's
/// `GetDeviceID`/`GenerateRandomString` (16 hex characters, persisted in the
/// store under `deviceId`).
fn device_id(store: &store::Store) -> anyhow::Result<String> {
    if let Some(id) = store.get_opt("deviceId") {
        if !id.is_empty() {
            return Ok(id);
        }
    }
    let mut bytes = [0u8; 8];
    rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut bytes);
    let id = hex::encode(bytes);
    store.set("deviceId", &id)?;
    Ok(id)
}

fn resolve_path_prefix(cfg: &config::Config) -> anyhow::Result<String> {
    let prefix = if !cfg.path_prefix.is_empty() {
        cfg.path_prefix.clone()
    } else {
        default_path_prefix()?
    };
    // The OpenWrt default lives outside /root, so a directory created by a raw
    // install must not be readable by other users (the package applies 0700).
    if cfg.path_prefix.is_empty() && is_openwrt() {
        create_private_dir(&prefix)?;
    } else {
        std::fs::create_dir_all(&prefix)?;
    }
    Ok(if prefix.ends_with('/') {
        prefix
    } else {
        format!("{prefix}/")
    })
}

fn create_private_dir(path: &str) -> std::io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        std::fs::DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(path)
    }
    #[cfg(not(unix))]
    {
        std::fs::create_dir_all(path)
    }
}

fn default_path_prefix() -> anyhow::Result<String> {
    if is_openwrt() {
        if std::path::Path::new("/etc/openstream").exists()
            || !std::path::Path::new("/etc/jiotv").exists()
        {
            return Ok("/etc/openstream".to_string());
        }
        return Ok("/etc/jiotv".to_string());
    }

    let home =
        home_dir().ok_or_else(|| anyhow::anyhow!("cannot resolve the user profile directory"))?;
    let current = format!("{home}/.openstream-tv");
    let legacy = format!("{home}/.jiotv_go");
    if std::path::Path::new(&current).exists() || !std::path::Path::new(&legacy).exists() {
        Ok(current)
    } else {
        Ok(legacy)
    }
}

fn is_openwrt() -> bool {
    #[cfg(target_os = "linux")]
    {
        std::path::Path::new("/etc/openwrt_release").is_file()
    }
    #[cfg(not(target_os = "linux"))]
    {
        false
    }
}

fn home_dir() -> Option<String> {
    if let Ok(home) = std::env::var("HOME") {
        if !home.is_empty() {
            return Some(home);
        }
    }
    #[cfg(windows)]
    {
        if let Ok(home) = std::env::var("USERPROFILE") {
            if !home.is_empty() {
                return Some(home);
            }
        }
        let drive = std::env::var("HOMEDRIVE").ok()?;
        let path = std::env::var("HOMEPATH").ok()?;
        return Some(format!("{drive}{path}"));
    }
    #[cfg(not(windows))]
    None
}

/// Writes only the public certificate blocks of `cert_path` to a temporary
/// file, so a trust-store command never receives private-key blocks from a
/// combined certificate/key PEM.
fn public_cert_file(cert_path: &std::path::Path) -> anyhow::Result<tempfile::NamedTempFile> {
    let raw = std::fs::read(cert_path)
        .map_err(|e| anyhow::anyhow!("reading {}: {e}", cert_path.display()))?;
    let public = tls::public_certificate_pem(&raw)?;
    let mut file = tempfile::NamedTempFile::new()?;
    file.write_all(&public)?;
    file.flush()?;
    Ok(file)
}

/// Trust an HTTPS certificate in this user's trust store so the browser stops
/// warning and the UI keeps a secure context for DRM playback. With `cert`
/// empty, the generated certificate for this installation is used after its
/// coverage of `host` is verified; with `cert` set, exactly that file is
/// trusted (so a remote device can import the server's certificate).
fn tls_trust(path_prefix: &str, host: &str, cert: &str, extra: &[String]) -> anyhow::Result<()> {
    let home = home_dir().ok_or_else(|| anyhow::anyhow!("cannot find your home directory"))?;
    let (cert_path, generated) = if cert.is_empty() {
        (tls::ensure_generated_cert(path_prefix, host, extra)?, true)
    } else {
        (std::path::PathBuf::from(cert), false)
    };
    let public = public_cert_file(&cert_path)?;
    let trust_path = public.path();
    let id = tls::identity(trust_path)?;
    println!(
        "Certificate {} ({})",
        cert_path.display(),
        if generated { "generated" } else { "supplied" }
    );
    println!("SHA-256     {}", id.sha256);
    let os = tls::TrustOs::current();
    let specs = tls::trust_commands(os, trust_path, &id, std::path::Path::new(&home));
    let mut updated = 0;
    let mut failures = Vec::new();
    for spec in &specs {
        println!("Running: {} {}", spec.program, spec.args.join(" "));
        match spec.run() {
            Ok(()) => updated += 1,
            Err(e) => failures.push(e.to_string()),
        }
    }
    if !failures.is_empty() {
        if updated == 0 {
            anyhow::bail!(
                "no certificate store could be updated: {}",
                failures.join("; ")
            );
        }
        eprintln!(
            "Warning: some stores were not updated: {}",
            failures.join("; ")
        );
    }
    println!("Trusted in {updated} store(s). Restart the browser to clear the warning.");
    if os == tls::TrustOs::Macos && !generated {
        println!(
            "Note: macOS trusts this as a self-signed root certificate. If it was issued by a CA, import the issuing CA instead; a CA-issued leaf cannot be trusted this way."
        );
    }
    Ok(())
}

/// Remove the trust setting added by `tls trust`, matching the certificate by
/// its fingerprint. Certificate and key files are left in place.
fn tls_untrust(path_prefix: &str, cert: &str) -> anyhow::Result<()> {
    let cert_path = if cert.is_empty() {
        tls::generated_cert_path(path_prefix)
    } else {
        std::path::PathBuf::from(cert)
    };
    if !cert_path.exists() {
        if cert.is_empty() {
            println!("No generated certificate at {}.", cert_path.display());
            return Ok(());
        }
        anyhow::bail!("no certificate at {}", cert_path.display());
    }
    let public = public_cert_file(&cert_path)?;
    let trust_path = public.path();
    let id = tls::identity(trust_path)?;
    println!("Removing trust for {} ({})", cert_path.display(), id.sha256);
    let home = home_dir().ok_or_else(|| anyhow::anyhow!("cannot find your home directory"))?;
    let specs = tls::untrust_commands(
        tls::TrustOs::current(),
        trust_path,
        &id,
        std::path::Path::new(&home),
    );
    let mut removed = 0;
    let mut failures = Vec::new();
    if specs.is_empty() {
        println!("No certificate store found for this user; nothing to remove.");
        return Ok(());
    }
    for spec in &specs {
        match spec.run_captured() {
            Ok(()) => removed += 1,
            Err(e) => {
                let text = e.to_string();
                let lowered = text.to_ascii_lowercase();
                // Only a command result that confirms the certificate is
                // absent counts as already removed; a failed launch does not.
                let confirmed_absent = text.starts_with("command failed")
                    && (lowered.contains("not found") || lowered.contains("no certificate"));
                if confirmed_absent {
                    removed += 1;
                } else {
                    failures.push(text);
                }
            }
        }
    }
    if !failures.is_empty() {
        anyhow::bail!(
            "could not remove trust from every store: {}",
            failures.join("; ")
        );
    }
    println!(
        "Removed the trust setting from {removed} store(s). The certificate and key files were left in place."
    );
    Ok(())
}

/// Show the certificate's public details. Never prints key material.
fn tls_info(path_prefix: &str, cert: &str) -> anyhow::Result<()> {
    let generated = cert.is_empty();
    let cert_path = if generated {
        tls::generated_cert_path(path_prefix)
    } else {
        std::path::PathBuf::from(cert)
    };
    if !cert_path.exists() {
        anyhow::bail!("no certificate at {}", cert_path.display());
    }
    let id = tls::identity(&cert_path)?;
    println!("certificate  {}", cert_path.display());
    if generated {
        println!("source       generated (self-signed)");
        println!("subject      CN=OpenStream TV");
        println!("issuer       CN=OpenStream TV");
        println!("validity     2020-01-01 .. 9999-12-31");
    } else {
        println!("source       supplied (use openssl for subject and validity)");
    }
    println!("sha256       {}", id.sha256);
    if generated {
        match tls::names_for_certificate(path_prefix, &id.sha256) {
            Some(names) => {
                let (dns, ips): (Vec<&str>, Vec<&str>) = names
                    .iter()
                    .map(String::as_str)
                    .partition(|n| n.parse::<std::net::IpAddr>().is_err());
                println!("dns          {}", dns.join(", "));
                println!("ip           {}", ips.join(", "));
            }
            None => println!("identities   not recorded; run 'ost tls regenerate' to record them"),
        }
    }
    println!(
        "https port   {} (default; see --tls-port)",
        tls::DEFAULT_TLS_PORT
    );
    if generated {
        println!(
            "note         a running server keeps serving the certificate it loaded at startup; restart it after 'ost tls regenerate --host <bind address>'"
        );
    }
    Ok(())
}

/// Copy the public certificate out. The private key is never exported.
fn tls_export(path_prefix: &str, cert: &str, output: &str, force: bool) -> anyhow::Result<()> {
    if output.is_empty() {
        anyhow::bail!("usage: ost tls export --output FILE");
    }
    let cert_path = if cert.is_empty() {
        tls::generated_cert_path(path_prefix)
    } else {
        std::path::PathBuf::from(cert)
    };
    if !cert_path.exists() {
        anyhow::bail!(
            "no certificate at {}; start the server with --tls first",
            cert_path.display()
        );
    }
    let out = std::path::PathBuf::from(output);
    if out.exists() && !force {
        anyhow::bail!(
            "{} already exists; pass --force to overwrite",
            out.display()
        );
    }
    let raw = std::fs::read(&cert_path)
        .map_err(|e| anyhow::anyhow!("reading {}: {e}", cert_path.display()))?;
    let public = tls::public_certificate_pem(&raw)?;
    let id = tls::identity_from_pem(&public)?;
    let mut opts = std::fs::OpenOptions::new();
    opts.write(true);
    if force {
        opts.create(true).truncate(true);
    } else {
        opts.create_new(true);
    }
    let mut file = opts.open(&out).map_err(|e| {
        if !force && e.kind() == std::io::ErrorKind::AlreadyExists {
            anyhow::anyhow!(
                "{} already exists; pass --force to overwrite",
                out.display()
            )
        } else {
            anyhow::anyhow!("writing {}: {e}", out.display())
        }
    })?;
    file.write_all(&public)
        .map_err(|e| anyhow::anyhow!("writing {}: {e}", out.display()))?;
    file.flush()?;
    println!("Exported the public certificate to {}", out.display());
    println!("sha256 {}", id.sha256);
    println!("The private key is never exported.");
    println!("A running server keeps serving the certificate it loaded until it restarts.");
    Ok(())
}

/// Replace the generated certificate. Destructive: warns unless `yes`.
fn tls_regenerate(
    path_prefix: &str,
    host: &str,
    extra: &[String],
    yes: bool,
) -> anyhow::Result<()> {
    let cert_path = tls::generated_cert_path(path_prefix);
    if cert_path.exists() && !yes {
        eprintln!(
            "Replacing {} invalidates the trust every device already established for it.",
            cert_path.display()
        );
        eprint!("Type 'yes' to continue: ");
        let _ = std::io::Write::flush(&mut std::io::stderr());
        let mut line = String::new();
        std::io::BufRead::read_line(&mut std::io::stdin().lock(), &mut line)?;
        if line.trim() != "yes" {
            anyhow::bail!("cancelled");
        }
    }
    let new = tls::regenerate(path_prefix, host, extra)?;
    let id = tls::identity(&new)?;
    println!(
        "Generated a new self-signed certificate at {}",
        new.display()
    );
    println!("sha256 {}", id.sha256);
    println!("Devices that trusted the previous certificate must trust this one again.");
    println!("Restart the server to serve it.");
    Ok(())
}

fn init_logging(cfg: &config::Config) {
    if cfg.log_to_stdout {
        let level = if cfg.debug { "debug" } else { "info" };
        let _ = tracing_subscriber::fmt()
            .with_env_filter(tracing_subscriber::EnvFilter::new(level))
            .try_init();
    }
}

async fn serve(
    cfg: config::Config,
    path_prefix: String,
    store: Arc<store::Store>,
    access: Arc<access::Access>,
    secure: Arc<secureurl::SecureUrl>,
    args: cli::ServeArgs,
) -> anyhow::Result<()> {
    let state = build_app_state(&cfg, &path_prefix, store, access.clone(), secure)?;
    if state.extras.enabled() {
        println!(
            "JioTV+ enabled{}",
            if state.extras.connected() {
                " (logged in)"
            } else {
                " (run `ost tv+ login`)"
            }
        );
    }
    if state.fastway.enabled() {
        println!(
            "fastway enabled{}",
            if state.fastway.connected() {
                " (logged in)"
            } else {
                " (run `ost fastway login`)"
            }
        );
    }
    #[cfg(feature = "beta")]
    if state.airtel.enabled() {
        println!(
            "airtel enabled{}",
            if state.airtel.connected() {
                " (logged in)"
            } else {
                " (run `ost airtel login`)"
            }
        );
    }
    #[cfg(feature = "beta")]
    if state.playbox.enabled() {
        println!(
            "playbox enabled{}",
            if state.playbox.connected() {
                " (logged in)"
            } else {
                " (run `ost playbox login`)"
            }
        );
    }
    #[cfg(feature = "beta")]
    if state.tataplay.enabled() {
        println!(
            "tataplay enabled{}",
            if state.tataplay.connected() {
                " (logged in)"
            } else {
                " (run `ost tataplay login`)"
            }
        );
    }
    #[cfg(feature = "beta")]
    if state.vzy.enabled() {
        println!(
            "vzy enabled{}",
            if state.vzy.connected() {
                " (free tier ready)"
            } else {
                " (free tier starts on the first request)"
            }
        );
    }

    // Validating the XMLTV cache needs the active channel catalogue, which can
    // mean remote API calls with no timeout, so it runs off the startup path:
    // the server must listen even if an upstream stalls. `/epg.xml.gz` answers
    // 503 until validation has set the current fingerprint, so nothing stale is
    // served in the meantime.
    let epg_path = format!("{path_prefix}epg.xml.gz");
    let epg_enabled = cfg.epg;
    if epg_enabled || std::path::Path::new(&epg_path).exists() {
        let state = state.clone();
        tokio::spawn(async move {
            let epoch = state.context_epoch();
            if let Err(e) = epg::prepare_cache_for_state(&state).await {
                epg::invalidate_if_current(&state, epoch);
                tracing::warn!("cannot validate the EPG cache for the active account: {e}");
            }
            if epg_enabled {
                epg_task_loop(state).await;
            }
        });
    }

    let playlist = if !cfg.disable_auth {
        let playlist = access.playlist_path()?;
        let origin = format!("http://{}:{}", reachable_host(&args.host), args.port);
        println!("Playlist: {origin}{playlist}");
        if cfg.epg {
            let epg_path = format!("{}epg.xml.gz", playlist.trim_end_matches("playlist.m3u"));
            println!("EPG: {origin}{epg_path}");
        }
        #[cfg(feature = "full")]
        if !access.has_password() {
            let setup = playlist.trim_end_matches("playlist.m3u").to_string();
            // The setup link carries the access key and takes the new admin
            // password, so with TLS enabled it must be the HTTPS one.
            let origin = if args.tls {
                format!("https://{}:{}", reachable_host(&args.host), args.tls_port)
            } else {
                format!("http://{}:{}", display_host(&args.host), args.port)
            };
            println!("Web setup: {origin}{setup} (or run: ost admin password)");
        }
        playlist
    } else {
        let origin = format!("http://{}:{}", reachable_host(&args.host), args.port);
        println!("Auth is disabled");
        println!("Playlist: {origin}/playlist.m3u");
        if cfg.epg {
            println!("EPG: {origin}/epg.xml.gz");
        }
        "/playlist.m3u".to_string()
    };

    if let Ok(http) = args.port.parse::<u16>() {
        let tls = args
            .tls
            .then(|| args.tls_port.parse::<u16>().ok())
            .flatten();
        let _ = state.listen.set(state::ListenPorts { http, tls });
    }

    let tls = if args.tls {
        if args.tls_port == args.port {
            anyhow::bail!("--tls-port must differ from --port");
        }
        let material = tls::load_or_create(
            &args.tls_cert,
            &args.tls_key,
            &path_prefix,
            &args.host,
            &tls::extra_sans(&cfg.tls_extra_sans),
        )?;
        // The loaded material is the single source of truth for the listener and
        // the onboarding snapshot. Never reread the certificate file here.
        let _ = state.served_tls.set(tls::ServedTls {
            pem: material.public_pem.clone(),
            identity: material.identity.clone(),
            names: material.names.clone(),
            generated: material.generated,
            validity: material.validity.clone(),
        });
        let tls_listener =
            tokio::net::TcpListener::bind(format!("{}:{}", args.host, args.tls_port)).await?;
        let origin = format!("https://{}:{}", reachable_host(&args.host), args.tls_port);
        if material.generated {
            println!("Generated a self-signed TLS certificate in {path_prefix}tls/");
        }
        // A concrete bind IP that the loaded certificate does not cover will keep
        // showing a browser warning; point at the explicit fix. Unknown coverage
        // (no identity record) is not treated as a confirmed mismatch.
        if args.tls_cert.is_empty() && concrete_host(&args.host) {
            if let Some(names) = material.names.as_ref() {
                if !tls::names_cover(names, &args.host) {
                    eprintln!(
                        "Warning: the HTTPS certificate does not cover {}; run 'ost tls regenerate --host {}' so browsers accept the address you use.",
                        display_host(&args.host),
                        args.host
                    );
                }
            }
        }
        println!("HTTPS: {origin}/ (browser UI; IPTV clients should keep using plain HTTP)");
        println!("TLS certificate SHA-256: {}", material.fingerprint);
        Some((tls_listener, material.config))
    } else {
        if !args.tls_cert.is_empty() || !args.tls_key.is_empty() {
            eprintln!("Warning: --tls-cert/--tls-key are ignored without --tls");
        }
        None
    };

    let listener = tokio::net::TcpListener::bind(format!("{}:{}", args.host, args.port)).await?;
    if args.host == "0.0.0.0" {
        match lan_ipv4_addresses() {
            Ok(addresses) => print_lan_playlists(&addresses, &playlist, &args.port),
            Err(error) => tracing::warn!("cannot detect LAN IPv4 addresses: {error}"),
        }
    }

    let mut tunnel_handle = None;
    if args.tunnel {
        let data_dir = std::path::PathBuf::from(&path_prefix);
        let cloudflared = tunnel::ensure_cloudflared(&data_dir).await?;
        if args.tunnel_quick && args.tunnel_saved {
            anyhow::bail!("--tunnel-quick and --tunnel-saved are mutually exclusive");
        }
        let load_saved_tunnel = should_load_saved_tunnel(
            args.tunnel_quick,
            args.tunnel_saved,
            args.tunnel_token.is_some(),
        );
        let saved = if load_saved_tunnel {
            tunnel_setup::load_token(&path_prefix)?
        } else {
            None
        };
        let using_saved_token = !args.tunnel_quick
            && (args.tunnel_saved || args.tunnel_token.is_none())
            && saved.is_some();
        let token = if args.tunnel_quick {
            None
        } else if args.tunnel_saved {
            Some(saved.ok_or_else(|| {
                anyhow::anyhow!("no API-managed tunnel saved; run 'ost tunnel setup'")
            })?)
        } else {
            args.tunnel_token.clone().or(saved)
        };
        if let Some(token) = &token {
            if using_saved_token {
                validate_saved_tunnel_listener(listener.local_addr()?)?;
                let saved_port = tunnel_setup::load_port(&path_prefix)?.ok_or_else(|| {
                    anyhow::anyhow!(
                        "saved tunnel has no configured port; run 'ost tunnel setup' again"
                    )
                })?;
                let listener_port: u16 = args.port.parse()?;
                anyhow::ensure!(
                    listener_port != 0,
                    "tunnels require a fixed nonzero listener port"
                );
                anyhow::ensure!(
                    listener_port == saved_port,
                    "saved tunnel targets port {saved_port}, but server is configured for port {listener_port}"
                );
            }
            let t = tunnel::Tunnel::spawn_named(&cloudflared, token).await?;
            tunnel_handle = Some(t);
            if using_saved_token {
                if let Some(origin) = tunnel_setup::load_origin(&path_prefix)? {
                    let _ = state.tunnel_origin.set(origin.clone());
                    println!("Public tunnel origin: {origin}");
                }
            }
            println!("Named tunnel running (see the Cloudflare dashboard for its hostname).");
        } else {
            let port: u16 = args.port.parse()?;
            anyhow::ensure!(port != 0, "tunnels require a fixed nonzero listener port");
            let (t, url) = tunnel::Tunnel::spawn_quick(&cloudflared, port).await?;
            tunnel_handle = Some(t);
            let origin = public_origin::validate(&url)?;
            let _ = state.tunnel_origin.set(origin);
            let key_playlist = access
                .playlist_path()
                .unwrap_or_else(|_| "/playlist.m3u".to_string());
            println!("Public playlist: {url}{key_playlist}");
        }
    }

    let service = server::GatedService::new(state);
    tracing::info!("listening");
    let (stop_tx, stop_rx) = tokio::sync::watch::channel(false);
    let signal_tx = stop_tx.clone();
    tokio::spawn(async move {
        shutdown_signal().await;
        let _ = signal_tx.send(true);
    });
    let tls_task = tls.map(|(tls_listener, config)| {
        let svc = service.clone();
        tokio::spawn(tls::serve(
            tls_listener,
            config,
            move |peer| server::connection_service(svc.clone(), peer, true),
            stop_rx.clone(),
        ))
    });
    let mut http_stop = stop_rx;
    let serve_result = axum::serve(listener, server::WithConnectInfo::new(service))
        .with_graceful_shutdown(async move {
            let _ = http_stop.wait_for(|s| *s).await;
        })
        .await;
    let _ = stop_tx.send(true);
    if let Some(task) = tls_task {
        let _ = task.await;
    }

    if let Some(t) = tunnel_handle {
        t.kill().await;
    }
    serve_result.map_err(Into::into)
}

fn should_load_saved_tunnel(tunnel_quick: bool, tunnel_saved: bool, explicit_token: bool) -> bool {
    !tunnel_quick && (tunnel_saved || !explicit_token)
}

fn validate_saved_tunnel_listener(address: std::net::SocketAddr) -> anyhow::Result<()> {
    let supported = matches!(
        address,
        std::net::SocketAddr::V4(address)
            if address.ip() == &std::net::Ipv4Addr::LOCALHOST
                || address.ip().is_unspecified()
    );
    anyhow::ensure!(
        supported,
        "saved tunnels use IPv4 ingress; bind with --host 127.0.0.1 or --host 0.0.0.0"
    );
    Ok(())
}

/// Stable builds do not contain the beta providers. A config or environment
/// entry that enables one is ignored rather than silently left active, so a
/// config copied from a beta prerelease still starts cleanly.
#[cfg(not(feature = "beta"))]
fn warn_ignored_beta_config(cfg: &config::Config) {
    let mut ignored = Vec::new();
    if cfg.airtel {
        ignored.push("airtel");
    }
    if cfg.playbox {
        ignored.push("playbox");
    }
    if cfg.tataplay {
        ignored.push("tataplay");
    }
    if cfg.vzy {
        ignored.push("vzy");
    }
    if !ignored.is_empty() {
        eprintln!(
            "Warning: this stable build does not include the beta providers; ignoring {}",
            ignored.join(", ")
        );
    }
}

fn build_app_state(
    cfg: &config::Config,
    path_prefix: &str,
    store: Arc<store::Store>,
    access: Arc<access::Access>,
    secure: Arc<secureurl::SecureUrl>,
) -> anyhow::Result<Arc<state::AppState>> {
    // Bounded handshake and read-idle timeouts; see `http_client` for why the
    // two are separate and why media streams keep working.
    let http = http_client::client()?;
    let device_id = device_id(&store)?;
    let tv = Arc::new(television::Television::with_device_id(
        http.clone(),
        device_id,
    ));
    if let Some(creds) = login::load(&store) {
        tv.set_credentials(creds);
    }

    let custom_channels = Arc::new(custom_channels::CustomChannels::new());
    if !cfg.custom_channels_file.is_empty() {
        match custom_channels.load(&cfg.custom_channels_file) {
            Ok(n) => println!(
                "Loaded {n} custom channels from {}",
                cfg.custom_channels_file
            ),
            Err(e) => eprintln!(
                "Warning: could not load custom channels from {}: {e}",
                cfg.custom_channels_file
            ),
        }
    }

    let stored_override = match store.get_opt(unlock::STORE_KEY_UNLOCKED).as_deref() {
        Some("true") => Some(true),
        Some("false") => Some(false),
        _ => None,
    };
    let extras_state = Arc::new(extras_state::ExtrasState::new(cfg.extras, stored_override));
    extras_state.init(&http, &store);
    let fastway_state = Arc::new(fastway_state::FastwayState::new(cfg.fastway));
    fastway_state.init(&http, &store);
    #[cfg(feature = "beta")]
    let playbox_state = {
        let state = Arc::new(playbox_state::PlayboxState::new(cfg.playbox));
        state.init(&http, &store);
        state
    };
    #[cfg(feature = "beta")]
    let vzy_state = {
        let state = Arc::new(vzy_state::VzyState::new(cfg.vzy));
        state.init(&http, &store);
        state
    };
    #[cfg(feature = "beta")]
    let airtel_state = {
        let state = Arc::new(airtel_state::AirtelState::new(cfg.airtel));
        state.init(&http, &store);
        state
    };
    #[cfg(feature = "beta")]
    let tataplay_state = {
        let state = Arc::new(tataplay_state::TataplayState::new(cfg.tataplay));
        state.init(&http, &store);
        state
    };

    let state = Arc::new(state::AppState {
        config: cfg.clone(),
        path_prefix: path_prefix.to_string(),
        access,
        store,
        tv,
        secure,
        http: http.clone(),
        drm_channels: Default::default(),
        custom_channels,
        render_caches: Default::default(),
        dash_state: Default::default(),
        epg_state: Default::default(),
        extras: extras_state,
        fastway: fastway_state,
        #[cfg(feature = "beta")]
        playbox: playbox_state,
        #[cfg(feature = "beta")]
        tataplay: tataplay_state,
        #[cfg(feature = "beta")]
        vzy: vzy_state,
        #[cfg(feature = "beta")]
        airtel: airtel_state,
        #[cfg(not(feature = "beta"))]
        playbox: Arc::new(playbox_state::PlayboxState::new(false)),
        #[cfg(not(feature = "beta"))]
        tataplay: Arc::new(tataplay_state::TataplayState::new(false)),
        #[cfg(not(feature = "beta"))]
        vzy: Arc::new(vzy_state::VzyState::new(false)),
        #[cfg(not(feature = "beta"))]
        airtel: Arc::new(airtel_state::AirtelState::new(false)),
        vod_state: Default::default(),
        public_ip: Arc::new(unlock::PublicIp::new(http)),
        unlock_limiter: Arc::new(unlock::AttemptLimiter::default()),
        listen: Default::default(),
        tunnel_origin: Default::default(),
        served_tls: Default::default(),
    });
    // Adopt the provider + account this server starts with, then restore what
    // was learned for it (a fresh install writes the marker here).
    state.init_learned_playback();
    Ok(state)
}

async fn shutdown_signal() {
    let _ = tokio::signal::ctrl_c().await;
}

/// The host to print in a URL meant to be opened from another device. A
/// wildcard bind address names no machine, so it becomes a placeholder.
fn reachable_host(host: &str) -> String {
    if is_wildcard_host(host) {
        "<server-ip>".to_string()
    } else {
        display_host(host)
    }
}

fn is_wildcard_host(host: &str) -> bool {
    matches!(
        host,
        "0.0.0.0" | "[::]" | "::" | "[::0]" | "0:0:0:0:0:0:0:0"
    )
}

/// True when `host` is a concrete IP address (not a wildcard bind or a name),
/// so a certificate-coverage warning about it is meaningful.
fn concrete_host(host: &str) -> bool {
    match host
        .trim_matches(|c| c == '[' || c == ']')
        .parse::<IpAddr>()
    {
        Ok(ip) => !ip.is_unspecified(),
        Err(_) => false,
    }
}

#[cfg(not(target_os = "android"))]
fn lan_ipv4_addresses() -> anyhow::Result<Vec<Ipv4Addr>> {
    let interfaces = if_addrs::get_if_addrs()?;
    Ok(private_ipv4_addresses(
        interfaces
            .into_iter()
            .filter(|interface| !crate::tls::is_tunnel_like_interface(&interface.name))
            .filter_map(|interface| match interface.ip() {
                std::net::IpAddr::V4(address) => Some(address),
                std::net::IpAddr::V6(_) => None,
            }),
    ))
}

#[cfg(target_os = "android")]
fn lan_ipv4_addresses() -> anyhow::Result<Vec<Ipv4Addr>> {
    // Android API 21 does not provide getifaddrs/freeifaddrs. The release
    // matrix targets API 21, so interface enumeration must stay out of these
    // binaries. The normal playlist URL is still printed above.
    Ok(Vec::new())
}

fn private_ipv4_addresses(addresses: impl IntoIterator<Item = Ipv4Addr>) -> Vec<Ipv4Addr> {
    let mut result: Vec<_> = addresses.into_iter().filter(Ipv4Addr::is_private).collect();
    result.sort_unstable();
    result.dedup();
    result
}

fn print_lan_playlists(addresses: &[Ipv4Addr], playlist: &str, port: &str) {
    for address in addresses {
        println!("LAN playlist: http://{address}:{port}{playlist}");
    }
}

fn display_host(host: &str) -> String {
    if host == "localhost" || host.is_empty() {
        "localhost".to_string()
    } else if host == "[::]" {
        "[::1]".to_string()
    } else {
        host.to_string()
    }
}

/// Records the provider whose CLI login just succeeded, matching the HTTP
/// login handlers so the next server start activates that provider.
fn remember_cli_provider(
    store: &store::Store,
    product: state::ActiveProduct,
) -> anyhow::Result<()> {
    store
        .set(state::STORE_KEY_ACTIVE_PROVIDER, product.store_name())
        .map_err(|e| anyhow::anyhow!("could not save the active provider: {e}"))
}

fn provider_use(store: &store::Store, id: &str) -> anyhow::Result<()> {
    let product = state::ActiveProduct::from_name(id).ok_or_else(|| {
        anyhow::anyhow!(
            "unknown provider {id}; use {}",
            state::PROVIDER_IDS.replace('|', ", ")
        )
    })?;
    remember_cli_provider(store, product)?;
    println!(
        "Active provider set to {}. Restart the server to use it.",
        product.store_name()
    );
    Ok(())
}

async fn login_otp(store: Arc<store::Store>) -> anyhow::Result<()> {
    print!("Enter your mobile number: +91 ");
    std::io::stdout().flush()?;
    let mut number = String::new();
    std::io::stdin().read_line(&mut number)?;
    let number = format!("+91{}", number.trim());

    println!("Sending OTP to your mobile number");
    let client = login::LoginClient::new(reqwest::Client::new());
    client.send_otp(&number).await?;
    println!("OTP sent to your mobile number");

    print!("Enter OTP: ");
    std::io::stdout().flush()?;
    let mut otp = String::new();
    std::io::stdin().read_line(&mut otp)?;
    let otp = otp.trim();

    let device_id = device_id(&store)?;
    let Some(creds) = client.verify_otp(&number, otp, &device_id).await? else {
        anyhow::bail!("the OTP is wrong or has expired");
    };
    login::save(&store, &creds, login::TOUCH_ALL)?;
    remember_cli_provider(&store, state::ActiveProduct::Tv)?;
    println!("Login successful");
    Ok(())
}

async fn extras_login_cli(store: &store::Store) -> anyhow::Result<()> {
    let device = extras::Device::load_or_create(store)?;
    let client = extras::Client::new(reqwest::Client::new(), device);

    print!("Mobile number registered to the fibre account: +91 ");
    std::io::stdout().flush()?;
    let mut number = String::new();
    std::io::stdin().read_line(&mut number)?;
    let number = number.trim().to_string();

    let mut resp = client
        .send_otp(&number, "")
        .await
        .map_err(|e| anyhow::anyhow!("could not send the OTP: {e}"))?;
    let conns = resp.connections();
    if !conns.is_empty() {
        println!("Connections on this number:");
        for (i, c) in conns.iter().enumerate() {
            let tail = if c.identifier.len() > 4 {
                &c.identifier[c.identifier.len() - 4..]
            } else {
                &c.identifier
            };
            println!(
                "  {}. {}, {}, line ending {tail}",
                i + 1,
                c.name,
                c.product_name
            );
        }
        print!("Choose a connection: ");
        std::io::stdout().flush()?;
        let mut pick = String::new();
        std::io::stdin().read_line(&mut pick)?;
        let pick: usize = pick
            .trim()
            .parse()
            .map_err(|_| anyhow::anyhow!("no such connection"))?;
        if pick < 1 || pick > conns.len() {
            anyhow::bail!("no such connection");
        }
        resp = client
            .send_otp(&number, &conns[pick - 1].identifier)
            .await
            .map_err(|e| anyhow::anyhow!("could not send the OTP: {e}"))?;
    }
    if resp.identifier.is_empty() {
        anyhow::bail!("JioTV+ did not send an OTP");
    }

    print!("OTP: ");
    std::io::stdout().flush()?;
    let mut otp = String::new();
    std::io::stdin().read_line(&mut otp)?;

    // The CLI has no running server whose caches need invalidating.
    let result = client
        .verify_otp(&number, &resp.identifier, otp.trim(), || {})
        .await;
    if let Some(cr) = client.credentials() {
        cr.save(store)?;
    }
    match result {
        Ok(_) => {
            remember_cli_provider(store, state::ActiveProduct::Extras)?;
            println!("JioTV+ login saved. Restart the server to use it.");
        }
        Err(e) => anyhow::bail!("login failed: {e}"),
    }
    Ok(())
}

fn extras_logout_cli(store: &store::Store) -> anyhow::Result<()> {
    extras::delete_credentials(store)?;
    println!("JioTV+ login deleted.");
    Ok(())
}

async fn fastway_login_cli(store: &store::Store) -> anyhow::Result<()> {
    let device = fastway::Device::load_or_create(store)?;
    let client = fastway::Client::new(reqwest::Client::new(), device);

    print!("Fastway username: ");
    std::io::stdout().flush()?;
    let mut username = String::new();
    std::io::stdin().read_line(&mut username)?;
    let username = username.trim();
    let password = rpassword_prompt("Fastway password: ")?;

    match client.login(username, &password).await {
        Ok(creds) => {
            creds.save(store)?;
            remember_cli_provider(store, state::ActiveProduct::Fastway)?;
            println!("Fastway login saved. Restart the server to use it.");
            Ok(())
        }
        Err(e) => anyhow::bail!("login failed: {e}"),
    }
}

fn fastway_logout_cli(store: &store::Store) -> anyhow::Result<()> {
    fastway::delete_credentials(store)?;
    println!("Fastway login deleted.");
    Ok(())
}

#[cfg(feature = "beta")]
/// `ost airtel login` — Airtel only signs in with an SMS OTP, so the CLI asks
/// for the number, sends the code, then asks for it.
async fn airtel_login_cli(store: &store::Store) -> anyhow::Result<()> {
    let client = airtel::Client::from_store(reqwest::Client::new(), store)?;

    print!("Airtel mobile number (+91): ");
    std::io::stdout().flush()?;
    let mut number = String::new();
    std::io::stdin().read_line(&mut number)?;
    let Some(msisdn) = airtel::normalize_msisdn(number.trim()) else {
        anyhow::bail!("enter a 10-digit Indian mobile number");
    };

    let message = client.send_otp(&msisdn).await?;
    println!("{message}");

    print!("Airtel OTP: ");
    std::io::stdout().flush()?;
    let mut otp = String::new();
    std::io::stdin().read_line(&mut otp)?;

    match client.verify_otp(store, &msisdn, otp.trim(), || {}).await {
        Ok(creds) => {
            remember_cli_provider(store, state::ActiveProduct::Airtel)?;
            println!(
                "Airtel login saved for {}. Restart the server to use it.",
                creds.msisdn
            );
            Ok(())
        }
        Err(e) => anyhow::bail!("login failed: {e}"),
    }
}

#[cfg(feature = "beta")]
fn airtel_logout_cli(store: &store::Store) -> anyhow::Result<()> {
    airtel::delete_credentials(store)?;
    println!("Airtel login deleted.");
    Ok(())
}

#[cfg(feature = "beta")]
/// `ost playbox login` — PlayboxTV signs in with an SMS OTP, so the CLI asks
/// for the number, sends the code, then asks for it.
async fn playbox_login_cli(store: &store::Store) -> anyhow::Result<()> {
    let http = reqwest::Client::new();
    let state = playbox_state::PlayboxState::new(true);

    print!("PlayboxTV mobile number: ");
    std::io::stdout().flush()?;
    let mut number = String::new();
    std::io::stdin().read_line(&mut number)?;
    let number = number.trim();

    if !state.send_otp(&http, store, number).await? {
        anyhow::bail!("PlayboxTV did not accept that number");
    }
    println!("OTP sent to {number}");

    print!("PlayboxTV OTP: ");
    std::io::stdout().flush()?;
    let mut otp = String::new();
    std::io::stdin().read_line(&mut otp)?;

    if !state
        .verify_otp(&http, store, number, otp.trim(), || {})
        .await?
    {
        anyhow::bail!("PlayboxTV rejected the OTP");
    }
    remember_cli_provider(store, state::ActiveProduct::Playbox)?;
    println!("PlayboxTV login saved. Restart the server to use it.");
    Ok(())
}

#[cfg(feature = "beta")]
fn playbox_logout_cli(store: &store::Store) -> anyhow::Result<()> {
    playbox::delete_credentials(store)?;
    println!("PlayboxTV login deleted.");
    Ok(())
}

#[cfg(feature = "beta")]
/// `ost tataplay login` — Tata Play sends one OTP and then offers the
/// accounts that number can sign in to, so the CLI prints them and asks which
/// one to use when there is more than one.
async fn tataplay_login_cli(store: &store::Store) -> anyhow::Result<()> {
    let http = reqwest::Client::new();
    let state = tataplay_state::TataplayState::new(true);

    print!("Tata Play mobile number: ");
    std::io::stdout().flush()?;
    let mut number = String::new();
    std::io::stdin().read_line(&mut number)?;
    let number = number.trim().to_string();

    let refs = state.send_otp(&http, store, &number, "").await?;
    if refs.is_empty() {
        anyhow::bail!("Tata Play offered no account for that number");
    }
    let chosen = if refs.len() == 1 {
        refs[0].clone()
    } else {
        for (index, reference) in refs.iter().enumerate() {
            let label = if reference.native_name.is_empty() {
                reference.account_service_type.as_str()
            } else {
                reference.native_name.as_str()
            };
            println!("  {}) {label}", index + 1);
        }
        print!("Sign in to which account [1-{}]: ", refs.len());
        std::io::stdout().flush()?;
        let mut pick = String::new();
        std::io::stdin().read_line(&mut pick)?;
        let index = pick
            .trim()
            .parse::<usize>()
            .ok()
            .filter(|index| (1..=refs.len()).contains(index))
            .ok_or_else(|| anyhow::anyhow!("enter a number between 1 and {}", refs.len()))?;
        refs[index - 1].clone()
    };
    println!("OTP sent to {number}");

    print!("Tata Play OTP: ");
    std::io::stdout().flush()?;
    let mut otp = String::new();
    std::io::stdin().read_line(&mut otp)?;

    if !state
        .verify_otp(&http, store, otp.trim(), &chosen.ref_id, false, || {})
        .await?
    {
        anyhow::bail!("Tata Play rejected the OTP");
    }
    remember_cli_provider(store, state::ActiveProduct::TataPlay)?;
    println!("Tata Play login saved. Restart the server to use it.");
    Ok(())
}

#[cfg(feature = "beta")]
async fn tataplay_logout_cli(store: &store::Store) -> anyhow::Result<()> {
    tataplay::logout(store).await?;
    println!("Tata Play login deleted.");
    Ok(())
}

fn login_reset(store: &store::Store) -> anyhow::Result<()> {
    println!("Deleting existing login file if exists");
    login::clear(store)?;
    println!("We have successfully logged you out. Please login again.");
    Ok(())
}

fn admin_password(access: &access::Access, path_prefix: &str) -> anyhow::Result<()> {
    let password = rpassword_prompt("New admin password: ")?;
    let new_init = std::path::Path::new("/etc/init.d/openstream");
    let legacy_init = std::path::Path::new("/etc/init.d/jiotv");
    let init = if new_init.exists() {
        new_init
    } else {
        legacy_init
    };
    if is_openwrt() && init.exists() {
        // The running service caches the store in memory and rewrites the whole
        // file on every update, so the password must be written while it is
        // stopped, through a freshly loaded store.
        let restarted = with_service_stopped(init, std::time::Duration::from_secs(10), || {
            let store = Arc::new(store::Store::open(path_prefix)?);
            access::Access::new(store).set_password(&password)?;
            Ok(())
        })?;
        if restarted {
            println!("Admin password set. OpenStream TV service restarted.");
        } else {
            println!("Admin password set.");
        }
        return Ok(());
    }
    access.set_password(&password)?;
    println!("Admin password set.");
    Ok(())
}

/// Runs `change` with the init-script service stopped, then starts it again
/// only if it was running. Returns whether the service was restarted.
fn with_service_stopped(
    init: &std::path::Path,
    stop_timeout: std::time::Duration,
    change: impl FnOnce() -> anyhow::Result<()>,
) -> anyhow::Result<bool> {
    let is_running = || -> std::io::Result<bool> {
        Ok(std::process::Command::new(init)
            .arg("running")
            .status()?
            .success())
    };
    let was_running = is_running()?;
    if was_running {
        let stop = std::process::Command::new(init).arg("stop").status()?;
        if !stop.success() {
            anyhow::bail!("could not stop the OpenStream TV service ({stop}); nothing was changed");
        }
        // procd only signals the process on `stop`; wait until it has exited so
        // its cached store cannot be written over the new one.
        let deadline = std::time::Instant::now() + stop_timeout;
        while is_running()? {
            if std::time::Instant::now() >= deadline {
                anyhow::bail!(
                    "the OpenStream TV service did not stop in time; nothing was changed"
                );
            }
            std::thread::sleep(std::time::Duration::from_millis(200));
        }
    }
    let result = change();
    if was_running {
        let start = std::process::Command::new(init).arg("start").status()?;
        if !start.success() {
            anyhow::bail!(
                "the change was applied, but starting the OpenStream TV service failed: {start}"
            );
        }
    }
    result.map(|()| was_running)
}

fn rpassword_prompt(prompt: &str) -> anyhow::Result<String> {
    // No terminal-echo suppression dependency is pulled in for this small,
    // interactive-only path; input is simply read as a line. Documented as
    // a known UX gap versus the Go CLI (which also just used Scanln here).
    print!("{prompt}");
    std::io::stdout().flush()?;
    let mut s = String::new();
    std::io::stdin().read_line(&mut s)?;
    Ok(s.trim().to_string())
}

fn show_key(access: &access::Access) -> anyhow::Result<()> {
    println!("{}", access.playlist_path()?);
    Ok(())
}

fn rotate_key(access: &access::Access) -> anyhow::Result<()> {
    access.rotate()?;
    println!("{}", access.playlist_path()?);
    Ok(())
}

fn print_help() {
    print!("{}", help_text());
}

/// The `--help` text. Beta provider commands are listed only in builds that
/// contain them, so the installer's binary probe can never offer a dead entry.
fn help_text() -> String {
    let mut text = String::from(
        "ost - OpenStream TV multi-provider streaming server\n\n\
         USAGE:\n  ost [--config PATH] [--skip-update-check] <command>\n\n\
         COMMANDS:\n  \
         serve [--host H] [--port P] [--public] [--tls [--tls-port P] [--tls-cert F --tls-key F]] [--tunnel] [--tunnel-quick|--tunnel-saved] [--tunnel-token T]\n  \
         \x20 --tls            also serve HTTPS (default port 5443) next to plain HTTP; browsers need\n  \
         \x20                  HTTPS for DRM/encrypted-HLS playback, IPTV apps can keep using HTTP\n  \
         \x20 --tls-port P     HTTPS port (default 5443)\n  \
         \x20 --tls-cert/--tls-key  PEM files to use (both or neither); without them a self-signed\n  \
         \x20                  certificate is created in <data dir>/tls/ on first start and reused\n  \
         login otp | login reset\n  \
         tv+ login | tv+ logout   (off by default; needs tv_plus = true / OPENSTREAM_TVPLUS=true)\n  \
         fastway login | fastway logout (off by default; needs fastway = true / OPENSTREAM_FASTWAY=true)\n",
    );
    #[cfg(feature = "beta")]
    text.push_str(
        "  airtel login | airtel logout (off by default; needs airtel = true / OPENSTREAM_AIRTEL=true)\n  \
          playbox login | playbox logout (off by default; needs playbox = true / OPENSTREAM_PLAYBOX=true)\n  \
          tataplay login | tataplay logout (off by default; needs tataplay = true / OPENSTREAM_TATAPLAY=true)\n  \
          vzy has no login: it uses the anonymous free tier (needs vzy = true / OPENSTREAM_VZY=true)\n",
    );
    text.push_str(&format!(
        "  provider use <id>        make one provider active: {}\n\n  \
         epg generate | epg delete | epg on | epg off\n  \
         admin password\n  \
         key show | key rotate\n  \
         background start [--args \"...\"] | background stop\n  \
         update [--version vX.Y.Z]      (needs OPENSTREAM_UPDATE_TOKEN for a private repo)\n  \
         autostart [--args \"...\"] | autostart remove   (systemd service; Termux: shell rc)\n  \
         tls trust [--host H] [--cert FILE] | tls untrust [--cert FILE]\n  \
         \x20                  trust or untrust an HTTPS certificate (a supplied FILE, or the\n  \
         \x20                  generated one) in this user's trust store\n  \
         tls info [--cert FILE] | tls export --output FILE [--force] | tls regenerate [--host H] [--yes]\n  \
         tunnel setup --domain example.com --subdomain tv [--port 5001]\n",
        state::PROVIDER_IDS.replace('|', ", ")
    ));
    text
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_store() -> (tempfile::TempDir, store::Store) {
        let dir = tempfile::tempdir().unwrap();
        let store = store::Store::open(dir.path().to_str().unwrap()).unwrap();
        (dir, store)
    }

    #[cfg(feature = "beta")]
    #[test]
    fn provider_use_saves_the_chosen_provider() {
        let (_dir, store) = temp_store();
        provider_use(&store, "vzy").unwrap();
        assert_eq!(store.get(state::STORE_KEY_ACTIVE_PROVIDER).unwrap(), "vzy");
        provider_use(&store, "tata_play").unwrap();
        assert_eq!(
            store.get(state::STORE_KEY_ACTIVE_PROVIDER).unwrap(),
            "tataplay"
        );
    }

    #[test]
    fn stable_build_help_lists_only_stable_providers() {
        let help = help_text();
        for stable in ["jiotv", "jiotv_plus", "fastway"] {
            assert!(help.contains(stable), "missing {stable} in help");
        }
        #[cfg(not(feature = "beta"))]
        for beta in ["airtel login", "playbox login", "tataplay login", "vzy"] {
            assert!(!help.contains(beta), "stable help mentions {beta}");
        }
        #[cfg(feature = "beta")]
        for beta in ["airtel login", "playbox login", "tataplay login", "vzy"] {
            assert!(help.contains(beta), "beta help misses {beta}");
        }
    }

    #[test]
    fn provider_use_rejects_an_unknown_provider() {
        let (_dir, store) = temp_store();
        let error = provider_use(&store, "fastway-ish").unwrap_err().to_string();
        assert!(error.contains("unknown provider fastway-ish"), "{error}");
        assert!(store.get(state::STORE_KEY_ACTIVE_PROVIDER).is_err());
    }

    #[cfg(unix)]
    mod service {
        use super::*;
        use std::os::unix::fs::PermissionsExt;

        const TIMEOUT: std::time::Duration = std::time::Duration::from_secs(5);

        /// A fake init script that logs each action and reports `running`
        /// according to the presence of a `running` marker file.
        fn fake_init(dir: &std::path::Path, running: bool) -> std::path::PathBuf {
            let marker = dir.join("running");
            if running {
                std::fs::write(&marker, "").unwrap();
            }
            let script = dir.join("openstream.init");
            std::fs::write(
                &script,
                format!(
                    "#!/bin/sh\necho \"$1\" >> '{log}'\ncase \"$1\" in\n running) [ -f '{m}' ] ;;\n stop) rm -f '{m}' ;;\n start) : > '{m}' ;;\nesac\n",
                    log = dir.join("calls").display(),
                    m = marker.display()
                ),
            )
            .unwrap();
            std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o755)).unwrap();
            script
        }

        /// The stop/start actions issued, ignoring `running` status polls.
        fn actions(dir: &std::path::Path) -> Vec<String> {
            std::fs::read_to_string(dir.join("calls"))
                .unwrap_or_default()
                .lines()
                .filter(|l| *l != "running")
                .map(str::to_owned)
                .collect()
        }

        #[test]
        fn running_service_is_stopped_for_the_change_then_started() {
            let dir = tempfile::tempdir().unwrap();
            let init = fake_init(dir.path(), true);
            let marker = dir.path().join("running");
            let restarted = with_service_stopped(&init, TIMEOUT, || {
                assert!(
                    !marker.exists(),
                    "service must be stopped during the change"
                );
                Ok(())
            })
            .unwrap();
            assert!(restarted);
            assert_eq!(actions(dir.path()), ["stop", "start"]);
        }

        #[test]
        fn change_waits_for_the_service_to_exit_and_is_skipped_if_it_never_does() {
            let dir = tempfile::tempdir().unwrap();
            let init = fake_init(dir.path(), true);
            // `stop` succeeds but the process lingers: make it a no-op.
            std::fs::write(
                &init,
                format!(
                    "#!/bin/sh\necho \"$1\" >> '{}'\ncase \"$1\" in running) exit 0 ;; esac\n",
                    dir.path().join("calls").display()
                ),
            )
            .unwrap();
            let mut changed = false;
            let err = with_service_stopped(&init, std::time::Duration::from_millis(300), || {
                changed = true;
                Ok(())
            })
            .unwrap_err();
            assert!(err.to_string().contains("did not stop in time"));
            assert!(
                !changed,
                "must not touch the store while the service lingers"
            );
            assert!(!actions(dir.path()).contains(&"start".to_string()));
        }

        #[test]
        fn private_dir_is_created_with_owner_only_access() {
            let dir = tempfile::tempdir().unwrap();
            let target = dir.path().join("etc").join("openstream");
            create_private_dir(target.to_str().unwrap()).unwrap();
            let mode = std::fs::metadata(&target).unwrap().permissions().mode();
            assert_eq!(mode & 0o077, 0, "group/other must have no access");
        }

        #[test]
        fn stopped_service_stays_stopped() {
            let dir = tempfile::tempdir().unwrap();
            let init = fake_init(dir.path(), false);
            let restarted = with_service_stopped(&init, TIMEOUT, || Ok(())).unwrap();
            assert!(!restarted);
            assert!(actions(dir.path()).is_empty());
        }

        #[test]
        fn failed_change_still_restores_a_running_service() {
            let dir = tempfile::tempdir().unwrap();
            let init = fake_init(dir.path(), true);
            let err =
                with_service_stopped(&init, TIMEOUT, || anyhow::bail!("disk full")).unwrap_err();
            assert!(err.to_string().contains("disk full"));
            assert_eq!(actions(dir.path()), ["stop", "start"]);
        }

        #[test]
        fn running_managed_init_service_uses_restart() {
            let dir = tempfile::tempdir().unwrap();
            let init = fake_init(dir.path(), true);
            let outcome = restart_init_service_if_running(&init).unwrap();
            assert_eq!(outcome, autostart::RestartOutcome::Restarted);
            assert_eq!(actions(dir.path()), ["restart"]);
        }

        #[test]
        fn stopped_managed_init_service_stays_stopped() {
            let dir = tempfile::tempdir().unwrap();
            let init = fake_init(dir.path(), false);
            let outcome = restart_init_service_if_running(&init).unwrap();
            assert_eq!(outcome, autostart::RestartOutcome::Stopped);
            assert!(actions(dir.path()).is_empty());
        }
    }

    #[test]
    fn epg_url_path_respects_access_mode() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(store::Store::open(dir.path().to_str().unwrap()).unwrap());
        store.set("access_key", "abc123").unwrap();
        let access = access::Access::new(store);

        assert_eq!(
            epg_url_path(&access, false).unwrap(),
            "/k/abc123/epg.xml.gz"
        );
        assert_eq!(epg_url_path(&access, true).unwrap(), "/epg.xml.gz");
    }

    #[test]
    fn uci_boolean_values_are_parsed() {
        for value in ["1", "true", "yes", "on", "TRUE"] {
            assert_eq!(parse_uci_bool(value), Some(true), "{value}");
        }
        for value in ["0", "false", "no", "off", "FALSE"] {
            assert_eq!(parse_uci_bool(value), Some(false), "{value}");
        }
        assert_eq!(parse_uci_bool("maybe"), None);
    }

    #[test]
    fn wildcard_binds_print_a_placeholder_instead_of_the_bind_address() {
        for wildcard in ["0.0.0.0", "[::]", "::"] {
            assert_eq!(reachable_host(wildcard), "<server-ip>", "{wildcard}");
        }
        assert_eq!(reachable_host("localhost"), "localhost");
        assert_eq!(reachable_host(""), "localhost");
        assert_eq!(reachable_host("192.168.1.10"), "192.168.1.10");
    }

    #[test]
    fn lan_candidates_are_private_ipv4_sorted_and_deduplicated() {
        let addresses = private_ipv4_addresses([
            Ipv4Addr::new(192, 168, 1, 20),
            Ipv4Addr::new(10, 0, 0, 4),
            Ipv4Addr::new(192, 168, 1, 20),
            Ipv4Addr::new(8, 8, 8, 8),
            Ipv4Addr::new(169, 254, 1, 2),
        ]);
        assert_eq!(
            addresses,
            [Ipv4Addr::new(10, 0, 0, 4), Ipv4Addr::new(192, 168, 1, 20)]
        );
    }

    #[test]
    fn only_wildcard_hosts_advertise_detected_lan_addresses() {
        for wildcard in ["0.0.0.0", "[::]", "::", "[::0]", "0:0:0:0:0:0:0:0"] {
            assert!(is_wildcard_host(wildcard));
        }
        for local in ["localhost", "127.0.0.1", "192.168.1.10"] {
            assert!(!is_wildcard_host(local));
        }
    }

    #[test]
    fn explicit_tunnel_token_skips_saved_state_unless_requested() {
        assert!(!should_load_saved_tunnel(false, false, true));
        assert!(should_load_saved_tunnel(false, true, true));
        assert!(should_load_saved_tunnel(false, false, false));
        assert!(!should_load_saved_tunnel(true, false, false));
    }

    #[test]
    fn saved_tunnel_requires_exact_supported_ipv4_bind_address() {
        for address in ["127.0.0.1:5001", "0.0.0.0:5001"] {
            validate_saved_tunnel_listener(address.parse().unwrap()).unwrap();
        }
        for address in [
            "127.0.0.2:5001",
            "192.168.1.10:5001",
            "[::]:5001",
            "[::1]:5001",
        ] {
            let error = validate_saved_tunnel_listener(address.parse().unwrap()).unwrap_err();
            assert!(error.to_string().contains("--host 127.0.0.1"));
        }
    }

    #[test]
    fn tls_export_writes_only_public_certificates() {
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
        let out = dir.path().join("public.crt");
        super::tls_export(d, combined.to_str().unwrap(), out.to_str().unwrap(), true).unwrap();
        let exported = std::fs::read_to_string(&out).unwrap();
        assert!(exported.contains("BEGIN CERTIFICATE"));
        assert!(!exported.contains("PRIVATE KEY"));
        assert_eq!(
            crate::tls::identity_from_pem(exported.as_bytes())
                .unwrap()
                .sha256,
            crate::tls::identity_from_pem(&cert).unwrap().sha256
        );
    }

    #[test]
    fn tls_export_refuses_to_overwrite_without_force() {
        let dir = tempfile::tempdir().unwrap();
        let d = dir.path().to_str().unwrap();
        crate::tls::load_or_create("", "", d, "localhost", &[]).unwrap();
        let cert = dir.path().join("tls/cert.pem");
        let out = dir.path().join("public.crt");
        std::fs::write(&out, b"keep").unwrap();
        assert!(
            super::tls_export(d, cert.to_str().unwrap(), out.to_str().unwrap(), false).is_err()
        );
        assert_eq!(std::fs::read(&out).unwrap(), b"keep");
    }

    #[test]
    fn untrust_rejects_a_missing_explicit_certificate() {
        let dir = tempfile::tempdir().unwrap();
        let missing = dir.path().join("missing.pem");
        assert!(
            super::tls_untrust(dir.path().to_str().unwrap(), missing.to_str().unwrap()).is_err()
        );
    }
}
