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

use super::Served;

/// A version list is a handful of short names; anything longer is not one.
const MAX_REQUEST_BYTES: usize = 4096;
/// How many of a client's versions are recorded.
const MAX_CLIENT_VERSIONS: usize = 16;

const UNSERVED_LABEL: &str = "unserved";
const NONE_LABEL: &str = "none";

/// Reports every version served, most preferred first. **Never rejects**: the
/// answer is the same whatever the client lists — or fails to — because the
/// list is only a usage record. The body is therefore read by hand rather than
/// through an extractor, which would turn a bad one into a `4xx`.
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
