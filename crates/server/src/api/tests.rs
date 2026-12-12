//! The server half of the version contract (#404). These are the tests the
//! `api-versioning` skill says protect it — do not weaken them.

use axum::body::{Body, to_bytes};
use axum::http::{Method, Request, StatusCode, header};
use axum::{Json, Router};
use protocol::versioning::{
    HANDSHAKE_PATH, ServedVersion, VersionNotServed, VersionsResponse, version_root,
};
use protocol::{LibraryEvent, MetaResponse, PageSummary, Paper, ThumbnailMetadata};
use tower::util::ServiceExt;

use super::{Mount, Served, Version, served_versions, v10};
use crate::AppState;

/// A version that exists only here, registered beside the real ones: protocol
/// 10's operations at another address, announcing itself as 9000 and as
/// deprecated.
pub(super) const TEST_VERSION: Version = Version {
    name: "v9000",
    deprecated_at: Some("2031-01-01T00:00:00Z"),
    shim: |state| v10::operations(state, Mount::new("/api/v9000", 9000)),
    document: v10::VERSION.document,
};

/// Every operation of protocol 10, relative to a version's root. All of them
/// answer something other than "no such route" to a caller with no
/// credentials, which is all a routing test needs.
pub(super) const OPERATIONS: [(Method, &str); 17] = [
    (Method::GET, "/meta"),
    (Method::GET, "/me"),
    (Method::GET, "/pages"),
    (Method::POST, "/pages"),
    (Method::GET, "/pages/page_1"),
    (Method::DELETE, "/pages/page_1"),
    (Method::POST, "/pages/page_1/restore"),
    (Method::GET, "/bin"),
    (Method::DELETE, "/bin"),
    (Method::DELETE, "/bin/page_1"),
    (Method::GET, "/pages/page_1/thumbnails/1"),
    (Method::GET, "/settings/drawing"),
    (Method::PATCH, "/settings/drawing"),
    (Method::POST, "/realtime-ticket"),
    (Method::GET, "/telemetry/config"),
    (Method::GET, "/realtime"),
    (Method::GET, "/pages/page_1/realtime"),
];

fn production_router() -> Router {
    crate::router(AppState::for_tests(), None)
}

/// The production versions with [`TEST_VERSION`] registered ahead of them.
fn router_with_test_version() -> Router {
    let mut versions = vec![TEST_VERSION];
    versions.extend(served_versions());
    crate::router_serving(AppState::for_tests(), None, versions)
}

async fn send(router: Router, method: Method, uri: &str, body: Body) -> (StatusCode, Vec<u8>) {
    let response = router
        .oneshot(
            Request::builder()
                .method(method)
                .uri(uri)
                .header(header::CONTENT_TYPE, "application/json")
                .body(body)
                .expect("request should build"),
        )
        .await
        .expect("request should be answered");
    let status = response.status();
    let body = to_bytes(response.into_body(), usize::MAX)
        .await
        .expect("body should be readable");
    (status, body.to_vec())
}

async fn handshake(router: Router, body: impl Into<Body>) -> VersionsResponse {
    let (status, body) = send(router, Method::POST, HANDSHAKE_PATH, body.into()).await;
    assert_eq!(status, StatusCode::OK, "the handshake never rejects");
    serde_json::from_slice(&body).expect("the handshake answers a version list")
}

fn names(response: &VersionsResponse) -> Vec<&str> {
    response
        .versions
        .iter()
        .map(|version| version.version.as_str())
        .collect()
}

#[tokio::test]
async fn the_handshake_reports_every_served_version_most_preferred_first() {
    let response = handshake(production_router(), r#"{"versions":["v10"]}"#).await;

    let expected: Vec<&str> = served_versions().iter().map(|v| v.name).collect();
    assert_eq!(names(&response), expected);
    assert_eq!(names(&response), ["v10"], "v10 is what this build serves");
}

#[tokio::test]
async fn the_handshake_answers_the_same_whatever_the_client_sends() {
    let expected = handshake(router_with_test_version(), r#"{"versions":["v10"]}"#).await;
    assert_eq!(names(&expected), ["v9000", "v10"]);

    let oversized = format!(r#"{{"versions":["{}"]}}"#, "v10".repeat(100_000));
    for body in [
        String::new(),
        "not json".to_string(),
        "[]".to_string(),
        r#"{"versions":"v10"}"#.to_string(),
        r#"{"versions":[]}"#.to_string(),
        // Versions this server has never heard of, in the client's own order.
        r#"{"versions":["v1","v9000","v77"]}"#.to_string(),
        r#"{"versions":["<script>","../../etc/passwd",""]}"#.to_string(),
        oversized,
    ] {
        let label: String = body.chars().take(48).collect();
        let response = handshake(router_with_test_version(), body).await;
        assert_eq!(response, expected, "for request body {label:?}");
    }
}

#[tokio::test]
async fn the_handshake_carries_a_versions_deprecation_date() {
    let response = handshake(router_with_test_version(), Body::empty()).await;

    assert_eq!(
        response.versions,
        [
            ServedVersion {
                version: "v9000".to_string(),
                deprecated_at: Some("2031-01-01T00:00:00Z".to_string()),
            },
            ServedVersion {
                version: "v10".to_string(),
                deprecated_at: None,
            },
        ]
    );
}

#[tokio::test]
async fn the_handshake_response_has_exactly_the_frozen_members() {
    let (_, body) = send(
        router_with_test_version(),
        Method::POST,
        HANDSHAKE_PATH,
        Body::empty(),
    )
    .await;
    let json: serde_json::Value = serde_json::from_slice(&body).expect("JSON");

    assert_eq!(
        json,
        serde_json::json!({
            "versions": [
                { "version": "v9000", "deprecated_at": "2031-01-01T00:00:00Z" },
                { "version": "v10" },
            ]
        })
    );
}

#[tokio::test]
async fn a_version_that_is_not_served_gets_the_version_not_served_error() {
    // `v8` was retired before versions had routes, `v9` when protocol 10
    // replaced it (#260); `v11` has never existed.
    for version in ["v8", "v9", "v11", "v123456789"] {
        for (method, operation) in &OPERATIONS {
            let uri = format!("{}{operation}", version_root(version));
            let (status, body) =
                send(production_router(), method.clone(), &uri, Body::empty()).await;

            assert_eq!(status, StatusCode::UPGRADE_REQUIRED, "{method} {uri}");
            assert!(
                VersionNotServed::matches(status.as_u16(), &body),
                "{method} {uri}"
            );
            let error: VersionNotServed = serde_json::from_slice(&body).expect("error body");
            assert_eq!(error.version, version, "the error names what was asked for");
        }
    }
}

#[tokio::test]
async fn an_unserved_version_is_refused_whatever_route_it_names() {
    for uri in [
        "/api/v8",
        "/api/v8/",
        "/api/v8/no/such/operation",
        "/api/v9/pages",
    ] {
        let (status, _) = send(production_router(), Method::GET, uri, Body::empty()).await;
        assert_eq!(status, StatusCode::UPGRADE_REQUIRED, "{uri}");
    }
}

#[tokio::test]
async fn a_mistyped_route_of_a_served_version_is_an_ordinary_not_found() {
    for uri in ["/api/v10/no-such-operation", "/api/no-such-operation"] {
        let (status, body) = send(production_router(), Method::GET, uri, Body::empty()).await;
        assert_eq!(status, StatusCode::NOT_FOUND, "{uri}");
        assert!(!VersionNotServed::matches(status.as_u16(), &body));
    }
}

#[tokio::test]
async fn every_served_version_owns_a_route_for_every_operation() {
    let mut versions = vec![TEST_VERSION];
    versions.extend(served_versions());

    for version in versions {
        for (method, operation) in &OPERATIONS {
            let uri = format!("{}{operation}", version_root(version.name));
            let (status, _) = send(
                router_with_test_version(),
                method.clone(),
                &uri,
                Body::empty(),
            )
            .await;

            assert!(
                !matches!(
                    status,
                    StatusCode::NOT_FOUND
                        | StatusCode::METHOD_NOT_ALLOWED
                        | StatusCode::UPGRADE_REQUIRED
                ),
                "{method} {uri} answered {status}"
            );
        }
    }
}

async fn meta(router: Router, root: &str) -> MetaResponse {
    let (status, body) = send(router, Method::GET, &format!("{root}/meta"), Body::empty()).await;
    assert_eq!(status, StatusCode::OK, "{root}/meta");
    serde_json::from_slice(&body).expect("meta response")
}

#[tokio::test]
async fn two_versions_are_served_side_by_side_each_as_itself() {
    let router = router_with_test_version();

    assert_eq!(meta(router.clone(), "/api/v10").await.protocol_version, 10);
    assert_eq!(
        meta(router.clone(), "/api/v9000").await.protocol_version,
        9000
    );
    // Registering a version changed nothing an existing one's clients see.
    assert_eq!(
        meta(router, "/api/v10").await,
        meta(production_router(), "/api/v10").await
    );
}

#[tokio::test]
async fn a_retired_versions_routes_fall_to_the_gate() {
    // With the test version registered its routes answer; without it — the
    // whole of retiring a version — the same request is version-not-served.
    assert_eq!(
        meta(router_with_test_version(), "/api/v9000")
            .await
            .protocol_version,
        9000
    );
    let (status, body) = send(
        production_router(),
        Method::GET,
        "/api/v9000/meta",
        Body::empty(),
    )
    .await;
    assert!(VersionNotServed::matches(status.as_u16(), &body));
}

#[tokio::test]
async fn an_operation_path_that_names_no_version_is_not_served() {
    // Builds from before the handshake (the Android app up to 0.102) called
    // `/api/…`. They are not supported: that is no route at all — not a
    // version-not-served error, which would tell them to negotiate.
    for (method, operation) in &OPERATIONS {
        let uri = format!("/api{operation}");
        let (status, body) = send(production_router(), method.clone(), &uri, Body::empty()).await;
        assert_eq!(status, StatusCode::NOT_FOUND, "{method} {uri}");
        assert!(
            !VersionNotServed::matches(status.as_u16(), &body),
            "{method} {uri}"
        );
    }

    // What a client reads before it has a version still answers there.
    handshake(production_router(), "{}").await;
    for uri in ["/api/openapi.json", "/api/openapi/v10.json"] {
        let (status, _) = send(production_router(), Method::GET, uri, Body::empty()).await;
        assert_eq!(status, StatusCode::OK, "{uri}");
    }
}

/// Served as the image serves it, with the SPA's static fallback behind every
/// unmatched route: that fallback answers only `GET`, so without the gate a
/// `POST` there would be a `405` and a `GET` would be `index.html`.
#[tokio::test]
async fn an_operation_path_that_names_no_version_is_not_served_beside_the_spa() {
    let dist = std::env::temp_dir().join(format!("sovereign-notes-api-{}", uuid::Uuid::new_v4()));
    std::fs::create_dir_all(&dist).expect("dist dir");
    std::fs::write(dist.join("index.html"), "<!doctype html><html></html>").expect("index.html");
    let spa_router = || crate::router(AppState::for_tests(), Some(dist.clone()));

    for (method, uri) in [
        (Method::GET, "/api/pages"),
        (Method::POST, "/api/pages"),
        (Method::DELETE, "/api/bin"),
        (Method::POST, "/api/realtime-ticket"),
    ] {
        let (status, body) = send(spa_router(), method.clone(), uri, Body::empty()).await;
        assert_eq!(status, StatusCode::NOT_FOUND, "{method} {uri}");
        assert!(body.is_empty(), "{method} {uri} answered a body");
    }
    // The SPA itself is still there.
    let (status, _) = send(spa_router(), Method::GET, "/", Body::empty()).await;
    assert_eq!(status, StatusCode::OK);

    let _ = std::fs::remove_dir_all(&dist);
}

#[tokio::test]
async fn requests_are_counted_by_the_version_their_route_named() {
    let metrics = crate::observability::metrics();
    let count = |label| metrics.api_request_count(label);
    let (v10, test, unserved, none) = (
        count("v10"),
        count("v9000"),
        count("unserved"),
        count("none"),
    );

    for uri in [
        "/api/v10/meta",
        "/api/v9000/meta",
        "/api/meta",
        "/api/v77/meta",
    ] {
        send(router_with_test_version(), Method::GET, uri, Body::empty()).await;
    }
    // Neither names a version, and neither is an operation of one.
    send(
        router_with_test_version(),
        Method::POST,
        HANDSHAKE_PATH,
        Body::empty(),
    )
    .await;
    send(
        router_with_test_version(),
        Method::GET,
        "/health",
        Body::empty(),
    )
    .await;

    // Counters are process-wide and tests run in parallel, so each is only
    // known to have risen. The client-named `v77` must not have made a label,
    // and `/api/meta`, which names no version, is counted as `none`.
    assert!(count("v10") > v10);
    assert!(count("v9000") > test);
    assert!(count("unserved") > unserved);
    assert!(count("none") > none);
    assert_eq!(count("v77"), 0);
    assert_eq!(count("pre-handshake"), 0);
}

#[tokio::test]
async fn the_handshake_records_what_clients_speak_in_bounded_buckets() {
    let metrics = crate::observability::metrics();
    let count = |label| metrics.handshake_client_version_count(label);
    let (v10, unserved, none) = (count("v10"), count("unserved"), count("none"));

    handshake(
        production_router(),
        r#"{"versions":["v11","v10","nonsense"]}"#,
    )
    .await;
    handshake(production_router(), "not json").await;

    assert!(count("v10") > v10);
    assert!(count("unserved") > unserved);
    assert!(count("none") > none);
    assert_eq!(count("v11"), 0, "a client's version is never a label");
    assert_eq!(count("nonsense"), 0);
}

#[test]
fn served_resolves_only_the_names_it_serves() {
    let served = Served::new(vec![TEST_VERSION, v10::VERSION]);

    assert_eq!(served.name_of("v10"), Some("v10"));
    assert_eq!(served.name_of("v9000"), Some("v9000"));
    assert_eq!(served.name_of("v8"), None);
    assert_eq!(served.name_of("V10"), None);
}

fn page(id: &str, thumbnail: ThumbnailMetadata) -> PageSummary {
    PageSummary {
        id: id.to_string(),
        title: String::new(),
        created_at: "2026-01-01T00:00:00+00:00".to_string(),
        updated_at: "2026-01-01T00:00:00+00:00".to_string(),
        thumbnail,
        paper: Paper::default(),
        binned_at: None,
    }
}

fn available(source_seq: u64) -> ThumbnailMetadata {
    ThumbnailMetadata::Available {
        source_seq,
        url: crate::thumbnails::UNADDRESSED_THUMBNAIL_URL.to_string(),
    }
}

const V10: Mount = Mount::new("/api/v10", 10);

#[test]
fn a_mount_addresses_a_pages_thumbnail_to_its_own_routes() {
    let addressed = V10.page(page("page_1", available(4)));

    assert_eq!(
        addressed.thumbnail,
        ThumbnailMetadata::Available {
            source_seq: 4,
            url: "/api/v10/pages/page_1/thumbnails/4".to_string(),
        }
    );
    // The URL a version hands out is one of its own routes.
    assert_eq!(
        protocol::versioning::route_version("/api/v10/pages/page_1/thumbnails/4"),
        Some("v10")
    );
}

#[test]
fn a_mount_leaves_everything_but_the_thumbnail_url_alone() {
    for thumbnail in [
        ThumbnailMetadata::Empty,
        ThumbnailMetadata::Generating { source_seq: 2 },
        ThumbnailMetadata::Failed { source_seq: 2 },
    ] {
        let original = page("page_1", thumbnail);
        assert_eq!(V10.page(original.clone()), original);
    }
    let mut expected = page("page_1", available(4));
    expected.thumbnail = ThumbnailMetadata::Available {
        source_seq: 4,
        url: "/api/v10/pages/page_1/thumbnails/4".to_string(),
    };
    assert_eq!(V10.page(page("page_1", available(4))), expected);
}

#[test]
fn a_mount_addresses_every_library_event_that_carries_a_thumbnail() {
    let here = || ThumbnailMetadata::Available {
        source_seq: 4,
        url: "/api/v10/pages/page_1/thumbnails/4".to_string(),
    };
    let published = || page("page_1", available(4));
    let addressed = || page("page_1", here());

    for (event, expected) in [
        (
            LibraryEvent::PageCreated { page: published() },
            LibraryEvent::PageCreated { page: addressed() },
        ),
        (
            LibraryEvent::PageBinned { page: published() },
            LibraryEvent::PageBinned { page: addressed() },
        ),
        (
            LibraryEvent::PageRestored { page: published() },
            LibraryEvent::PageRestored { page: addressed() },
        ),
        (
            LibraryEvent::PageThumbnailUpdated {
                page_id: "page_1".to_string(),
                thumbnail: available(4),
            },
            LibraryEvent::PageThumbnailUpdated {
                page_id: "page_1".to_string(),
                thumbnail: here(),
            },
        ),
        (
            LibraryEvent::PageDeleted {
                page_id: "page_1".to_string(),
            },
            LibraryEvent::PageDeleted {
                page_id: "page_1".to_string(),
            },
        ),
        (
            LibraryEvent::PageUpdated {
                page_id: "page_1".to_string(),
                updated_at: "2026-01-02T00:00:00+00:00".to_string(),
            },
            LibraryEvent::PageUpdated {
                page_id: "page_1".to_string(),
                updated_at: "2026-01-02T00:00:00+00:00".to_string(),
            },
        ),
    ] {
        assert_eq!(V10.library_event(event), expected);
    }
}

/// The `Json` import is what the handshake handler returns; naming it here
/// keeps the test module honest about the handler's signature.
#[tokio::test]
async fn the_handshake_handler_needs_no_credentials_and_no_state_but_the_list() {
    let served = std::sync::Arc::new(Served::new(vec![v10::VERSION]));
    let request = Request::builder()
        .method(Method::POST)
        .uri(HANDSHAKE_PATH)
        .body(Body::empty())
        .expect("request should build");

    let Json(response) = super::handshake::handshake(axum::extract::State(served), request).await;

    assert_eq!(names(&response), ["v10"]);
}
