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

const UNSERVED_LABEL: &str = "unserved";
/// An operation path that names no version: a client that never handshook,
/// such as an Android build up to 0.102. Its own series, because the route
/// label drops the version — without it, those `404`s would be
/// indistinguishable from a v10 regression on the same route.
const UNVERSIONED_LABEL: &str = "none";

/// Answers a request for a version this server does not serve — retired, or
/// never served — with the version-not-served error, before any route is
/// matched: a client must be able to tell "that version is gone, negotiate
/// again" from a mistyped route's `404`.
///
/// An operation path that names no version (`/api/pages`, what builds from
/// before the handshake called) is answered `404` here too. Those clients are
/// not supported (#690), and answering here keeps the status the same for
/// every method, with or without the SPA: left unmatched, a `POST` would fall
/// to the SPA's static fallback and be a `405`. Everything else passes
/// through.
///
/// It also counts every request for an operation by the version it named
/// (`none` for an unversioned operation path), which is what says when a
/// version, or the last client without the handshake, has no callers left.
/// The handshake and the OpenAPI documents are not counted.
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
        None if is_unversioned_operation_path(path) => {
            crate::observability::metrics().record_api_request(UNVERSIONED_LABEL);
            return StatusCode::NOT_FOUND.into_response();
        }
        None => {}
    }
    next.run(request).await
}

/// A path under `/api/` that names no version and is neither the handshake
/// nor an OpenAPI document (#165): the only routes `/api` holds outside a
/// version.
fn is_unversioned_operation_path(path: &str) -> bool {
    route_version(path).is_none()
        && path != HANDSHAKE_PATH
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
    use super::is_unversioned_operation_path;

    #[test]
    fn an_operation_path_without_a_version_is_unversioned() {
        for path in [
            "/api/pages",
            "/api/meta",
            "/api/pages/page_1/realtime",
            "/api/",
        ] {
            assert!(is_unversioned_operation_path(path), "{path}");
        }
    }

    /// The handshake and the documents are what a client reads before it has
    /// a version, so they must never be refused for naming none.
    #[test]
    fn the_unversioned_api_routes_and_everything_outside_api_are_not() {
        for path in [
            "/api/versions",
            "/api/openapi.json",
            "/api/openapi/v10.json",
            "/api/openapi/v8.json",
            "/api/v10/pages",
            "/api",
            "/health",
            "/apiary",
            "/",
        ] {
            assert!(!is_unversioned_operation_path(path), "{path}");
        }
    }
}
