//! The catch-all for version-shaped routes no shim owns.

use std::sync::Arc;

use axum::Json;
use axum::extract::{Request, State};
use axum::http::StatusCode;
use axum::middleware::Next;
use axum::response::{IntoResponse, Response};
use protocol::versioning::{
    API_ROOT, HANDSHAKE_PATH, VERSION_NOT_SERVED_STATUS, VersionNotServed, route_version,
};

use super::Served;

/// What a request that names no version is counted as: v9 at its pre-handshake
/// address ([`super::Mount::PRE_HANDSHAKE`]). The handshake and the OpenAPI
/// documents (#165) sit under `/api` too and are not counted: they are no
/// version's operations, and a fetch of one must not look like an old client
/// still in the field — this label going flat is what retires the address.
const PRE_HANDSHAKE_LABEL: &str = "pre-handshake";
const UNSERVED_LABEL: &str = "unserved";

/// Answers a request for a version this server does not serve — retired, or
/// never served — with the version-not-served error, before any route is
/// matched: a client must be able to tell "that version is gone, negotiate
/// again" from a mistyped route's `404`. Everything else passes through.
///
/// It also counts every `/api` request by the version it named, which is what
/// says when a version (or the pre-handshake address) has no callers left.
pub(crate) async fn version_gate(
    State(served): State<Arc<Served>>,
    request: Request,
    next: Next,
) -> Response {
    let path = request.uri().path();
    match route_version(path) {
        Some(requested) => match served.name_of(requested) {
            Some(name) => crate::observability::metrics().record_api_request(name),
            None => {
                crate::observability::metrics().record_api_request(UNSERVED_LABEL);
                // `requested` is version-shaped (`v` and at most nine digits),
                // so it is safe to log and to echo.
                tracing::info!(
                    api_version = requested,
                    "request for a protocol version this server does not serve"
                );
                return version_not_served(requested);
            }
        },
        None if is_pre_handshake_route(path) => {
            crate::observability::metrics().record_api_request(PRE_HANDSHAKE_LABEL);
        }
        None => {}
    }
    next.run(request).await
}

fn is_pre_handshake_route(path: &str) -> bool {
    path != HANDSHAKE_PATH
        && !super::openapi::is_document_route(path)
        && path
            .strip_prefix(API_ROOT)
            .is_some_and(|rest| rest.starts_with('/'))
}

pub(super) fn version_not_served(requested: &str) -> Response {
    let status = StatusCode::from_u16(VERSION_NOT_SERVED_STATUS)
        .expect("the version-not-served status is a valid HTTP status");
    (status, Json(VersionNotServed::new(requested))).into_response()
}

#[cfg(test)]
mod tests {
    use super::is_pre_handshake_route;

    #[test]
    fn only_an_unprefixed_operation_is_a_pre_handshake_route() {
        for path in ["/api/pages", "/api/meta", "/api/pages/page_1/realtime"] {
            assert!(is_pre_handshake_route(path), "{path}");
        }
    }

    /// The pre-handshake label going flat is what retires the address, so
    /// reading the contract must not keep it alive.
    #[test]
    fn the_unversioned_api_routes_are_not_pre_handshake_routes() {
        for path in [
            "/api/versions",
            "/api/openapi.json",
            "/api/openapi/v9.json",
            "/api/openapi/v8.json",
            "/health",
            "/apiary",
        ] {
            assert!(!is_pre_handshake_route(path), "{path}");
        }
    }
}
