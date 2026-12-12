//! The OpenAPI documents (#165): the HTTP contract, generated from the route
//! tables themselves.
//!
//! ```text
//! GET /api/openapi.json ────────► what is outside every version
//!                                 (handshake, /health, /auth/*, asset links,
//!                                 and these two routes)
//!
//! GET /api/openapi/v10.json ─────► protocol v10's operations, under /api/v10
//! GET /api/openapi/v<N>.json ───► 426 version_not_served, when not served
//! ```
//!
//! **One document per served version**, because a version is the unit that is
//! added, deprecated and retired (`docs/PLAN.md` → Client–server version
//! alignment). A version's document is built from its own shim's route table
//! ([`super::Version::document`]), so it lists exactly the operations that
//! version routes; retiring the version retires its document with no code left
//! behind, and its address then answers the same version-not-served error its
//! routes do.
//!
//! **These routes belong to no version.** A document describes a version; it
//! is not an operation of one, so adding it changed no version's contract —
//! which adding `/api/v10/openapi.json` would have (`api-versioning` §3).
//!
//! The documents are pinned in `contracts/openapi/`: `tests.rs` fails when a
//! generated document differs from its checked-in copy, so a change to a
//! version's contract is a reviewed diff of that version's file.

#[cfg(test)]
mod tests;

use std::sync::Arc;

use axum::extract::{Path, State};
use axum::http::{StatusCode, header};
use axum::response::{IntoResponse, Response};
use protocol::versioning::{VersionNotServed, is_version_name, version_root};
use utoipa::openapi::path::Operation;
use utoipa::openapi::security::{ApiKey, ApiKeyValue, HttpAuthScheme, HttpBuilder, SecurityScheme};
use utoipa::openapi::{
    Components, Info, OpenApi, PathItem, Paths, RefOr, ResponseBuilder, SecurityRequirement,
};
use utoipa_axum::router::OpenApiRouter;
use utoipa_axum::routes;

use super::{Served, Version};
use crate::auth::AUTH_COOKIE;

/// The document for what is outside every version.
pub(crate) const UNVERSIONED_PATH: &str = "/api/openapi.json";
/// Under which each served version's document lives: `/api/openapi/v10.json`.
pub(crate) const VERSION_DOCUMENTS_ROOT: &str = "/api/openapi/";
const DOCUMENT_SUFFIX: &str = ".json";

const BEARER: &str = "bearer";
const SESSION_COOKIE: &str = "session_cookie";
const REALTIME_TICKET: &str = "realtime_ticket";

const ERROR_BODIES: &str = "An error response's body is a short `text/plain` message for a \
     person reading a log. It is not part of the contract: clients act on the status alone.";

/// Whether `path` is one of the document routes. They sit under `/api` without
/// being an operation of any version, so the gate must not refuse a fetch of
/// one for naming no version.
pub(crate) fn is_document_route(path: &str) -> bool {
    path == UNVERSIONED_PATH || path.starts_with(VERSION_DOCUMENTS_ROOT)
}

/// Every document this server serves, serialised once when the router is built.
pub(crate) struct Documents {
    unversioned: String,
    versions: Vec<(&'static str, String)>,
}

impl Documents {
    /// `outside_versions` is the unversioned routes' own document: they are
    /// registered in `crate::router_serving`, which is what knows them.
    pub(crate) fn new(served: &Served, outside_versions: OpenApi) -> Self {
        Self {
            unversioned: to_json(&unversioned(outside_versions)),
            versions: served
                .iter()
                .map(|version| (version.name, to_json(&for_version(version))))
                .collect(),
        }
    }

    fn version(&self, name: &str) -> Option<&str> {
        self.versions
            .iter()
            .find(|(served, _)| *served == name)
            .map(|(_, document)| document.as_str())
    }
}

/// The document routes. Unversioned, like the handshake.
pub(crate) fn routes() -> OpenApiRouter<Arc<Documents>> {
    OpenApiRouter::new()
        .routes(routes!(unversioned_document))
        .routes(routes!(version_document))
}

/// A document as it is served and as it is pinned in `contracts/openapi/`:
/// pretty-printed, so a change to the contract is a readable diff.
pub(crate) fn to_json(document: &OpenApi) -> String {
    let mut json = serde_json::to_string_pretty(document)
        .expect("an OpenAPI document is plain data and always serialises");
    json.push('\n');
    json
}

/// The document for everything outside the protocol versions.
///
/// `info.version` is a fixed word, not the release: this surface is frozen —
/// no client can negotiate its way to a different one — so the document must
/// not change from one build to the next either.
pub(crate) fn unversioned(outside_versions: OpenApi) -> OpenApi {
    let mut info = Info::new(
        "sovereign-notes API: outside the protocol versions",
        "unversioned",
    );
    info.description = Some(format!(
        "What a client can call before it has negotiated a protocol version, and what never \
         belongs to one: the version handshake, the liveness probe, the browser's sign-in \
         redirects, Android's asset links, and these OpenAPI documents. None of it needs \
         credentials, and none of it changes shape.\n\n\
         Everything else is an operation of a protocol version. `POST /api/versions` lists the \
         versions this server serves; a version `vN` owns the routes under `/api/vN/` and is \
         described by its own document, `/api/openapi/vN.json`.\n\n\
         A request on a route of a version this server does not serve, retired or never served, \
         is answered `426` with a `VersionNotServed` body before anything else is looked at. \
         The request was not executed: handshake again and repeat it on a served version.\n\n\
         {ERROR_BODIES}"
    ));
    let mut document = OpenApi::new(info, Paths::new());
    document.merge(outside_versions);
    document
}

/// `version`'s document: its shim's operations, under the version's root.
pub(crate) fn for_version(version: &Version) -> OpenApi {
    let name = version.name;
    let root = version_root(name);
    let mut info = Info::new(format!("sovereign-notes API {name}"), name.to_string());
    let deprecation = version
        .deprecated_at
        .map(|date| {
            format!(
                "\n\n**Deprecated.** This version is being retired: it is not expected to be \
                 served after {date}. Move to a version `POST /api/versions` lists without a \
                 `deprecated_at`."
            )
        })
        .unwrap_or_default();
    info.description = Some(format!(
        "The operations of protocol version `{name}`, all under `{root}/`. A client uses them \
         only after `POST /api/versions` (see `{UNVERSIONED_PATH}`) has listed `{name}`; once \
         the version is retired every route here answers `426` `version_not_served`.\
         {deprecation}\n\n\
         Protected operations take the OIDC access token either as a bearer token (the Android \
         app) or in the session cookie the browser sign-in sets (the web app).\n\n\
         The two realtime routes are WebSocket upgrades and appear here only as the HTTP \
         request that opens them. The frames they carry are specified by the JSON Schemas in \
         the repository's `schemas/` directory, which with the fixtures in `contracts/fixtures/` \
         remain the source of truth for every message's JSON.\n\n\
         {ERROR_BODIES}"
    ));

    let mut document = OpenApi::new(info, Paths::new()).nest(root, (version.document)());
    let components = document.components.get_or_insert_with(Components::new);
    components.add_security_scheme(
        BEARER,
        SecurityScheme::Http(
            HttpBuilder::new()
                .scheme(HttpAuthScheme::Bearer)
                .bearer_format("JWT")
                .description(Some(
                    "The OIDC access token, carrying the scope this deployment requires.",
                ))
                .build(),
        ),
    );
    components.add_security_scheme(
        SESSION_COOKIE,
        SecurityScheme::ApiKey(ApiKey::Cookie(ApiKeyValue::with_description(
            AUTH_COOKIE,
            "The same access token, in the `HttpOnly` cookie `/auth/callback` sets.",
        ))),
    );
    components.add_security_scheme(
        REALTIME_TICKET,
        SecurityScheme::ApiKey(ApiKey::Query(ApiKeyValue::with_description(
            "ticket",
            "A one-use ticket from `POST /realtime-ticket`, for a WebSocket upgrade that \
             cannot carry a header.",
        ))),
    );
    document
}

/// Marks every operation in `document` as being behind `auth_middleware`: the
/// credentials it accepts and the two answers it gives instead of the handler.
///
/// A handler's own `403` (a page that is not the caller's) is kept, and gains
/// the middleware's reason beside it.
pub(crate) fn behind_auth_middleware(document: &mut OpenApi) {
    const MISSING_SCOPE: &str = "The token lacks the scope this deployment requires.";
    const ALSO_MISSING_SCOPE: &str =
        "Also the answer when the token lacks the scope this deployment requires.";

    for operation in document.paths.paths.values_mut().flat_map(operations_mut) {
        operation.security = Some(vec![
            SecurityRequirement::new::<_, [&str; 0], &str>(BEARER, []),
            SecurityRequirement::new::<_, [&str; 0], &str>(SESSION_COOKIE, []),
        ]);
        let responses = &mut operation.responses.responses;
        responses.insert(
            "401".to_string(),
            RefOr::T(
                ResponseBuilder::new()
                    .description("No token was sent, or it is expired or otherwise invalid.")
                    .build(),
            ),
        );
        match responses.get_mut("403") {
            Some(RefOr::T(own)) => {
                own.description = format!("{} {ALSO_MISSING_SCOPE}", own.description);
            }
            _ => {
                responses.insert(
                    "403".to_string(),
                    RefOr::T(ResponseBuilder::new().description(MISSING_SCOPE).build()),
                );
            }
        }
    }
}

fn operations_mut(item: &mut PathItem) -> impl Iterator<Item = &mut Operation> {
    [
        &mut item.get,
        &mut item.put,
        &mut item.post,
        &mut item.delete,
        &mut item.options,
        &mut item.head,
        &mut item.patch,
        &mut item.trace,
    ]
    .into_iter()
    .flatten()
}

fn json(document: &str) -> Response {
    (
        [(header::CONTENT_TYPE, "application/json")],
        document.to_owned(),
    )
        .into_response()
}

#[utoipa::path(
    get,
    path = "/api/openapi.json",
    tag = "openapi",
    summary = "The OpenAPI document for what is outside the protocol versions",
    description = "This document. Needs no credentials.",
    responses((status = 200, description = "An OpenAPI 3.1 document.", content_type = "application/json"))
)]
async fn unversioned_document(State(documents): State<Arc<Documents>>) -> Response {
    json(&documents.unversioned)
}

#[utoipa::path(
    get,
    path = "/api/openapi/{document}",
    tag = "openapi",
    summary = "The OpenAPI document of one protocol version",
    description = "One document per version this server serves, named as `POST /api/versions` lists it: `/api/openapi/v10.json`. Needs no credentials.",
    params(("document" = String, Path, description = "A served version's name and `.json`.", example = "v10.json")),
    responses(
        (status = 200, description = "An OpenAPI 3.1 document.", content_type = "application/json"),
        (status = 404, description = "Not a version's document."),
        (status = 426, description = "The version is not served by this server: retired, or never served.", body = VersionNotServed),
    )
)]
async fn version_document(
    State(documents): State<Arc<Documents>>,
    Path(document): Path<String>,
) -> Response {
    let Some(name) = document.strip_suffix(DOCUMENT_SUFFIX) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    match documents.version(name) {
        Some(document) => json(document),
        // The answer a version's own routes give once it is retired, so its
        // document's address never looks like a mistyped one.
        None if is_version_name(name) => super::gate::version_not_served(name),
        None => StatusCode::NOT_FOUND.into_response(),
    }
}
