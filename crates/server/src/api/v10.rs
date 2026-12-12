//! The `v10` shim: protocol 10's routes, under `/api/v10`.
//!
//! Every operation's wire shape is the one `routes` and `realtime` already
//! speak, so the shim is the route table and its [`Mount`] — there is nothing
//! to translate yet.
//!
//! Each operation is registered once, with `routes!`, which both routes the
//! handler and documents it (#165): the route table and the version's OpenAPI
//! document are the same three functions, so neither can name an operation
//! the other does not. `api/openapi/tests.rs` fails when a route is registered
//! here any other way.

use axum::extract::State;
use axum::middleware;
use axum::{Extension, Json, Router};
use protocol::MetaResponse;
use utoipa::openapi::OpenApi;
use utoipa_axum::router::OpenApiRouter;
use utoipa_axum::routes;

use super::{Mount, Version, openapi};
use crate::AppState;
use crate::auth::auth_middleware;

pub(crate) const VERSION: Version = Version {
    name: "v10",
    deprecated_at: None,
    shim,
    document,
};

/// Where v10's operations answer, and what they say about themselves there.
pub(crate) const MOUNT: Mount = Mount::new("/api/v10", protocol::PROTOCOL_VERSION);

fn shim(state: &AppState) -> Router {
    operations(state, MOUNT)
}

/// Protocol 10's operations, relative to wherever `mount` says they answer.
pub(crate) fn operations(state: &AppState, mount: Mount) -> Router {
    let protected = Router::from(protected_routes()).route_layer(middleware::from_fn_with_state(
        state.clone(),
        auth_middleware,
    ));

    Router::from(public_routes())
        .merge(protected)
        .merge(Router::from(realtime_routes()))
        .layer(Extension(mount))
        .with_state(state.clone())
}

/// Protocol 10's OpenAPI document, its paths relative to the version's root:
/// the same three tables [`operations`] routes. What the middleware adds to
/// the protected ones — the credentials, and its `401` and `403` — is added
/// here, where the middleware is, rather than restated on every handler.
fn document() -> OpenApi {
    let mut protected = protected_routes().into_openapi();
    openapi::behind_auth_middleware(&mut protected);

    let mut document = public_routes().into_openapi();
    document.merge(protected);
    document.merge(realtime_routes().into_openapi());
    document
}

fn public_routes() -> OpenApiRouter<AppState> {
    OpenApiRouter::new().routes(routes!(meta))
}

/// Behind [`auth_middleware`]: a bearer token or the session cookie.
fn protected_routes() -> OpenApiRouter<AppState> {
    OpenApiRouter::new()
        .routes(routes!(crate::routes::auth::me))
        .routes(routes!(
            crate::routes::pages::list_pages,
            crate::routes::pages::create_page
        ))
        .routes(routes!(
            crate::routes::pages::get_page,
            crate::routes::pages::delete_page
        ))
        .routes(routes!(crate::routes::pages::restore_page))
        .routes(routes!(
            crate::routes::pages::list_bin,
            crate::routes::pages::empty_bin
        ))
        .routes(routes!(crate::routes::pages::purge_page))
        .routes(routes!(crate::routes::pages::get_thumbnail))
        .routes(routes!(
            crate::routes::settings::get_drawing_settings,
            crate::routes::settings::update_drawing_settings
        ))
        .routes(routes!(crate::realtime::realtime_ticket))
        .routes(routes!(crate::routes::telemetry_config::telemetry_config))
}

/// The realtime upgrades authenticate themselves (a ticket, or a bearer): a
/// browser socket cannot carry the header the middleware reads.
fn realtime_routes() -> OpenApiRouter<AppState> {
    OpenApiRouter::new()
        .routes(routes!(crate::realtime::realtime_socket))
        .routes(routes!(crate::realtime::page_socket))
}

#[utoipa::path(
    get,
    path = "/meta",
    tag = "meta",
    summary = "What this server is",
    description = "The product's name, the release this server runs, and the number of the protocol version these routes belong to. Needs no credentials.",
    responses((status = 200, description = "The server's identity.", body = MetaResponse))
)]
#[tracing::instrument(skip_all)]
async fn meta(
    State(state): State<AppState>,
    Extension(mount): Extension<Mount>,
) -> Json<MetaResponse> {
    Json(MetaResponse {
        app_name: "sovereign-notes".to_string(),
        app_version: state.app_version,
        protocol_version: mount.protocol_version(),
    })
}
