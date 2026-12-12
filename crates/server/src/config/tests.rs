//! Per-DTO config tests.
//!
//! These drive the real layering (in-memory defaults + the `SOVEREIGN_NOTES__` environment
//! source) but inject the environment map explicitly rather than mutating the
//! process environment, so the tests stay deterministic under parallel execution.

use std::collections::HashMap;

use super::*;

/// Build a `config::Config` from the real defaults plus an injected env map,
/// exactly as `build_config` does minus the sovereign-config layer.
fn cfg(entries: &[(&str, &str)]) -> Config {
    let source: HashMap<String, String> = entries
        .iter()
        .map(|(key, value)| ((*key).to_string(), (*value).to_string()))
        .collect();
    apply_defaults(Config::builder())
        .expect("defaults should apply")
        // Wrapped exactly as `build_config` wraps it, so tests exercise trimming.
        .add_source(Trimmed(env_source().source(Some(source))))
        .build()
        .expect("config should build")
}

/// As [`cfg`], but with a stand-in for the sovereign-config layer between the
/// defaults and the env source — the same order, and the same `Trimmed` wrapper,
/// that `build_config` uses when an access URL is present. Keys are the canonical
/// dotted paths the real source emits (`observability.metrics-addr`).
fn cfg_with_sovereign(sovereign: &[(&str, &str)], env: &[(&str, &str)]) -> Config {
    let mut layer = Config::builder();
    for (key, value) in sovereign {
        layer = layer
            .set_override(*key, *value)
            .expect("sovereign fixture leaf should set");
    }
    let layer = layer.build().expect("sovereign fixture should build");

    let source: HashMap<String, String> = env
        .iter()
        .map(|(key, value)| ((*key).to_string(), (*value).to_string()))
        .collect();
    apply_defaults(Config::builder())
        .expect("defaults should apply")
        .add_source(Trimmed(layer))
        .add_source(Trimmed(env_source().source(Some(source))))
        .build()
        .expect("config should build")
}

fn database_env() -> Vec<(&'static str, &'static str)> {
    vec![
        ("SOVEREIGN_NOTES__DATABASE__HOST", "postgres"),
        ("SOVEREIGN_NOTES__DATABASE__NAME", "sovereign_notes"),
        ("SOVEREIGN_NOTES__DATABASE__USER", "sovereign_notes"),
        ("SOVEREIGN_NOTES__DATABASE__PASSWORD", "s3cret"),
    ]
}

fn oidc_env() -> Vec<(&'static str, &'static str)> {
    vec![
        (
            "SOVEREIGN_NOTES__OIDC__ISSUER-URL",
            "https://auth.example/app/o/sovereign-notes/",
        ),
        (
            "SOVEREIGN_NOTES__OIDC__CLIENT-ID",
            "sovereign-notes-browser",
        ),
        (
            "SOVEREIGN_NOTES__OIDC__REDIRECT-URI",
            "https://sovereign-notes.example/auth/callback",
        ),
        (
            "SOVEREIGN_NOTES__OIDC__REQUIRED-SCOPE",
            "sovereign-notes:prod:access",
        ),
    ]
}

fn with(
    base: Vec<(&'static str, &'static str)>,
    extra: &[(&'static str, &'static str)],
) -> Vec<(&'static str, &'static str)> {
    let mut all = base;
    all.extend_from_slice(extra);
    all
}

// ---------------------------------------------------------------------------
// database
// ---------------------------------------------------------------------------

#[test]
fn database_maps_kebab_keys_and_coerces_port_default() {
    let config = cfg(&database_env());
    let database: DatabaseConfig =
        load_group(&config, "database").expect("database group should load");

    assert_eq!(database.host, "postgres");
    assert_eq!(database.name, "sovereign_notes");
    assert_eq!(database.user, "sovereign_notes");
    assert_eq!(database.password, "s3cret");
    // Text leaf from the defaults layer coerced into a real u16.
    assert_eq!(database.port, 5432);
}

#[test]
fn database_port_coerces_from_text_leaf() {
    let config = cfg(&with(
        database_env(),
        &[("SOVEREIGN_NOTES__DATABASE__PORT", "6543")],
    ));
    let database: DatabaseConfig = load_group(&config, "database").expect("should load");

    assert_eq!(database.port, 6543);
}

#[test]
fn database_port_that_is_not_a_u16_fails_to_deserialize() {
    let config = cfg(&with(
        database_env(),
        &[("SOVEREIGN_NOTES__DATABASE__PORT", "not-a-port")],
    ));
    let error = load_group::<DatabaseConfig>(&config, "database")
        .expect_err("non-numeric port should be rejected");

    assert!(
        matches!(error, ConfigError::Load { ref group, .. } if group == "database"),
        "expected a Load error, got: {error}"
    );
}

#[test]
fn database_missing_required_field_is_rejected() {
    // No password leaf anywhere.
    let config = cfg(&[
        ("SOVEREIGN_NOTES__DATABASE__HOST", "postgres"),
        ("SOVEREIGN_NOTES__DATABASE__NAME", "sovereign_notes"),
        ("SOVEREIGN_NOTES__DATABASE__USER", "sovereign_notes"),
    ]);
    let error = load_group::<DatabaseConfig>(&config, "database")
        .expect_err("missing password should be rejected");

    assert!(matches!(error, ConfigError::Load { .. }));
    assert!(
        error.to_string().contains("password"),
        "error should name the missing field: {error}"
    );
}

#[test]
fn database_blank_password_is_rejected_by_validate() {
    let config = cfg(&with(
        database_env(),
        &[("SOVEREIGN_NOTES__DATABASE__PASSWORD", "   ")],
    ));
    let error = load_group::<DatabaseConfig>(&config, "database")
        .expect_err("blank password should be rejected");

    match error {
        ConfigError::Invalid { ref path, .. } => assert_eq!(path, "database.password"),
        other => panic!("expected Invalid, got: {other}"),
    }
    // The offending value must never appear in the message.
    assert!(!error.to_string().contains("   "));
}

// ---------------------------------------------------------------------------
// oidc
// ---------------------------------------------------------------------------

#[test]
fn oidc_maps_kebab_keys_into_rich_types() {
    let config = cfg(&oidc_env());
    let oidc: OidcConfig = load_group(&config, "oidc").expect("oidc group should load");

    assert_eq!(
        oidc.issuer_url.as_str(),
        "https://auth.example/app/o/sovereign-notes/"
    );
    assert_eq!(oidc.client_id, "sovereign-notes-browser");
    assert_eq!(
        oidc.redirect_uri.as_str(),
        "https://sovereign-notes.example/auth/callback"
    );
    assert_eq!(oidc.required_scope, "sovereign-notes:prod:access");
    // Optional leaves absent → None, not an error.
    assert!(oidc.authorize_url.is_none());
    assert!(oidc.end_session_url.is_none());
}

/// #274 unified the SPA and Android clients, so `oidc/android/*` is gone. A
/// stale leaf left behind in a sovereign-config subtree must not fail the load —
/// the group has to stay deserializable through the rollout.
#[test]
fn oidc_ignores_retired_android_subtree() {
    let config = cfg(&with(
        oidc_env(),
        &[
            (
                "SOVEREIGN_NOTES__OIDC__ANDROID__CLIENT-ID",
                "sovereign-notes-android",
            ),
            (
                "SOVEREIGN_NOTES__OIDC__ANDROID__ISSUER-URL",
                "https://auth.example/app/o/sovereign-notes-android/",
            ),
        ],
    ));
    let oidc: OidcConfig = load_group(&config, "oidc").expect("stale android leaves are ignored");

    assert_eq!(oidc.client_id, "sovereign-notes-browser");
}

/// The client secret is no longer part of the model: the unified client is
/// public (PKCE), so a leftover `oidc/client-secret` leaf is inert.
#[test]
fn oidc_ignores_retired_client_secret() {
    let config = cfg(&with(
        oidc_env(),
        &[("SOVEREIGN_NOTES__OIDC__CLIENT-SECRET", "shhh")],
    ));
    let oidc: OidcConfig = load_group(&config, "oidc").expect("stale client-secret is ignored");

    assert_eq!(oidc.client_id, "sovereign-notes-browser");
}

#[test]
fn oidc_blank_optional_leaves_are_treated_as_absent() {
    // Deploy tooling renders unset values as empty strings; blank must mean
    // "absent", not "invalid URL", or the server would refuse to start.
    let config = cfg(&with(
        oidc_env(),
        &[
            ("SOVEREIGN_NOTES__OIDC__AUTHORIZE-URL", ""),
            ("SOVEREIGN_NOTES__OIDC__END-SESSION-URL", "   "),
        ],
    ));
    let oidc: OidcConfig = load_group(&config, "oidc").expect("blank optionals should load");

    assert!(oidc.authorize_url.is_none());
    assert!(oidc.end_session_url.is_none());
}

#[test]
fn observability_blank_otlp_endpoint_disables_export() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev"),
        ("SOVEREIGN_NOTES__OBSERVABILITY__OTLP-ENDPOINT", ""),
    ]);
    let observability: ObservabilityConfig =
        load_group(&config, "observability").expect("blank endpoint should load");

    assert!(observability.otlp_endpoint.is_none());
}

#[test]
fn oidc_malformed_url_fails_to_deserialize() {
    let config = cfg(&with(
        oidc_env(),
        &[("SOVEREIGN_NOTES__OIDC__ISSUER-URL", "not a url")],
    ));
    let error =
        load_group::<OidcConfig>(&config, "oidc").expect_err("malformed URL should be rejected");

    assert!(
        matches!(error, ConfigError::Load { ref group, .. } if group == "oidc"),
        "expected a Load error, got: {error}"
    );
}

#[test]
fn oidc_missing_client_id_is_rejected() {
    let without_client_id: Vec<_> = oidc_env()
        .into_iter()
        .filter(|(key, _)| *key != "SOVEREIGN_NOTES__OIDC__CLIENT-ID")
        .collect();
    let error = load_group::<OidcConfig>(&cfg(&without_client_id), "oidc")
        .expect_err("missing client-id should be rejected");

    assert!(matches!(error, ConfigError::Load { .. }));
    assert!(
        error.to_string().contains("client-id"),
        "error should name the missing leaf: {error}"
    );
}

#[test]
fn oidc_blank_required_scope_is_rejected() {
    let config = cfg(&with(
        oidc_env(),
        &[("SOVEREIGN_NOTES__OIDC__REQUIRED-SCOPE", "")],
    ));
    let error = load_group::<OidcConfig>(&config, "oidc").expect_err("blank scope rejected");

    match error {
        ConfigError::Invalid { ref path, .. } => assert_eq!(path, "oidc.required-scope"),
        other => panic!("expected Invalid, got: {other}"),
    }
}

// ---------------------------------------------------------------------------
// observability
// ---------------------------------------------------------------------------

#[test]
fn observability_defaults_apply_when_only_environment_is_set() {
    let config = cfg(&[("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "production")]);
    let observability: ObservabilityConfig =
        load_group(&config, "observability").expect("should load");

    assert_eq!(observability.environment, "production");
    assert_eq!(observability.otlp_protocol, "grpc");
    assert_eq!(observability.otlp_timeout_ms, 2000);
    assert_eq!(observability.service_name, "sovereign-notes");
    assert_eq!(
        observability.metrics_socket_addr(),
        Some("0.0.0.0:9090".parse().expect("default addr"))
    );
    // No endpoint configured → OTLP export stays off.
    assert!(observability.otlp_endpoint.is_none());
    assert_eq!(observability.otlp_timeout().as_millis(), 2000);
}

#[test]
fn observability_environment_overrides_defaults() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev"),
        (
            "SOVEREIGN_NOTES__OBSERVABILITY__OTLP-ENDPOINT",
            "http://alloy:4317/",
        ),
        ("SOVEREIGN_NOTES__OBSERVABILITY__OTLP-TIMEOUT-MS", "5000"),
        (
            "SOVEREIGN_NOTES__OBSERVABILITY__SERVICE-NAME",
            "sovereign-notes-dev",
        ),
        (
            "SOVEREIGN_NOTES__OBSERVABILITY__METRICS-ADDR",
            "127.0.0.1:9111",
        ),
    ]);
    let observability: ObservabilityConfig =
        load_group(&config, "observability").expect("should load");

    assert_eq!(
        observability
            .otlp_endpoint
            .as_ref()
            .expect("endpoint")
            .as_str(),
        "http://alloy:4317/"
    );
    assert_eq!(observability.otlp_timeout_ms, 5000);
    assert_eq!(observability.service_name, "sovereign-notes-dev");
    assert_eq!(
        observability.metrics_socket_addr(),
        Some("127.0.0.1:9111".parse().expect("addr"))
    );
}

#[test]
fn observability_missing_environment_is_rejected() {
    let error = load_group::<ObservabilityConfig>(&cfg(&[]), "observability")
        .expect_err("missing environment should be rejected");

    assert!(matches!(error, ConfigError::Load { .. }));
    assert!(
        error.to_string().contains("environment"),
        "error should name the missing leaf: {error}"
    );
}

#[test]
fn observability_non_numeric_timeout_fails_to_deserialize() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev"),
        ("SOVEREIGN_NOTES__OBSERVABILITY__OTLP-TIMEOUT-MS", "soon"),
    ]);
    let error = load_group::<ObservabilityConfig>(&config, "observability")
        .expect_err("non-numeric timeout should be rejected");

    assert!(matches!(error, ConfigError::Load { .. }));
}

#[test]
fn observability_rejects_unsupported_otlp_protocol() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev"),
        (
            "SOVEREIGN_NOTES__OBSERVABILITY__OTLP-PROTOCOL",
            "http/protobuf",
        ),
    ]);
    let error = load_group::<ObservabilityConfig>(&config, "observability")
        .expect_err("only grpc is supported");

    match error {
        ConfigError::Invalid { ref path, .. } => {
            assert_eq!(path, "observability.otlp-protocol");
        }
        other => panic!("expected Invalid, got: {other}"),
    }
}

#[test]
fn observability_rejects_malformed_metrics_addr() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev"),
        (
            "SOVEREIGN_NOTES__OBSERVABILITY__METRICS-ADDR",
            "nine thousand",
        ),
    ]);
    let error = load_group::<ObservabilityConfig>(&config, "observability")
        .expect_err("malformed metrics addr should be rejected");

    match error {
        ConfigError::Invalid { ref path, .. } => {
            assert_eq!(path, "observability.metrics-addr");
        }
        other => panic!("expected Invalid, got: {other}"),
    }
}

#[test]
fn observability_metrics_can_be_disabled() {
    for value in ["disabled", "DISABLED", ""] {
        let config = cfg(&[
            ("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev"),
            ("SOVEREIGN_NOTES__OBSERVABILITY__METRICS-ADDR", value),
        ]);
        let observability: ObservabilityConfig =
            load_group(&config, "observability").expect("disabled metrics is valid");

        assert_eq!(
            observability.metrics_socket_addr(),
            None,
            "metrics-addr={value:?} should disable the listener"
        );
    }
}

/// #417: unset means "the same filter as stdout", which the telemetry module
/// resolves — so the group itself carries nothing.
#[test]
fn observability_otlp_log_filter_defaults_to_unset() {
    for extra in [
        &[][..],
        &[("SOVEREIGN_NOTES__OBSERVABILITY__OTLP-LOG-FILTER", "  ")][..],
    ] {
        let mut entries = vec![("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev")];
        entries.extend_from_slice(extra);
        let observability: ObservabilityConfig =
            load_group(&cfg(&entries), "observability").expect("should load");
        assert!(observability.otlp_log_filter.is_none(), "{extra:?}");
    }

    let defaults = crate::observability::LogFilters::new(None, None);
    assert_eq!(
        defaults,
        crate::observability::LogFilters::new(None, Some("")),
        "an unset filter is the stdout filter"
    );
}

#[test]
fn observability_otlp_log_filter_parses_from_env_and_sovereign() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev"),
        (
            "SOVEREIGN_NOTES__OBSERVABILITY__OTLP-LOG-FILTER",
            "server=debug,tower_http=warn",
        ),
    ]);
    let observability: ObservabilityConfig =
        load_group(&config, "observability").expect("should load");
    assert_eq!(
        observability.otlp_log_filter.as_deref(),
        Some("server=debug,tower_http=warn")
    );

    let config = cfg_with_sovereign(
        &[
            ("observability.environment", "dev"),
            ("observability.otlp-log-filter", "server=warn"),
        ],
        &[],
    );
    let observability: ObservabilityConfig =
        load_group(&config, "observability").expect("should load");
    assert_eq!(
        observability.otlp_log_filter.as_deref(),
        Some("server=warn")
    );
}

#[test]
fn observability_rejects_an_invalid_otlp_log_filter() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev"),
        (
            "SOVEREIGN_NOTES__OBSERVABILITY__OTLP-LOG-FILTER",
            "server=loudly",
        ),
    ]);
    let error = load_group::<ObservabilityConfig>(&config, "observability")
        .expect_err("an unparseable directive should fail startup");

    match error {
        ConfigError::Invalid { ref path, .. } => {
            assert_eq!(path, "observability.otlp-log-filter");
        }
        other => panic!("expected Invalid, got: {other}"),
    }
}

// ---------------------------------------------------------------------------
// android
// ---------------------------------------------------------------------------

#[test]
fn android_defaults_to_unconfigured_assetlinks() {
    let android: AndroidConfig = load_group(&cfg(&[]), "android").expect("android group defaults");

    assert!(android.assetlinks_json().is_none());
}

#[test]
fn android_accepts_valid_assetlinks_json() {
    let json = r#"[{"relation":["delegate_permission/common.handle_all_urls"]}]"#;
    let config = cfg(&[("SOVEREIGN_NOTES__ANDROID__ASSETLINKS-JSON", json)]);
    let android: AndroidConfig = load_group(&config, "android").expect("valid JSON should load");

    assert_eq!(android.assetlinks_json(), Some(json));
}

#[test]
fn android_rejects_malformed_assetlinks_json() {
    let config = cfg(&[("SOVEREIGN_NOTES__ANDROID__ASSETLINKS-JSON", "{not json")]);
    let error =
        load_group::<AndroidConfig>(&config, "android").expect_err("malformed JSON rejected");

    match error {
        ConfigError::Invalid {
            ref path,
            ref reason,
        } => {
            assert_eq!(path, "android.assetlinks-json");
            assert_eq!(reason, "must be valid JSON");
        }
        other => panic!("expected Invalid, got: {other}"),
    }
}

// ---------------------------------------------------------------------------
// realtime
// ---------------------------------------------------------------------------

/// The flag ships **on**: an operator has to ask for the old shape.
#[test]
fn realtime_coalesce_replay_defaults_to_on() {
    let realtime: RealtimeConfig =
        load_group(&cfg(&[]), "realtime").expect("realtime group defaults");

    assert!(realtime.coalesce_replay);
}

/// Every leaf is text in sovereign-config, so the rollback switch has to work
/// when written as a string — in either spelling of the env key.
#[test]
fn realtime_coalesce_replay_can_be_turned_off_from_a_text_leaf() {
    for key in [
        "SOVEREIGN_NOTES__REALTIME__COALESCE-REPLAY",
        "SOVEREIGN_NOTES__REALTIME__COALESCE_REPLAY",
    ] {
        let realtime: RealtimeConfig =
            load_group(&cfg(&[(key, "false")]), "realtime").expect("false should load");
        assert!(!realtime.coalesce_replay, "{key} should turn it off");
    }
}

/// The real leaf, as written to sovereign-config at
/// `/sovereign-notes/<env>/server/realtime/coalesce-replay`, is read from the
/// sovereign layer — in both settings.
#[test]
fn realtime_flag_is_read_from_the_sovereign_layer() {
    for (leaf, expected) in [("true", true), ("false", false)] {
        let config = cfg_with_sovereign(&[("realtime.coalesce-replay", leaf)], &[]);
        let realtime: RealtimeConfig =
            load_group(&config, "realtime").expect("sovereign value loads");

        assert_eq!(
            realtime.coalesce_replay, expected,
            "sovereign leaf `{leaf}`"
        );
    }
}

/// Env out-ranks sovereign-config, so an operator can force the rollback shape
/// on one container without touching the shared subtree.
#[test]
fn realtime_env_override_beats_the_sovereign_value() {
    let config = cfg_with_sovereign(
        &[("realtime.coalesce-replay", "true")],
        &[("SOVEREIGN_NOTES__REALTIME__COALESCE_REPLAY", "false")],
    );
    let realtime: RealtimeConfig = load_group(&config, "realtime").expect("env override loads");

    assert!(!realtime.coalesce_replay);
}

/// The sovereign layer is merged wholesale, so a `realtime` branch that exists
/// only for some later leaf must not silently drop the flag back to `false`.
#[test]
fn realtime_branch_without_the_flag_still_means_on() {
    let config = cfg_with_sovereign(&[("realtime.some-later-leaf", "x")], &[]);
    let realtime: RealtimeConfig =
        load_group(&config, "realtime").expect("a branch without the flag still loads");

    assert!(realtime.coalesce_replay);
}

/// A leaf that is not a boolean fails startup rather than being read as `false`
/// — a typo'd flag must not silently roll the change back.
#[test]
fn realtime_non_boolean_flag_fails_to_deserialize() {
    let config = cfg(&[("SOVEREIGN_NOTES__REALTIME__COALESCE-REPLAY", "yes-please")]);
    let error =
        load_group::<RealtimeConfig>(&config, "realtime").expect_err("non-boolean is rejected");

    match error {
        ConfigError::Load { ref group, .. } => assert_eq!(group, "realtime"),
        other => panic!("expected Load, got: {other}"),
    }
}

/// The mirror image of `coalesce-replay` (#342): compression ships **off**, so
/// the stack swap reaches a deployed environment inert and an operator has to
/// ask for it.
#[test]
fn realtime_compression_defaults_to_off() {
    let realtime: RealtimeConfig =
        load_group(&cfg(&[]), "realtime").expect("realtime group defaults");

    assert!(!realtime.compression);
}

/// Every leaf is text in sovereign-config, so the switch that turns #342 on in
/// dev has to work written as a string. Unlike `coalesce-replay` the key is a
/// single word, so there is no kebab/underscore pair to cover.
#[test]
fn realtime_compression_can_be_turned_on_from_a_text_leaf() {
    let realtime: RealtimeConfig = load_group(
        &cfg(&[("SOVEREIGN_NOTES__REALTIME__COMPRESSION", "true")]),
        "realtime",
    )
    .expect("true should load");

    assert!(realtime.compression);
}

/// The real leaf at `/sovereign-notes/<env>/server/realtime/compression`, read from
/// the sovereign layer in both settings.
#[test]
fn realtime_compression_is_read_from_the_sovereign_layer() {
    for (leaf, expected) in [("true", true), ("false", false)] {
        let config = cfg_with_sovereign(&[("realtime.compression", leaf)], &[]);
        let realtime: RealtimeConfig =
            load_group(&config, "realtime").expect("sovereign value loads");

        assert_eq!(realtime.compression, expected, "sovereign leaf `{leaf}`");
    }
}

/// Env out-ranks sovereign-config, so one container can be rolled back off
/// compression without touching the shared subtree — the stack-swap escape
/// hatch #342 exists for.
#[test]
fn realtime_compression_env_override_beats_the_sovereign_value() {
    let config = cfg_with_sovereign(
        &[("realtime.compression", "true")],
        &[("SOVEREIGN_NOTES__REALTIME__COMPRESSION", "false")],
    );
    let realtime: RealtimeConfig = load_group(&config, "realtime").expect("env override loads");

    assert!(!realtime.compression);
}

/// Both realtime flags are independent: a subtree carrying only one must not
/// disturb the other's default.
#[test]
fn realtime_flags_do_not_default_each_other() {
    let compression_only = cfg_with_sovereign(&[("realtime.compression", "true")], &[]);
    let realtime: RealtimeConfig =
        load_group(&compression_only, "realtime").expect("compression-only branch loads");
    assert!(realtime.compression);
    assert!(
        realtime.coalesce_replay,
        "compression must not disturb coalesce-replay's default"
    );

    let coalesce_only = cfg_with_sovereign(&[("realtime.coalesce-replay", "false")], &[]);
    let realtime: RealtimeConfig =
        load_group(&coalesce_only, "realtime").expect("coalesce-only branch loads");
    assert!(!realtime.coalesce_replay);
    assert!(
        !realtime.compression,
        "coalesce-replay must not disturb compression's default"
    );
}

/// A typo'd compression leaf fails startup rather than being read as `false` —
/// an operator who asked for compression must not get it silently ignored.
///
/// Note what this does *not* claim: the permissive spellings are accepted, so
/// `on` / `yes` / `1` all deserialize to `true` rather than failing. Only a
/// value that is not a boolean in any spelling is rejected.
#[test]
fn realtime_non_boolean_compression_fails_to_deserialize() {
    let config = cfg(&[("SOVEREIGN_NOTES__REALTIME__COMPRESSION", "yes-please")]);
    let error =
        load_group::<RealtimeConfig>(&config, "realtime").expect_err("non-boolean is rejected");

    match error {
        ConfigError::Load { ref group, .. } => assert_eq!(group, "realtime"),
        other => panic!("expected Load, got: {other}"),
    }
}

/// The permissive spellings above, pinned — so the claim in
/// `realtime_non_boolean_compression_fails_to_deserialize` stays honest if the
/// `config` crate's coercion ever changes.
#[test]
fn realtime_compression_accepts_the_permissive_boolean_spellings() {
    for leaf in ["on", "yes", "1", "TRUE"] {
        let realtime: RealtimeConfig = load_group(
            &cfg(&[("SOVEREIGN_NOTES__REALTIME__COMPRESSION", leaf)]),
            "realtime",
        )
        .unwrap_or_else(|error| panic!("`{leaf}` should coerce: {error}"));
        assert!(realtime.compression, "`{leaf}` should mean on");
    }
}

// ---------------------------------------------------------------------------
// server
// ---------------------------------------------------------------------------

#[test]
fn server_defaults_to_http_on_8080_with_no_tls_or_static() {
    let server: ServerConfig = load_group(&cfg(&[]), "server").expect("server group defaults");

    assert_eq!(server.http_port, 8080);
    assert!(server.tls_pair().is_none());
    assert!(server.static_dir.is_none());
}

#[test]
fn server_maps_kebab_keys_and_coerces_port() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES__SERVER__HTTP-PORT", "9000"),
        ("SOVEREIGN_NOTES__SERVER__TLS-CERT", "/app/cert.pem"),
        ("SOVEREIGN_NOTES__SERVER__TLS-KEY", "/app/key.pem"),
        ("SOVEREIGN_NOTES__SERVER__STATIC-DIR", "/app/dist"),
    ]);
    let server: ServerConfig = load_group(&config, "server").expect("should load");

    assert_eq!(server.http_port, 9000);
    let (cert, key) = server.tls_pair().expect("tls pair present");
    assert_eq!(cert.as_os_str(), "/app/cert.pem");
    assert_eq!(key.as_os_str(), "/app/key.pem");
    assert_eq!(
        server.static_dir.as_deref().map(|p| p.to_str().unwrap()),
        Some("/app/dist")
    );
}

#[test]
fn server_non_numeric_port_fails_to_deserialize() {
    let config = cfg(&[("SOVEREIGN_NOTES__SERVER__HTTP-PORT", "https")]);
    let error =
        load_group::<ServerConfig>(&config, "server").expect_err("non-numeric port rejected");

    assert!(matches!(error, ConfigError::Load { .. }));
}

#[test]
fn server_tls_cert_without_key_is_rejected() {
    let config = cfg(&[("SOVEREIGN_NOTES__SERVER__TLS-CERT", "/app/cert.pem")]);
    let error = load_group::<ServerConfig>(&config, "server").expect_err("lone cert rejected");

    match error {
        ConfigError::Invalid { ref path, .. } => assert_eq!(path, "server.tls-key"),
        other => panic!("expected Invalid, got: {other}"),
    }
}

#[test]
fn server_tls_key_without_cert_is_rejected() {
    let config = cfg(&[("SOVEREIGN_NOTES__SERVER__TLS-KEY", "/app/key.pem")]);
    let error = load_group::<ServerConfig>(&config, "server").expect_err("lone key rejected");

    match error {
        ConfigError::Invalid { ref path, .. } => assert_eq!(path, "server.tls-cert"),
        other => panic!("expected Invalid, got: {other}"),
    }
}

#[test]
fn server_blank_tls_and_static_are_treated_as_absent() {
    // The image sets these; a bare/local run leaves them blank → plain HTTP, no SPA.
    let config = cfg(&[
        ("SOVEREIGN_NOTES__SERVER__TLS-CERT", ""),
        ("SOVEREIGN_NOTES__SERVER__TLS-KEY", ""),
        ("SOVEREIGN_NOTES__SERVER__STATIC-DIR", "   "),
    ]);
    let server: ServerConfig = load_group(&config, "server").expect("blank optionals load");

    assert!(server.tls_pair().is_none());
    assert!(server.static_dir.is_none());
}

// ---------------------------------------------------------------------------
// whitespace trimming
// ---------------------------------------------------------------------------

/// The motivating case: JWT validation splits the token's `scope` claim on
/// whitespace and compares whole values, so a `required-scope` with a stray space
/// can never match — every user gets 403 while startup, the deploy health gate and
/// CI all report green. Trimming at the source makes that unrepresentable.
#[test]
fn required_scope_with_surrounding_whitespace_is_trimmed() {
    let config = cfg(&with(
        oidc_env(),
        &[(
            "SOVEREIGN_NOTES__OIDC__REQUIRED-SCOPE",
            "  sovereign-notes:dev:access\n",
        )],
    ));
    let oidc: OidcConfig = load_group(&config, "oidc").expect("should load");

    assert_eq!(oidc.required_scope, "sovereign-notes:dev:access");
    // The comparison auth.rs performs must now succeed.
    assert!(
        "openid profile sovereign-notes:dev:access"
            .split_whitespace()
            .any(|value| value == oidc.required_scope)
    );
}

/// Trimming is applied to every string leaf, not a curated list — including
/// secrets, where surrounding whitespace is a paste artefact rather than intent.
#[test]
fn every_string_leaf_is_trimmed_including_secrets() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES__DATABASE__HOST", "  postgres  "),
        ("SOVEREIGN_NOTES__DATABASE__NAME", "\tsovereign_notes\n"),
        ("SOVEREIGN_NOTES__DATABASE__USER", " sovereign_notes "),
        ("SOVEREIGN_NOTES__DATABASE__PASSWORD", "  s3cret\n"),
        ("SOVEREIGN_NOTES__DATABASE__PORT", "  6543  "),
    ]);
    let database: DatabaseConfig = load_group(&config, "database").expect("should load");

    assert_eq!(database.host, "postgres");
    assert_eq!(database.name, "sovereign_notes");
    assert_eq!(database.user, "sovereign_notes");
    assert_eq!(database.password, "s3cret");
    // Trimming happens before coercion, so a padded number still parses.
    assert_eq!(database.port, 6543);
}

/// Trimming must not turn a whitespace-only value into a silently accepted one:
/// it becomes empty, which `validate` still rejects by field path.
#[test]
fn whitespace_only_value_is_still_rejected() {
    let config = cfg(&with(
        oidc_env(),
        &[("SOVEREIGN_NOTES__OIDC__CLIENT-ID", "   \n ")],
    ));
    let error = load_group::<OidcConfig>(&config, "oidc").expect_err("blank client id rejected");

    match error {
        ConfigError::Invalid { ref path, .. } => assert_eq!(path, "oidc.client-id"),
        other => panic!("expected Invalid, got: {other}"),
    }
}

/// A trailing newline is the common real-world case — the dev `assetlinks-json`
/// leaf carried one from the value it was migrated from.
#[test]
fn trailing_newline_on_a_json_leaf_is_trimmed() {
    let json = r#"[{"relation":["delegate_permission/common.handle_all_urls"]}]"#;
    let padded = format!("{json}\n");
    let config = cfg(&[("SOVEREIGN_NOTES__ANDROID__ASSETLINKS-JSON", padded.as_str())]);
    let android: AndroidConfig = load_group(&config, "android").expect("should load");

    assert_eq!(android.assetlinks_json(), Some(json));
}

// ---------------------------------------------------------------------------
// shell-safe env names
// ---------------------------------------------------------------------------

/// Canonical leaf keys are kebab-case to match sovereign-config paths, but `-` is
/// not legal in a POSIX shell variable name — `SOVEREIGN_NOTES__OBSERVABILITY__METRICS-ADDR=x`
/// is parsed as a command, not an assignment. Every multi-word leaf therefore also
/// accepts the snake_case form via `#[serde(alias = …)]`.
///
/// This exercises **every** multi-word leaf, so a new field added without an alias
/// fails here rather than silently breaking `cargo run` for local dev.
#[test]
fn every_multi_word_leaf_accepts_a_shell_safe_snake_case_name() {
    // oidc
    let oidc: OidcConfig = load_group(
        &cfg(&[
            (
                "SOVEREIGN_NOTES__OIDC__ISSUER_URL",
                "https://auth.example/o/sovereign-notes/",
            ),
            (
                "SOVEREIGN_NOTES__OIDC__AUTHORIZE_URL",
                "https://auth.example/authorize",
            ),
            ("SOVEREIGN_NOTES__OIDC__CLIENT_ID", "browser"),
            (
                "SOVEREIGN_NOTES__OIDC__REDIRECT_URI",
                "https://v.example/auth/callback",
            ),
            (
                "SOVEREIGN_NOTES__OIDC__REQUIRED_SCOPE",
                "sovereign-notes:prod:access",
            ),
            (
                "SOVEREIGN_NOTES__OIDC__END_SESSION_URL",
                "https://auth.example/logout",
            ),
        ]),
        "oidc",
    )
    .expect("snake_case oidc leaves should load");
    assert_eq!(oidc.client_id, "browser");
    assert_eq!(oidc.required_scope, "sovereign-notes:prod:access");
    assert!(oidc.authorize_url.is_some());
    assert!(oidc.end_session_url.is_some());

    // observability
    let observability: ObservabilityConfig = load_group(
        &cfg(&[
            ("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev"),
            (
                "SOVEREIGN_NOTES__OBSERVABILITY__OTLP_ENDPOINT",
                "http://alloy:4317/",
            ),
            ("SOVEREIGN_NOTES__OBSERVABILITY__OTLP_PROTOCOL", "grpc"),
            ("SOVEREIGN_NOTES__OBSERVABILITY__OTLP_TIMEOUT_MS", "7000"),
            (
                "SOVEREIGN_NOTES__OBSERVABILITY__SERVICE_NAME",
                "sovereign-notes-snake",
            ),
            (
                "SOVEREIGN_NOTES__OBSERVABILITY__METRICS_ADDR",
                "127.0.0.1:9111",
            ),
        ]),
        "observability",
    )
    .expect("snake_case observability leaves should load");
    assert_eq!(observability.otlp_timeout_ms, 7000);
    assert_eq!(observability.service_name, "sovereign-notes-snake");
    assert_eq!(
        observability.metrics_socket_addr(),
        Some("127.0.0.1:9111".parse().expect("addr"))
    );
    assert!(observability.otlp_endpoint.is_some());

    // android
    let android: AndroidConfig = load_group(
        &cfg(&[("SOVEREIGN_NOTES__ANDROID__ASSETLINKS_JSON", "[]")]),
        "android",
    )
    .expect("snake_case android leaf should load");
    assert_eq!(android.assetlinks_json(), Some("[]"));

    // server
    let server: ServerConfig = load_group(
        &cfg(&[
            ("SOVEREIGN_NOTES__SERVER__HTTP_PORT", "9001"),
            ("SOVEREIGN_NOTES__SERVER__TLS_CERT", "/app/cert.pem"),
            ("SOVEREIGN_NOTES__SERVER__TLS_KEY", "/app/key.pem"),
            ("SOVEREIGN_NOTES__SERVER__STATIC_DIR", "/app/dist"),
        ]),
        "server",
    )
    .expect("snake_case server leaves should load");
    assert_eq!(server.http_port, 9001);
    assert!(server.tls_pair().is_some());
    assert!(server.static_dir.is_some());
}

/// Both spellings must reach the same field — kebab for sovereign-config/compose
/// parity, snake for shell assignment.
#[test]
fn kebab_and_snake_names_are_interchangeable() {
    let kebab: ServerConfig = load_group(
        &cfg(&[("SOVEREIGN_NOTES__SERVER__HTTP-PORT", "9100")]),
        "server",
    )
    .expect("kebab loads");
    let snake: ServerConfig = load_group(
        &cfg(&[("SOVEREIGN_NOTES__SERVER__HTTP_PORT", "9100")]),
        "server",
    )
    .expect("snake loads");

    assert_eq!(kebab.http_port, snake.http_port);
    assert_eq!(kebab.http_port, 9100);
}

// ---------------------------------------------------------------------------
// secret redaction
// ---------------------------------------------------------------------------

/// `ConfigError::Load` forwards `config`'s own message, which embeds the offending
/// value on a type mismatch (`invalid type: string "…", expected an integer`). What
/// keeps a secret out of that message is that every secret leaf is `String`-typed,
/// and `String` cannot fail coercion.
///
/// That invariant is what this test pins: re-typing a secret leaf as anything richer
/// would put its value straight into the startup log.
#[test]
fn secret_leaves_never_leak_their_value_in_errors() {
    const SENTINEL: &str = "s3cr3t-sentinel-value-not-a-number";

    // database/password: a value that would break any richer type still loads,
    // proving the leaf is String-typed and so cannot produce a coercion error...
    let config = cfg(&with(
        database_env(),
        &[("SOVEREIGN_NOTES__DATABASE__PASSWORD", SENTINEL)],
    ));
    let database: DatabaseConfig =
        load_group(&config, "database").expect("a String secret accepts any value");
    assert_eq!(database.password, SENTINEL);

    // ...and when a *different* field in the same group fails to coerce, the
    // resulting error must not carry the secret alongside it.
    let config = cfg(&with(
        database_env(),
        &[
            ("SOVEREIGN_NOTES__DATABASE__PASSWORD", SENTINEL),
            ("SOVEREIGN_NOTES__DATABASE__PORT", "not-a-port"),
        ],
    ));
    let error = load_group::<DatabaseConfig>(&config, "database")
        .expect_err("non-numeric port should be rejected");
    assert!(
        !error.to_string().contains(SENTINEL),
        "database/password leaked into a Load error: {error}"
    );

    // The `oidc` group no longer holds a secret (#274 made the client public),
    // so `database/password` is the only value this guarantee has to cover.
}

/// The redaction guarantee that *is* unconditional: checks I perform myself never
/// echo the value, only the field path.
#[test]
fn validate_errors_name_the_field_but_never_the_value() {
    let config = cfg(&with(
        oidc_env(),
        &[("SOVEREIGN_NOTES__OIDC__REQUIRED-SCOPE", "   ")],
    ));
    let error = load_group::<OidcConfig>(&config, "oidc").expect_err("blank scope rejected");
    assert!(error.to_string().contains("oidc.required-scope"));
    assert!(!error.to_string().contains("   "));

    // A blank client id is reported by path alone.
    let config = cfg(&with(
        oidc_env(),
        &[("SOVEREIGN_NOTES__OIDC__CLIENT-ID", " ")],
    ));
    let error = load_group::<OidcConfig>(&config, "oidc").expect_err("blank client id rejected");
    assert_eq!(
        error.to_string(),
        "invalid config `oidc.client-id`: must not be empty"
    );
}

// ---------------------------------------------------------------------------
// layering
// ---------------------------------------------------------------------------

#[test]
fn env_layer_overrides_the_defaults_layer_on_the_same_kebab_key() {
    // Same leaf, supplied by both layers: the env override must win, which only
    // holds if both layers produce the identical kebab-case key.
    let config = cfg(&[
        ("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev"),
        ("SOVEREIGN_NOTES__OBSERVABILITY__SERVICE-NAME", "overridden"),
    ]);
    let observability: ObservabilityConfig = load_group(&config, "observability").expect("loads");

    assert_eq!(observability.service_name, "overridden");
}

#[test]
fn sovereign_source_is_disabled_without_an_access_url() {
    // Guards the local-dev / e2e path: no access URL in this test process, so the
    // sovereign layer must be skipped and config must come from defaults + env.
    assert!(!sovereign_source_enabled());
}

/// Deploys used to inject `SOVEREIGN_NOTES__OBSERVABILITY__METRICS_ADDR` so the deploy script
/// and the app agreed on the listener address. Iteration 22 removed that override:
/// the script now reads the same `observability/metrics-addr` leaf through the
/// Woodpecker broker, and the app reads it from its own sovereign layer. That only
/// works if a sovereign leaf out-ranks the built-in default with no env var
/// present — which nothing asserted before.
#[test]
fn sovereign_layer_supplies_metrics_addr_with_no_env_override() {
    let env = [("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev")];

    let defaults_only: ObservabilityConfig =
        load_group(&cfg(&env), "observability").expect("loads");
    let with_sovereign: ObservabilityConfig = load_group(
        &cfg_with_sovereign(&[("observability.metrics-addr", "0.0.0.0:9191")], &env),
        "observability",
    )
    .expect("loads");

    assert_eq!(
        with_sovereign.metrics_socket_addr(),
        Some("0.0.0.0:9191".parse().expect("addr")),
        "the sovereign leaf must beat the built-in default"
    );
    assert_ne!(
        defaults_only.metrics_socket_addr(),
        with_sovereign.metrics_socket_addr(),
        "the fixture must differ from the default, or this proves nothing"
    );
}

/// The env layer is still the per-deploy escape hatch above sovereign-config —
/// removing the deploy's use of it must not quietly remove the capability.
#[test]
fn env_layer_still_overrides_the_sovereign_metrics_addr() {
    let config = cfg_with_sovereign(
        &[("observability.metrics-addr", "0.0.0.0:9191")],
        &[
            ("SOVEREIGN_NOTES__OBSERVABILITY__ENVIRONMENT", "dev"),
            (
                "SOVEREIGN_NOTES__OBSERVABILITY__METRICS_ADDR",
                "127.0.0.1:9292",
            ),
        ],
    );
    let observability: ObservabilityConfig = load_group(&config, "observability").expect("loads");

    assert_eq!(
        observability.metrics_socket_addr(),
        Some("127.0.0.1:9292".parse().expect("addr"))
    );
}

// ---------------------------------------------------------------------------
// client-telemetry.endpoint (#439)
// ---------------------------------------------------------------------------

/// Unset is off: no leaf anywhere means clients are told nothing and never
/// initialise OTLP.
#[test]
fn ingest_endpoint_is_absent_with_no_leaf() {
    let telemetry: ClientTelemetryConfig =
        load_group(&cfg(&[]), "client-telemetry").expect("group defaults");
    assert_eq!(telemetry.ingest_endpoint(), None);
}

/// Blank is how deploy tooling renders "unset", so it must read as off, not fail.
#[test]
fn blank_ingest_endpoint_is_off() {
    let telemetry: ClientTelemetryConfig = load_group(
        &cfg(&[("SOVEREIGN_NOTES__CLIENT_TELEMETRY__ENDPOINT", "  ")]),
        "client-telemetry",
    )
    .expect("blank loads");
    assert_eq!(telemetry.ingest_endpoint(), None);
}

/// Read from sovereign-config, where the deployed value lives, and needs no
/// separate switch: the endpoint being there is what turns clients on.
#[test]
fn ingest_endpoint_is_read_from_sovereign() {
    let telemetry: ClientTelemetryConfig = load_group(
        &cfg_with_sovereign(
            &[(
                "client-telemetry.endpoint",
                "https://sovereign-notes-dev.desync.link",
            )],
            &[],
        ),
        "client-telemetry",
    )
    .expect("loads");
    assert_eq!(
        telemetry.ingest_endpoint().map(Url::as_str),
        Some("https://sovereign-notes-dev.desync.link/")
    );
}

/// Clients append `/v1/<signal>` and send the user's access token there, so
/// only an https bare origin is accepted — and a bad one fails startup naming
/// the leaf, never the value.
#[test]
fn ingest_endpoint_must_be_an_https_bare_origin() {
    for (value, expected) in [
        ("http://sovereign-notes-dev.desync.link", "https"),
        (
            "https://sovereign-notes-dev.desync.link/otlp",
            "bare origin",
        ),
        (
            "https://sovereign-notes-dev.desync.link/?x=1",
            "bare origin",
        ),
        (
            "https://sovereign-notes-dev.desync.link/#frag",
            "bare origin",
        ),
        (
            "https://user:pw@sovereign-notes-dev.desync.link",
            "bare origin",
        ),
    ] {
        let error = load_group::<ClientTelemetryConfig>(
            &cfg(&[("SOVEREIGN_NOTES__CLIENT_TELEMETRY__ENDPOINT", value)]),
            "client-telemetry",
        )
        .expect_err("rejected");
        let message = error.to_string();
        assert!(
            message.contains("client-telemetry.endpoint"),
            "{value}: {message}"
        );
        assert!(message.contains(expected), "{value}: {message}");
        assert!(!message.contains("pw@"), "{value}: leaked: {message}");
    }
}

/// An environment that still carries the retired #354 leaves loads, and they
/// change nothing: the switch is gone, the endpoint alone decides.
#[test]
fn retired_ingress_leaves_are_ignored() {
    let telemetry: ClientTelemetryConfig = load_group(
        &cfg_with_sovereign(
            &[
                ("client-telemetry.enabled", "true"),
                (
                    "client-telemetry.spa-endpoint",
                    "http://sovereign-notes-dev-alloy:4318",
                ),
                (
                    "client-telemetry.android-endpoint",
                    "http://sovereign-notes-dev-alloy:4319",
                ),
            ],
            &[],
        ),
        "client-telemetry",
    )
    .expect("loads");
    assert_eq!(telemetry.ingest_endpoint(), None);
}

// ---------------------------------------------------------------------------
// The env prefix after the rename (#658)
// ---------------------------------------------------------------------------

/// The pre-rename prefix, assembled so the rename guard
/// (`scripts/test-no-old-name.sh`) does not have to allow this file.
fn old_prefix(rest: &str) -> String {
    format!("{}{}__{rest}", "VNO", "TE")
}

/// The prefix contains a single `_`, and the nesting separator is `__`. The
/// one inside `SOVEREIGN_NOTES` must stay part of the prefix rather than be
/// read as a path segment, or no variable would reach its leaf.
#[test]
fn the_prefix_keeps_its_own_underscore_and_nests_on_the_double_one() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES__DATABASE__HOST", "postgres"),
        ("SOVEREIGN_NOTES__DATABASE__NAME", "sovereign_notes"),
        ("SOVEREIGN_NOTES__DATABASE__USER", "sovereign_notes"),
        ("SOVEREIGN_NOTES__DATABASE__PASSWORD", "s3cret"),
    ]);
    let database = load_group::<DatabaseConfig>(&config, "database").expect("database loads");
    assert_eq!(database.host, "postgres");
    // A value keeps its underscores: only key segments are rewritten.
    assert_eq!(database.name, "sovereign_notes");
    assert!(
        config.get_string("notes.database.host").is_err(),
        "`SOVEREIGN_NOTES` must not be split into a `notes` branch"
    );
}

/// Near misses of the prefix are not the prefix: a single `_` where the
/// separator belongs, or the two words separated as if they were segments.
#[test]
fn variables_that_only_resemble_the_prefix_are_ignored() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES_DATABASE__HOST", "single-underscore"),
        ("SOVEREIGN__NOTES__DATABASE__HOST", "split-prefix"),
        ("SOVEREIGN_NOTESX__DATABASE__HOST", "longer-prefix"),
    ]);
    assert!(config.get_string("database.host").is_err());
}

/// No fallback phase: the pre-rename prefix configures nothing, alone or
/// alongside the new one.
#[test]
fn the_old_prefix_is_ignored() {
    let old_host = old_prefix("DATABASE__HOST");
    let alone = cfg(&[(old_host.as_str(), "old-postgres")]);
    assert!(alone.get_string("database.host").is_err());

    let both = cfg(&[
        (old_host.as_str(), "old-postgres"),
        ("SOVEREIGN_NOTES__DATABASE__HOST", "postgres"),
    ]);
    assert_eq!(both.get_string("database.host").expect("host"), "postgres");
}

// ---------------------------------------------------------------------------
// legacy-database (#658)
// ---------------------------------------------------------------------------

#[test]
fn legacy_database_is_unconfigured_by_default() {
    let legacy = load_group::<LegacyDatabaseConfig>(&cfg(&[]), "legacy-database")
        .expect("the group loads from defaults alone");
    assert_eq!(legacy.source(), None);
}

#[test]
fn legacy_database_reads_its_password_from_a_file_path() {
    let config = cfg(&[
        ("SOVEREIGN_NOTES__LEGACY_DATABASE__HOST", "old-postgres"),
        ("SOVEREIGN_NOTES__LEGACY_DATABASE__NAME", "old_name"),
        ("SOVEREIGN_NOTES__LEGACY_DATABASE__USER", "old_user"),
        (
            "SOVEREIGN_NOTES__LEGACY_DATABASE__PASSWORD_FILE",
            "/run/secrets/legacy_postgres_password",
        ),
    ]);
    let legacy =
        load_group::<LegacyDatabaseConfig>(&config, "legacy-database").expect("the group loads");
    assert_eq!(
        legacy.source(),
        Some(LegacyDatabase {
            host: "old-postgres".to_string(),
            port: 5432,
            name: "old_name".to_string(),
            user: "old_user".to_string(),
            password_file: PathBuf::from("/run/secrets/legacy_postgres_password"),
        })
    );
}

/// A host with the rest missing is a half-configured import, not "no import":
/// it must fail rather than let `migrate` skip the copy and report success.
#[test]
fn legacy_database_with_a_host_requires_the_rest() {
    let host = ("SOVEREIGN_NOTES__LEGACY_DATABASE__HOST", "old-postgres");
    let name = ("SOVEREIGN_NOTES__LEGACY_DATABASE__NAME", "old_name");
    let user = ("SOVEREIGN_NOTES__LEGACY_DATABASE__USER", "old_user");
    let file = (
        "SOVEREIGN_NOTES__LEGACY_DATABASE__PASSWORD_FILE",
        "/run/secrets/legacy_postgres_password",
    );
    for (missing, entries) in [
        ("legacy-database.name", vec![host, user, file]),
        ("legacy-database.user", vec![host, name, file]),
        ("legacy-database.password-file", vec![host, name, user]),
    ] {
        let error = load_group::<LegacyDatabaseConfig>(&cfg(&entries), "legacy-database")
            .expect_err("a half-configured import is rejected");
        assert!(error.to_string().contains(missing), "{missing}: {error}");
    }
}
