//! The handshake: `POST /api/versions`.
//!
//! Unversioned, and so frozen: the request is the client's version list, the
//! response is the served list, and neither ever gains, loses or repurposes a
//! member. It is **unauthenticated** — a client negotiates before it has
//! anything to authenticate with, and a later version is free to change how
//! clients authenticate. The price is that the served list is public (it says
//! nothing `/api/meta` does not) and the client's list is anonymous input.

use std::sync::Arc;

use axum::Json;
use axum::extract::{Request, State};
use protocol::versioning::{VersionsRequest, VersionsResponse, is_version_name};
use utoipa_axum::router::OpenApiRouter;
use utoipa_axum::routes;

use super::Served;

/// A version list is a handful of short names; anything longer is not one.
const MAX_REQUEST_BYTES: usize = 4096;
/// How many of a client's versions are recorded.
const MAX_CLIENT_VERSIONS: usize = 16;

const UNSERVED_LABEL: &str = "unserved";
const NONE_LABEL: &str = "none";

/// The handshake's route, [`protocol::versioning::HANDSHAKE_PATH`].
pub(crate) fn routes() -> OpenApiRouter<Arc<Served>> {
    OpenApiRouter::new().routes(routes!(handshake))
}

/// Reports every version served, most preferred first. **Never rejects**: the
/// answer is the same whatever the client lists — or fails to — because the
/// list is only a usage record. The body is therefore read by hand rather than
/// through an extractor, which would turn a bad one into a `4xx`.
#[utoipa::path(
    post,
    path = "/api/versions",
    tag = "versions",
    summary = "Negotiate a protocol version",
    description = "The handshake: the first call a client makes, and the only `/api` operation that belongs to no version. Answers every protocol version this server serves, most preferred first, whatever the client lists. It never rejects a request: the client's list is only a usage record, and a missing or malformed body is treated as an empty one. Its shape is frozen. Needs no credentials.",
    request_body(content = Option<VersionsRequest>, description = "Every version the client can speak, most preferred first. Optional: the answer is the same without it."),
    responses((status = 200, description = "The versions this server serves, most preferred first. A version's routes are under `/api/<version>/`, and its OpenAPI document is `/api/openapi/<version>.json`.", body = VersionsResponse))
)]
pub(crate) async fn handshake(
    State(served): State<Arc<Served>>,
    request: Request,
) -> Json<VersionsResponse> {
    let client = client_versions(request).await;
    record(&served, &client);
    Json(served.response())
}

/// The versions the client says it speaks: untrusted, so only names of the
/// version grammar, and only so many. Anything unreadable is an empty list.
async fn client_versions(request: Request) -> Vec<String> {
    let Ok(body) = axum::body::to_bytes(request.into_body(), MAX_REQUEST_BYTES).await else {
        return Vec::new();
    };
    let Ok(VersionsRequest { versions }) = serde_json::from_slice(&body) else {
        return Vec::new();
    };
    versions
        .into_iter()
        .filter(|version| is_version_name(version))
        .take(MAX_CLIENT_VERSIONS)
        .collect()
}

/// The usage record: what clients in the field can speak. A version this
/// server does not serve is counted as one bucket — its name came from the
/// client and must not become a label.
fn record(served: &Served, client: &[String]) {
    let metrics = crate::observability::metrics();
    if client.is_empty() {
        metrics.record_handshake_client_version(NONE_LABEL);
    }
    for version in client {
        metrics.record_handshake_client_version(served.name_of(version).unwrap_or(UNSERVED_LABEL));
    }
    tracing::debug!(client_versions = ?client, "protocol version handshake");
}
