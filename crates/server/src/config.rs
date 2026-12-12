//! Runtime configuration loaded from layered sources.
//!
//! Config is assembled from three layers (lowest priority first):
//!   1. in-memory defaults (ports, otlp protocol/timeout, service name, metrics addr);
//!   2. the managed [`sovereign-config`] subtree — added **only** when the access
//!      URL is present (`SOVEREIGN_CONFIG_ACCESS_URL_FILE` / `SOVEREIGN_CONFIG_ACCESS_URL`),
//!      so local dev and e2e (which have no sovereign-config server) fall back to plain env;
//!   3. environment overrides under the `SOVEREIGN_NOTES__` prefix with a `__` nesting separator.
//!
//! Each top-level group is its own self-contained DTO deserialized from its own
//! sub-branch (`database`, `oidc`, `observability`, `android`, `realtime`,
//! `client-telemetry`, `server`) — there is no umbrella config struct. Every
//! leaf in sovereign-config is text; rich field
//! types (`u16`, `SocketAddr`, `url::Url`, …) fold presence + coercion checks into
//! deserialization, and each DTO additionally implements [`ValidatedConfig`] for the
//! residual checks the type system can't express. All groups are loaded through the
//! single [`load_group`] choke point, which validates and redacts uniformly.

use std::fmt;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::time::Duration;

use config::{Config, ConfigBuilder, Environment};
use serde::Deserialize;
use serde::de::DeserializeOwned;
use sovereign_config_provider::SovereignConfigSource;
use url::Url;

/// Env vars whose presence enables the sovereign-config source layer.
const SOVEREIGN_ACCESS_URL_FILE: &str = "SOVEREIGN_CONFIG_ACCESS_URL_FILE";
const SOVEREIGN_ACCESS_URL: &str = "SOVEREIGN_CONFIG_ACCESS_URL";

/// Prefix + separator for the environment override layer.
///
/// `SOVEREIGN_NOTES__OIDC__CLIENT-ID=…` maps to the `oidc.client-id` leaf. Multi-word leaf
/// segments are kebab-case to match sovereign-config path segments (which forbid
/// `_`), so the same key overrides across every layer.
const ENV_PREFIX: &str = "SOVEREIGN_NOTES";
const ENV_SEPARATOR: &str = "__";

/// A configuration failure, carrying enough to locate the offending group/field
/// but **never** the offending value (secret leaves stay redacted).
pub enum ConfigError {
    /// The layered `config::Config` could not be assembled (e.g. sovereign-config
    /// connection/reveal failed, or a default was rejected).
    Build(config::ConfigError),
    /// A group could not be deserialized from its sub-branch (missing field or a
    /// leaf that would not coerce to the target type).
    ///
    /// **Invariant:** `source` is `config`'s own message, which embeds the
    /// offending value on a type mismatch (`invalid type: string "…"`). Secret
    /// leaves must therefore stay `String`-typed — `String` cannot fail coercion,
    /// so a secret can never reach this branch and never appears in a startup log.
    /// Pinned by `secret_leaves_never_leak_their_value_in_errors`.
    Load {
        group: String,
        source: config::ConfigError,
    },
    /// A group deserialized but failed a [`ValidatedConfig::validate`] check.
    Invalid { path: String, reason: String },
}

impl ConfigError {
    /// Build an [`Invalid`](ConfigError::Invalid) error. `path` should name the
    /// field/leaf; `reason` must not embed any secret value.
    pub fn invalid(path: impl Into<String>, reason: impl Into<String>) -> Self {
        ConfigError::Invalid {
            path: path.into(),
            reason: reason.into(),
        }
    }
}

impl fmt::Display for ConfigError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ConfigError::Build(source) => write!(f, "failed to build configuration: {source}"),
            ConfigError::Load { group, source } => {
                write!(f, "failed to load config group `{group}`: {source}")
            }
            ConfigError::Invalid { path, reason } => {
                write!(f, "invalid config `{path}`: {reason}")
            }
        }
    }
}

/// Startup failures surface through `Termination`, which prints `Debug`. Delegate to
/// `Display` so an operator sees the redacted one-line reason, not a struct dump.
impl fmt::Debug for ConfigError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        fmt::Display::fmt(self, f)
    }
}

impl std::error::Error for ConfigError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            ConfigError::Build(source) | ConfigError::Load { source, .. } => Some(source),
            ConfigError::Invalid { .. } => None,
        }
    }
}

/// A config group DTO that can validate the residue its field types can't express.
///
/// The body is intentionally allowed to be empty when rich field types already
/// make illegal states unrepresentable.
pub trait ValidatedConfig: DeserializeOwned {
    fn validate(&self) -> Result<(), ConfigError>;
}

/// Returns whether the sovereign-config access URL is present in the environment.
///
/// When absent (local dev / e2e / unit tests) the sovereign source is skipped and
/// config comes from defaults + env only.
pub fn sovereign_source_enabled() -> bool {
    [SOVEREIGN_ACCESS_URL_FILE, SOVEREIGN_ACCESS_URL]
        .iter()
        .any(|name| std::env::var(name).is_ok_and(|value| !value.trim().is_empty()))
}

/// What [`build_config`] assembled, and what its sovereign-config layer spoke.
pub struct BuiltConfig {
    pub config: Config,
    /// The protocol version the sovereign-config load negotiated (`"v6"` since #608), which
    /// is what the service's per-version counters attribute this server to.
    /// `None` when the sovereign source is disabled (local dev / e2e).
    pub sovereign_protocol_version: Option<&'static str>,
}

/// Assemble the layered `config::Config`.
///
/// This **blocks** while the sovereign-config source connects and reveals secrets
/// (on its own dedicated I/O thread), so call it once at startup — from
/// `spawn_blocking` when on an async runtime.
pub fn build_config() -> Result<BuiltConfig, ConfigError> {
    let mut builder = Config::builder();
    builder = apply_defaults(builder)?;

    // Both sources are trimmed: whitespace is never meaningful in a config leaf and
    // is silently destructive in at least one place (see `Trimmed`).
    //
    // A clone of the sovereign source is kept: `config` loads through its own
    // clone, and clones share the negotiated protocol version, which is read
    // after the build because nothing can log it yet (#527).
    let sovereign =
        sovereign_source_enabled().then(SovereignConfigSource::initialise_from_default_environment);
    if let Some(source) = &sovereign {
        builder = builder.add_source(Trimmed(source.clone()));
    }

    builder = builder.add_source(Trimmed(env_source()));

    let config = builder.build().map_err(ConfigError::Build)?;
    Ok(BuiltConfig {
        config,
        sovereign_protocol_version: sovereign.and_then(|source| source.protocol_version()),
    })
}

/// One startup line naming the sovereign-config protocol version this server
/// negotiated (#527), so which version it speaks is answerable from its own logs
/// — the evidence a sovereign-config protocol retirement waits on. Emitted after
/// the subscriber is installed, like
/// [`ObservabilityConfig::log_resolved`], because config is loaded before
/// telemetry exists. Nothing when the sovereign source is disabled.
pub fn log_sovereign_protocol(version: Option<&str>) {
    if let Some(version) = version {
        tracing::info!(
            sovereign_config_protocol_version = version,
            "sovereign-config protocol negotiated",
        );
    }
}

/// The environment override layer. `SOVEREIGN_NOTES__OIDC__CLIENT-ID` → `oidc.client-id`.
///
/// Also accepts the snake_case spelling (`SOVEREIGN_NOTES__OIDC__CLIENT_ID`), because `-` is
/// not legal in a POSIX shell variable name — `SOVEREIGN_NOTES__A__B-C=x` is parsed as a
/// command, not an assignment, so the kebab form is unusable from a plain shell.
fn env_source() -> KebabCaseEnvironment {
    KebabCaseEnvironment(
        Environment::with_prefix(ENV_PREFIX)
            .prefix_separator(ENV_SEPARATOR)
            .separator(ENV_SEPARATOR),
    )
}

/// Wraps any [`config::Source`], trimming surrounding whitespace from every string
/// leaf it produces.
///
/// Stray whitespace in a config value is always an accident — a copy-paste, or a
/// trailing newline from whatever wrote the leaf — and it can be silently
/// destructive. `oidc/required-scope` with a trailing space passes every startup
/// check (`require_non_empty` trims only for its emptiness test, then stores the
/// original), and then never matches a token scope, because JWT validation splits
/// the token's scope on whitespace and compares whole values. The result is 403 for
/// every user while startup, the deploy health gate and CI all report green.
///
/// Trimming centrally, at the point values enter the config, means no individual
/// field can reintroduce that — including fields added later. Applied to secrets
/// too: a credential with leading or trailing whitespace is far more likely to be a
/// paste artefact than intentional.
#[derive(Debug, Clone)]
struct Trimmed<S>(S);

impl<S> config::Source for Trimmed<S>
where
    S: config::Source + Clone + Send + Sync + 'static,
{
    fn clone_into_box(&self) -> Box<dyn config::Source + Send + Sync> {
        Box::new(self.clone())
    }

    fn collect(&self) -> Result<config::Map<String, config::Value>, config::ConfigError> {
        let mut collected = self.0.collect()?;
        for value in collected.values_mut() {
            trim_value(value);
        }
        Ok(collected)
    }
}

fn trim_value(value: &mut config::Value) {
    match &mut value.kind {
        config::ValueKind::String(text) => {
            let trimmed = text.trim();
            if trimmed.len() != text.len() {
                *text = trimmed.to_owned();
            }
        }
        config::ValueKind::Table(table) => table.values_mut().for_each(trim_value),
        config::ValueKind::Array(items) => items.iter_mut().for_each(trim_value),
        _ => {}
    }
}

/// Wraps [`Environment`], folding snake_case leaf names onto the canonical
/// kebab-case keys **before** the layers merge.
///
/// Aliasing at the serde level is not sufficient: `server.http-port` (from the
/// defaults layer) and `server.http_port` (from env) are distinct keys, so they do
/// not override one another — serde sees the field twice and fails with
/// `duplicate field`. Normalising here means both spellings address the same key.
#[derive(Debug, Clone)]
struct KebabCaseEnvironment(Environment);

impl KebabCaseEnvironment {
    /// Read from an explicit map instead of the process environment (tests).
    #[cfg(test)]
    fn source(self, source: Option<config::Map<String, String>>) -> Self {
        KebabCaseEnvironment(self.0.source(source))
    }
}

impl config::Source for KebabCaseEnvironment {
    fn clone_into_box(&self) -> Box<dyn config::Source + Send + Sync> {
        Box::new(self.clone())
    }

    fn collect(&self) -> Result<config::Map<String, config::Value>, config::ConfigError> {
        Ok(self
            .0
            .collect()?
            .into_iter()
            // `config` has already lowercased the name and turned the `__`
            // separator into `.`, so any `_` still present is inside a leaf
            // segment. Config path segments never legitimately contain `_`
            // (sovereign-config forbids it), so this rewrite is unambiguous.
            .map(|(key, value)| (key.replace('_', "-"), value))
            .collect())
    }
}

fn apply_defaults(
    builder: ConfigBuilder<config::builder::DefaultState>,
) -> Result<ConfigBuilder<config::builder::DefaultState>, ConfigError> {
    // Every leaf is text; typed coercion happens at group deserialization.
    let defaults = [
        ("database.port", "5432"),
        ("observability.otlp-protocol", "grpc"),
        ("observability.otlp-timeout-ms", "2000"),
        ("observability.service-name", "sovereign-notes"),
        ("observability.metrics-addr", "0.0.0.0:9090"),
        // Plain-HTTP fallback port; TLS (when configured) always binds :443.
        ("server.http-port", "8080"),
        // Present so the `android` sub-branch always exists; empty means "not configured".
        ("android.assetlinks-json", ""),
        // Feature flag (#323). On by default; see `RealtimeConfig`.
        ("realtime.coalesce-replay", "true"),
        // Feature flag (#342). Off here, but the deployed sovereign leaf is
        // `"true"` — this is the no-leaf fallback, not what a deployed server
        // does. See `RealtimeConfig`.
        ("realtime.compression", "false"),
        // Client telemetry (#439). Blank is "off"; present so the
        // `client-telemetry` sub-branch always exists.
        ("client-telemetry.endpoint", ""),
        // The one-off import from the pre-rename database (#658). Blank is
        // "nothing to import"; present so the sub-branch always exists.
        ("legacy-database.host", ""),
        ("legacy-database.port", "5432"),
    ];
    let mut builder = builder;
    for (key, value) in defaults {
        builder = builder
            .set_default(key, value)
            .map_err(ConfigError::Build)?;
    }
    Ok(builder)
}

/// The single choke point: deserialize a group from its sub-branch (presence +
/// coercion) then validate it, wrapping errors with the group path.
pub fn load_group<T: ValidatedConfig>(cfg: &Config, group: &str) -> Result<T, ConfigError> {
    let dto: T = cfg.get(group).map_err(|source| ConfigError::Load {
        group: group.to_string(),
        source,
    })?;
    dto.validate()?;
    Ok(dto)
}

/// Deserialize an optional leaf, treating a blank value as absent.
///
/// Deployment tooling routinely renders an unset value as an empty string, and an
/// empty string is not a valid `Url`. Collapsing blank → `None` keeps that from
/// being a hard startup failure and preserves the pre-migration env semantics.
fn blank_as_none<'de, D, T>(deserializer: D) -> Result<Option<T>, D::Error>
where
    D: serde::Deserializer<'de>,
    T: std::str::FromStr,
    T::Err: fmt::Display,
{
    match Option::<String>::deserialize(deserializer)? {
        Some(raw) if !raw.trim().is_empty() => raw
            .trim()
            .parse()
            .map(Some)
            .map_err(serde::de::Error::custom),
        _ => Ok(None),
    }
}

/// Reject a secret/scalar that is empty after trimming, naming the field (never the value).
fn require_non_empty(path: &str, value: &str) -> Result<(), ConfigError> {
    if value.trim().is_empty() {
        return Err(ConfigError::invalid(path, "must not be empty"));
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// database
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct DatabaseConfig {
    pub host: String,
    pub port: u16,
    pub name: String,
    pub user: String,
    pub password: String,
}

impl ValidatedConfig for DatabaseConfig {
    fn validate(&self) -> Result<(), ConfigError> {
        require_non_empty("database.host", &self.host)?;
        require_non_empty("database.name", &self.name)?;
        require_non_empty("database.user", &self.user)?;
        require_non_empty("database.password", &self.password)?;
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// legacy-database
// ---------------------------------------------------------------------------

/// Where `migrate` copies the pre-rename database from (#658). Read by the
/// `migrate` subcommand only; the server never loads this group.
///
/// A blank `host` means there is nothing to import, which is every environment
/// that never ran under the old name. The password is a **file** (a compose
/// secret), never a leaf: it belongs to the old database, and only the one-shot
/// `migrate` container may hold it.
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct LegacyDatabaseConfig {
    #[serde(default, deserialize_with = "blank_as_none")]
    pub host: Option<String>,
    pub port: u16,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub user: String,
    #[serde(default, deserialize_with = "blank_as_none")]
    pub password_file: Option<PathBuf>,
}

/// A configured legacy database: every field [`LegacyDatabaseConfig`] needs
/// once `host` is set.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LegacyDatabase {
    pub host: String,
    pub port: u16,
    pub name: String,
    pub user: String,
    pub password_file: PathBuf,
}

impl LegacyDatabaseConfig {
    /// The database to import from, or `None` when no import is configured.
    pub fn source(&self) -> Option<LegacyDatabase> {
        let host = self.host.clone()?;
        Some(LegacyDatabase {
            host,
            port: self.port,
            name: self.name.clone(),
            user: self.user.clone(),
            password_file: self.password_file.clone()?,
        })
    }
}

impl ValidatedConfig for LegacyDatabaseConfig {
    fn validate(&self) -> Result<(), ConfigError> {
        if self.host.is_none() {
            return Ok(());
        }
        require_non_empty("legacy-database.name", &self.name)?;
        require_non_empty("legacy-database.user", &self.user)?;
        if self.password_file.is_none() {
            return Err(ConfigError::invalid(
                "legacy-database.password-file",
                "must be set when legacy-database.host is",
            ));
        }
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// oidc
// ---------------------------------------------------------------------------

/// A single **public** OIDC client serves both the SPA and the Android app
/// (#274): one `client_id`, one issuer, therefore one accepted JWT `aud`/`iss`.
/// There is deliberately no client secret — the browser flow is Authorization
/// Code + PKCE exchanged server-side, and a native app cannot hold a secret.
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct OidcConfig {
    pub issuer_url: Url,
    /// Overrides the authorization endpoint from OIDC discovery when set.
    #[serde(default, deserialize_with = "blank_as_none")]
    pub authorize_url: Option<Url>,
    pub client_id: String,
    pub redirect_uri: Url,
    pub required_scope: String,
    #[serde(default, deserialize_with = "blank_as_none")]
    pub end_session_url: Option<Url>,
}

impl ValidatedConfig for OidcConfig {
    fn validate(&self) -> Result<(), ConfigError> {
        require_non_empty("oidc.client-id", &self.client_id)?;
        require_non_empty("oidc.required-scope", &self.required_scope)?;
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// observability
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct ObservabilityConfig {
    /// OTEL `deployment.environment` attribute (e.g. `dev` | `production`).
    pub environment: String,
    /// OTLP exporter endpoint; tracing export is disabled when absent or blank.
    #[serde(default, deserialize_with = "blank_as_none")]
    pub otlp_endpoint: Option<Url>,
    pub otlp_protocol: String,
    pub otlp_timeout_ms: u64,
    pub service_name: String,
    /// `host:port`, or `disabled`/empty to turn the metrics listener off.
    pub metrics_addr: String,
    /// `EnvFilter` directives for the OTLP log layer only (#417), so what
    /// reaches Loki can differ from what `RUST_LOG` sends to stdout. Absent or
    /// blank means the same filter as stdout.
    #[serde(default, deserialize_with = "blank_as_none")]
    pub otlp_log_filter: Option<String>,
}

impl ObservabilityConfig {
    /// The resolved metrics listener address, or `None` when disabled.
    pub fn metrics_socket_addr(&self) -> Option<SocketAddr> {
        if metrics_disabled(&self.metrics_addr) {
            None
        } else {
            // validate() guarantees this parses.
            self.metrics_addr.parse().ok()
        }
    }

    pub fn otlp_timeout(&self) -> Duration {
        Duration::from_millis(self.otlp_timeout_ms)
    }

    /// One startup line recording what telemetry resolved to, so "why is there
    /// nothing in Tempo/Loki" has an answer in `docker logs`. Emitted after the
    /// subscriber is installed, which is why it is not logged during loading.
    /// Nothing in this group is a secret; the endpoint is an internal address.
    /// `exports_traces` / `exports_logs` say whether each OTLP provider was
    /// actually built, which an endpoint alone does not guarantee.
    pub fn log_resolved(&self, exports_traces: bool, exports_logs: bool) {
        tracing::info!(
            environment = %self.environment,
            service_name = %self.service_name,
            otlp_endpoint = self.otlp_endpoint.as_ref().map_or("", Url::as_str),
            exports_traces,
            exports_logs,
            otlp_protocol = %self.otlp_protocol,
            otlp_timeout_ms = self.otlp_timeout_ms,
            otlp_log_filter = self.otlp_log_filter.as_deref().unwrap_or(""),
            metrics_addr = %self.metrics_addr,
            "observability config resolved",
        );
    }
}

fn metrics_disabled(value: &str) -> bool {
    value.trim().is_empty() || value.eq_ignore_ascii_case("disabled")
}

impl ValidatedConfig for ObservabilityConfig {
    fn validate(&self) -> Result<(), ConfigError> {
        require_non_empty("observability.environment", &self.environment)?;
        if self.otlp_protocol != "grpc" {
            return Err(ConfigError::invalid(
                "observability.otlp-protocol",
                format!(
                    "unsupported protocol `{}`; expected `grpc`",
                    self.otlp_protocol
                ),
            ));
        }
        if !metrics_disabled(&self.metrics_addr) && self.metrics_addr.parse::<SocketAddr>().is_err()
        {
            return Err(ConfigError::invalid(
                "observability.metrics-addr",
                "must be `host:port` or `disabled`",
            ));
        }
        if let Some(directives) = &self.otlp_log_filter
            && let Err(error) = tracing_subscriber::EnvFilter::try_new(directives)
        {
            return Err(ConfigError::invalid(
                "observability.otlp-log-filter",
                format!("not a valid log filter: {error}"),
            ));
        }
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// android
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct AndroidConfig {
    /// Raw Digital Asset Links JSON served at `/.well-known/assetlinks.json`.
    /// Empty means "not configured" (route returns 404).
    #[serde(default)]
    pub assetlinks_json: String,
}

impl AndroidConfig {
    /// The assetlinks JSON when configured, else `None`.
    pub fn assetlinks_json(&self) -> Option<&str> {
        let trimmed = self.assetlinks_json.trim();
        (!trimmed.is_empty()).then_some(self.assetlinks_json.as_str())
    }
}

impl ValidatedConfig for AndroidConfig {
    fn validate(&self) -> Result<(), ConfigError> {
        // Single string leaf parsed in-app: reject a non-empty value that isn't valid JSON.
        if let Some(json) = self.assetlinks_json()
            && serde_json::from_str::<serde_json::Value>(json).is_err()
        {
            return Err(ConfigError::invalid(
                "android.assetlinks-json",
                "must be valid JSON",
            ));
        }
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// realtime
// ---------------------------------------------------------------------------

/// Page-channel behaviour flags.
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct RealtimeConfig {
    /// Answer a `subscribe` with one coalesced `page-replay` frame (#323)
    /// instead of N x `stroke-batch` + M x `tombstone-batch` + `synced`.
    ///
    /// **On by default.** The flag exists so the old shape can be restored
    /// without a rollback build: both shapes are valid protocol 6, and every
    /// client still understands the per-message form, so flipping this off is
    /// safe at runtime and is also what makes the server serve a protocol 5
    /// client again.
    #[serde(default = "coalesce_replay_default")]
    pub coalesce_replay: bool,

    /// Offer RFC 7692 `permessage-deflate` on both realtime channels (#342).
    ///
    /// **Off by default here, but the deployed sovereign leaf is `"true"`** —
    /// so this default is what a bare `cargo run` or a test gets, not what a
    /// deployed server does. Do not read it as "compression is off in a
    /// deployed environment".
    ///
    /// Unlike `coalesce_replay` this does not change the wire *shape* —
    /// compression is negotiated per connection, so a client that does not
    /// offer the extension is served exactly as before. The flag exists because
    /// landing it meant replacing the WebSocket implementation under
    /// `realtime`, and a stack swap wants a runtime way back that does not need
    /// a rollback build. Flipping it affects only connections opened after the
    /// change, since the extension is agreed at upgrade time.
    #[serde(default = "compression_default")]
    pub compression: bool,
}

/// Mirrors the `realtime.coalesce-replay` default leaf, so a `realtime` branch
/// supplied by sovereign-config without this key still means "on".
fn coalesce_replay_default() -> bool {
    true
}

/// Mirrors the `realtime.compression` default leaf, so a `realtime` branch
/// supplied by sovereign-config without this key still means "off".
fn compression_default() -> bool {
    false
}

impl Default for RealtimeConfig {
    fn default() -> Self {
        Self {
            coalesce_replay: coalesce_replay_default(),
            compression: compression_default(),
        }
    }
}

impl ValidatedConfig for RealtimeConfig {
    fn validate(&self) -> Result<(), ConfigError> {
        // A `bool` field already makes every illegal state unrepresentable:
        // a leaf that is not a recognised boolean fails coercion in `load_group`.
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// client-telemetry
// ---------------------------------------------------------------------------

/// Where signed-in clients send their telemetry (#439).
///
/// Its own group rather than a leaf on `observability`: that group belongs to
/// the server's *own* telemetry and is consumed by `init_tracing` before the
/// router exists. This one is configuration the server hands to clients.
///
/// Leaves from the retired #354 ingress (`enabled`, `spa-endpoint`,
/// `android-endpoint`) are ignored if an environment still carries them.
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct ClientTelemetryConfig {
    /// The **public** origin of this environment's `otlp-collector-oidc` ingest,
    /// handed to signed-in clients by `GET /api/telemetry/config`. Unset is
    /// "client telemetry off": the route answers `204` and clients never
    /// initialise OTLP. Never derived from the app's own origin — an environment
    /// without the ingest must not have clients guessing where it would be.
    #[serde(default, deserialize_with = "blank_as_none")]
    pub endpoint: Option<Url>,
}

impl ClientTelemetryConfig {
    /// The ingest origin clients are told to send to, when there is one.
    pub fn ingest_endpoint(&self) -> Option<&Url> {
        self.endpoint.as_ref()
    }
}

impl ValidatedConfig for ClientTelemetryConfig {
    fn validate(&self) -> Result<(), ConfigError> {
        let Some(endpoint) = &self.endpoint else {
            return Ok(());
        };
        // Handed to browsers and phones, and every request to it carries the
        // user's access token, so it is TLS or nothing.
        if endpoint.scheme() != "https" {
            return Err(ConfigError::invalid(
                "client-telemetry.endpoint",
                "must be an https URL",
            ));
        }
        // Clients append `/v1/<signal>`: the ingest serves OTLP on its own
        // paths, unprefixed, so anything but a bare origin is a mistake.
        if endpoint.path() != "/"
            || endpoint.query().is_some()
            || endpoint.fragment().is_some()
            || !endpoint.username().is_empty()
            || endpoint.password().is_some()
        {
            return Err(ConfigError::invalid(
                "client-telemetry.endpoint",
                "must be a bare origin (`https://host[:port]`) with no path, query or credentials",
            ));
        }
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// server
// ---------------------------------------------------------------------------

/// How the process exposes itself. These are image-internal (identical across
/// deployments), so they come from config defaults or `SOVEREIGN_NOTES__SERVER__*` overrides
/// set by the image.
///
/// **Do not put a `server/*` leaf in sovereign-config.** That is a convention, not
/// an enforced boundary: the sovereign layer is merged wholesale, so a `server/*`
/// leaf would be picked up like any other. The image's `SOVEREIGN_NOTES__SERVER__*` env vars
/// out-rank it for `tls-cert`, `tls-key` and `static-dir` (env is the top layer),
/// but `http-port` has no such override and a remote value would win over the
/// default. Deliberately unenforced: no `server` branch exists in either env
/// subtree, and write access to it already implies control of `database/password`,
/// so this is a tidiness boundary rather than a security one.
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct ServerConfig {
    /// Plain-HTTP listen port, used only when TLS is not configured.
    pub http_port: u16,
    /// PEM certificate path; when set together with `tls-key`, the server binds
    /// TLS on `:443` instead of plain HTTP.
    #[serde(default, deserialize_with = "blank_as_none")]
    pub tls_cert: Option<PathBuf>,
    #[serde(default, deserialize_with = "blank_as_none")]
    pub tls_key: Option<PathBuf>,
    /// When set, the SPA is served from this directory with an `index.html` fallback.
    #[serde(default, deserialize_with = "blank_as_none")]
    pub static_dir: Option<PathBuf>,
}

impl ServerConfig {
    /// The cert/key pair when both are configured, else `None` (plain HTTP).
    ///
    /// `validate` guarantees the pair is all-or-nothing, so a lone value never
    /// reaches here.
    pub fn tls_pair(&self) -> Option<(&PathBuf, &PathBuf)> {
        self.tls_cert.as_ref().zip(self.tls_key.as_ref())
    }
}

impl ValidatedConfig for ServerConfig {
    fn validate(&self) -> Result<(), ConfigError> {
        match (&self.tls_cert, &self.tls_key) {
            (Some(_), None) => Err(ConfigError::invalid(
                "server.tls-key",
                "required when `server.tls-cert` is set",
            )),
            (None, Some(_)) => Err(ConfigError::invalid(
                "server.tls-cert",
                "required when `server.tls-key` is set",
            )),
            _ => Ok(()),
        }
    }
}

#[cfg(test)]
mod tests;
