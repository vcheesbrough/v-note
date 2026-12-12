use std::net::SocketAddr;

use axum_server::tls_rustls::RustlsConfig;
use server::build_app_router;
use server::config::{
    AndroidConfig, ClientTelemetryConfig, DatabaseConfig, LegacyDatabaseConfig,
    ObservabilityConfig, OidcConfig, RealtimeConfig, ServerConfig, build_config, load_group,
    log_sovereign_protocol,
};
use server::observability::{init_tracing, run_metrics_server};

/// What the binary was asked to do: serve (no argument), or run the one-shot
/// `migrate` step a deploy runs before the server is replaced (#658).
#[derive(Debug, PartialEq, Eq)]
enum Command {
    Serve,
    Migrate,
}

fn command(mut args: impl Iterator<Item = String>) -> Result<Command, String> {
    match (args.next().as_deref(), args.next()) {
        (None, _) => Ok(Command::Serve),
        (Some("migrate"), None) => Ok(Command::Migrate),
        (Some(other), _) => Err(format!(
            "unknown command `{other}`: run with no arguments to serve, or `migrate`"
        )),
    }
}

/// `migrate`: needs only the database it migrates, the legacy database it may
/// import from, and telemetry. No OIDC discovery, no listener.
async fn migrate() -> Result<(), Box<dyn std::error::Error>> {
    let built = build_config()?;
    let cfg = built.config;
    let observability = load_group::<ObservabilityConfig>(&cfg, "observability")?;
    let database = load_group::<DatabaseConfig>(&cfg, "database")?;
    let legacy = load_group::<LegacyDatabaseConfig>(&cfg, "legacy-database")?;
    drop(cfg);

    // Held to the end: dropping it flushes the step spans and logs.
    let _telemetry_guard = init_tracing(&observability);
    server::migrate::run(&database, legacy.source().as_ref()).await?;
    Ok(())
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    rustls::crypto::ring::default_provider()
        .install_default()
        .expect("failed to install rustls ring crypto provider");

    if command(std::env::args().skip(1))? == Command::Migrate {
        return migrate().await;
    }

    // Composition root: the only place that knows configuration is sourced from
    // sovereign-config. Assembling it blocks on a startup RPC (the provider runs it
    // on its own dedicated thread), which is fine to do inline here — no other task
    // is scheduled yet, so there is nothing for spawn_blocking to unblock. Any
    // missing/invalid value fails here. Each group is loaded + validated from its own
    // sub-branch, then handed to the feature that owns it — features only see their DTO.
    let built = build_config()?;
    let cfg = built.config;
    let observability = load_group::<ObservabilityConfig>(&cfg, "observability")?;
    let database = load_group::<DatabaseConfig>(&cfg, "database")?;
    let oidc = load_group::<OidcConfig>(&cfg, "oidc")?;
    let android = load_group::<AndroidConfig>(&cfg, "android")?;
    let server = load_group::<ServerConfig>(&cfg, "server")?;
    let realtime = load_group::<RealtimeConfig>(&cfg, "realtime")?;
    let client_telemetry = load_group::<ClientTelemetryConfig>(&cfg, "client-telemetry")?;
    drop(cfg);

    let telemetry_guard = init_tracing(&observability);
    observability.log_resolved(
        telemetry_guard.exports_traces(),
        telemetry_guard.exports_logs(),
    );
    log_sovereign_protocol(built.sovereign_protocol_version);
    let metrics_addr = observability.metrics_socket_addr();

    let app = build_app_router(
        &database,
        &oidc,
        &android,
        &server,
        &realtime,
        &client_telemetry,
    )
    .await?;
    tokio::spawn(async move {
        if let Err(error) = run_metrics_server(metrics_addr).await {
            tracing::error!(error = %error, "internal metrics listener stopped");
        }
    });

    match server.tls_pair() {
        Some((cert_path, key_path)) => {
            let addr: SocketAddr = "0.0.0.0:443".parse()?;
            let config = RustlsConfig::from_pem_file(cert_path, key_path).await?;
            tracing::info!("Starting TLS server on {addr}");
            axum_server::bind_rustls(addr, config)
                .serve(app.into_make_service())
                .await?;
        }
        None => {
            let addr = format!("0.0.0.0:{}", server.http_port);
            let listener = tokio::net::TcpListener::bind(&addr).await?;
            tracing::info!("Starting HTTP server on {addr}");
            axum::serve(listener, app).await?;
        }
    }

    Ok(())
}

#[cfg(test)]
mod tests {
    use super::{Command, command};

    fn parse(args: &[&str]) -> Result<Command, String> {
        command(args.iter().map(|arg| (*arg).to_string()))
    }

    #[test]
    fn no_argument_serves_and_migrate_migrates() {
        assert_eq!(parse(&[]), Ok(Command::Serve));
        assert_eq!(parse(&["migrate"]), Ok(Command::Migrate));
    }

    #[test]
    fn anything_else_is_refused_rather_than_served() {
        assert!(parse(&["migrat"]).is_err());
        assert!(parse(&["migrate", "--force"]).is_err());
    }
}
