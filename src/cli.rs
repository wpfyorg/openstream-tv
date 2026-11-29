//! Command-line parsing with `lexopt`.

pub enum Command {
    Serve(ServeArgs),
    LoginOtp,
    LoginReset,
    ExtrasLogin,
    ExtrasLogout,
    FastwayLogin,
    FastwayLogout,
    #[cfg(feature = "beta")]
    AirtelLogin,
    #[cfg(feature = "beta")]
    AirtelLogout,
    #[cfg(feature = "beta")]
    PlayboxLogin,
    #[cfg(feature = "beta")]
    PlayboxLogout,
    #[cfg(feature = "beta")]
    TataplayLogin,
    #[cfg(feature = "beta")]
    TataplayLogout,
    ProviderUse(String),
    AdminPassword,
    KeyShow,
    KeyRotate,
    EpgGenerate,
    EpgDelete,
    EpgOn,
    EpgOff,
    BackgroundStart {
        args: String,
    },
    BackgroundStop,
    Update {
        version: Option<String>,
    },
    Autostart {
        args: String,
    },
    AutostartRemove,
    TlsTrust {
        host: String,
        cert: String,
    },
    TlsUntrust {
        cert: String,
    },
    TlsInfo {
        cert: String,
    },
    TlsExport {
        cert: String,
        output: String,
        force: bool,
    },
    TlsRegenerate {
        host: String,
        yes: bool,
    },
    TunnelSetup {
        domain: String,
        subdomain: String,
        port: String,
    },
    Help,
}

pub struct ServeArgs {
    pub host: String,
    pub port: String,
    pub public: bool,
    pub tls: bool,
    pub tls_port: String,
    pub tls_cert: String,
    pub tls_key: String,
    pub tunnel: bool,
    pub tunnel_token: Option<String>,
    pub tunnel_quick: bool,
    pub tunnel_saved: bool,
}

impl Default for ServeArgs {
    fn default() -> Self {
        ServeArgs {
            host: "localhost".to_string(),
            port: "5001".to_string(),
            public: false,
            tls: false,
            tls_port: crate::tls::DEFAULT_TLS_PORT.to_string(),
            tls_cert: String::new(),
            tls_key: String::new(),
            tunnel: false,
            tunnel_token: std::env::var("OPENSTREAM_TUNNEL_TOKEN")
                .or_else(|_| std::env::var("JIOTV_TUNNEL_TOKEN"))
                .ok(),
            tunnel_quick: false,
            tunnel_saved: false,
        }
    }
}

pub struct Args {
    pub config: Option<String>,
    pub skip_update_check: bool,
    pub command: Command,
}

pub fn parse() -> anyhow::Result<Args> {
    use lexopt::prelude::*;
    let mut config = None;
    let mut skip_update_check = false;
    let mut command = None;
    let mut serve = ServeArgs::default();
    let mut background_args = String::new();
    let mut version = None;
    let mut domain = String::new();
    let mut subdomain = String::new();
    let mut cert = String::new();
    let mut cert_set = false;
    let mut output = String::new();
    let mut force = false;
    let mut yes = false;

    let mut parser = lexopt::Parser::from_env();
    let mut positionals: Vec<String> = Vec::new();
    while let Some(arg) = parser.next()? {
        match arg {
            Long("config") | Short('c') => config = Some(parser.value()?.parse()?),
            Long("skip-update-check") => skip_update_check = true,
            Long("host") | Short('H') => serve.host = parser.value()?.parse()?,
            Long("port") | Short('p') => serve.port = parser.value()?.parse()?,
            Long("public") | Short('P') => serve.public = true,
            Long("tls") => serve.tls = true,
            Long("tls-port") => serve.tls_port = parser.value()?.parse()?,
            Long("tls-cert") => serve.tls_cert = parser.value()?.parse()?,
            Long("tls-key") => serve.tls_key = parser.value()?.parse()?,
            Long("tunnel") => serve.tunnel = true,
            Long("tunnel-token") => serve.tunnel_token = Some(parser.value()?.parse()?),
            Long("tunnel-quick") => serve.tunnel_quick = true,
            Long("tunnel-saved") => serve.tunnel_saved = true,
            Long("domain") => domain = parser.value()?.parse()?,
            Long("subdomain") => subdomain = parser.value()?.parse()?,
            Long("args") | Short('a') => background_args = parser.value()?.parse()?,
            Long("cert") => {
                cert = parser.value()?.parse()?;
                cert_set = true;
            }
            Long("output") | Short('o') => output = parser.value()?.parse()?,
            Long("force") => force = true,
            Long("yes") | Short('y') => yes = true,
            Long("version") => version = Some(parser.value()?.parse()?),
            Long("help") | Short('h') => {
                command = Some(Command::Help);
            }
            Value(v) => positionals.push(
                v.into_string()
                    .map_err(|_| anyhow::anyhow!("invalid arg"))?,
            ),
            _ => return Err(arg.unexpected().into()),
        }
    }

    if command.is_none() {
        command = Some(match positionals.first().map(String::as_str) {
            Some("serve") | Some("run") | Some("start") | None => {
                if serve.public {
                    serve.host = "[::]".to_string();
                }
                Command::Serve(serve)
            }
            Some("login") => match positionals.get(1).map(String::as_str) {
                Some("otp") | Some("o") | None => Command::LoginOtp,
                Some("reset") | Some("logout") | Some("lo") => Command::LoginReset,
                Some(other) => anyhow::bail!("unknown login subcommand: {other}"),
            },
            Some("tv+") | Some("tvplus") | Some("extras") => {
                match positionals.get(1).map(String::as_str) {
                    Some("login") => Command::ExtrasLogin,
                    Some("logout") => Command::ExtrasLogout,
                    other => anyhow::bail!("usage: ost tv+ login|logout (got {other:?})"),
                }
            }
            Some("fastway") => match positionals.get(1).map(String::as_str) {
                Some("login") => Command::FastwayLogin,
                Some("logout") => Command::FastwayLogout,
                other => anyhow::bail!("usage: ost fastway login|logout (got {other:?})"),
            },
            #[cfg(feature = "beta")]
            Some("airtel") => match positionals.get(1).map(String::as_str) {
                Some("login") => Command::AirtelLogin,
                Some("logout") => Command::AirtelLogout,
                other => anyhow::bail!("usage: ost airtel login|logout (got {other:?})"),
            },
            #[cfg(feature = "beta")]
            Some("playbox") | Some("playboxtv") => {
                match positionals.get(1).map(String::as_str) {
                    Some("login") => Command::PlayboxLogin,
                    Some("logout") => Command::PlayboxLogout,
                    other => anyhow::bail!("usage: ost playbox login|logout (got {other:?})"),
                }
            }
            #[cfg(feature = "beta")]
            Some("tataplay") | Some("tata-play") => {
                match positionals.get(1).map(String::as_str) {
                    Some("login") => Command::TataplayLogin,
                    Some("logout") => Command::TataplayLogout,
                    other => anyhow::bail!("usage: ost tataplay login|logout (got {other:?})"),
                }
            }
            Some("provider") | Some("providers") => {
                match (positionals.get(1).map(String::as_str), positionals.get(2)) {
                    (Some("use") | Some("activate"), Some(id)) => {
                        Command::ProviderUse(id.to_string())
                    }
                    (Some("use") | Some("activate"), None) => anyhow::bail!(
                        "usage: ost provider use <{}>",
                        crate::state::PROVIDER_IDS
                    ),
                    (other, _) => anyhow::bail!(
                        "usage: ost provider use <provider> (got {other:?})"
                    ),
                }
            }
            Some("admin") => match positionals.get(1).map(String::as_str) {
                Some("password") => Command::AdminPassword,
                other => anyhow::bail!("usage: ost admin password (got {other:?})"),
            },
            Some("key") => match positionals.get(1).map(String::as_str) {
                Some("rotate") => Command::KeyRotate,
                Some("show") | None => Command::KeyShow,
                Some(other) => anyhow::bail!("unknown key subcommand: {other}"),
            },
            Some("epg") => match positionals.get(1).map(String::as_str) {
                Some("generate") | Some("gen") | Some("g") => Command::EpgGenerate,
                Some("delete") | Some("del") | Some("d") => Command::EpgDelete,
                Some("on") | Some("enable") => Command::EpgOn,
                Some("off") | Some("disable") => Command::EpgOff,
                other => anyhow::bail!("usage: ost epg generate|delete|on|off (got {other:?})"),
            },
            Some("background") | Some("bg") => match positionals.get(1).map(String::as_str) {
                Some("start") | Some("run") | Some("r") => Command::BackgroundStart {
                    args: background_args,
                },
                Some("stop") | Some("k") | Some("kill") => Command::BackgroundStop,
                other => anyhow::bail!("usage: ost background start|stop (got {other:?})"),
            },
            Some("update") | Some("upgrade") | Some("u") => Command::Update { version },
            Some("tunnel") => match positionals.get(1).map(String::as_str) {
                Some("setup") => Command::TunnelSetup {
                    domain,
                    subdomain,
                    port: serve.port,
                },
                other => anyhow::bail!(
                    "usage: ost tunnel setup --domain example.com --subdomain tv [--port 5001] (got {other:?})"
                ),
            },
            Some("autostart") | Some("as") => match positionals.get(1).map(String::as_str) {
                None | Some("install") | Some("enable") => Command::Autostart {
                    args: background_args,
                },
                Some("remove") | Some("disable") | Some("uninstall") => Command::AutostartRemove,
                Some(other) => anyhow::bail!(
                    "usage: ost autostart [--args \"...\"] | autostart remove (got {other})"
                ),
            },
            Some("tls") => {
                if cert_set && cert.is_empty() {
                    anyhow::bail!("--cert requires a file path");
                }
                match positionals.get(1).map(String::as_str) {
                    Some("trust") => Command::TlsTrust {
                        host: serve.host.clone(),
                        cert,
                    },
                    Some("untrust") | Some("remove") => Command::TlsUntrust { cert },
                    Some("info") | Some("show") => Command::TlsInfo { cert },
                    Some("export") => Command::TlsExport {
                        cert,
                        output,
                        force,
                    },
                    Some("regenerate") | Some("regen") => {
                        if cert_set {
                            anyhow::bail!("--cert is not supported by tls regenerate");
                        }
                        Command::TlsRegenerate {
                            host: serve.host.clone(),
                            yes,
                        }
                    }
                    other => anyhow::bail!(
                        "usage: ost tls trust|untrust|info|export|regenerate (got {other:?})"
                    ),
                }
            }
            Some(other) => anyhow::bail!("unknown command: {other}"),
        });
    }

    Ok(Args {
        config,
        skip_update_check,
        command: command.unwrap(),
    })
}
