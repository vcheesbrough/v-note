//! The `v9` shim: protocol 9's routes, under `/api/v9`.
//!
//! Every operation's wire shape is the one `routes` and `realtime` already
//! speak, so the shim is the route table and its [`Mount`] — there is nothing
//! to translate yet. The table is also mounted at v9's pre-handshake address
//! (`/api`, [`Mount::PRE_HANDSHAKE`]).

use axum::extract::State;
use axum::middleware;
use axum::routing::{delete, get, post};
use axum::{Extension, Json, Router};
use protocol::MetaResponse;

use super::{Mount, Version};
use crate::AppState;
use crate::auth::auth_middleware;
use crate::realtime::{page_socket, realtime_socket, realtime_ticket};
use crate::routes::auth::me;
use crate::routes::pages::{
    create_page, delete_page, empty_bin, get_page, get_thumbnail, list_bin, list_pages, purge_page,
    restore_page,
};
use crate::routes::telemetry_config::telemetry_config;

pub(crate) const VERSION: Version = Version {
    name: "v9",
    deprecated_at: None,
    shim,
};

fn shim(state: &AppState) -> Router {
    operations(state, Mount::new("/api/v9", protocol::PROTOCOL_VERSION))
}

/// Protocol 9's operations, relative to wherever `mount` says they answer.
pub(crate) fn operations(state: &AppState, mount: Mount) -> Router {
    let public = Router::new().route("/meta", get(meta));

    let protected = Router::new()
        .route("/me", get(me))
        .route("/pages", get(list_pages).post(create_page))
        .route("/pages/{page_id}", get(get_page).delete(delete_page))
        .route("/pages/{page_id}/restore", post(restore_page))
        .route("/bin", get(list_bin).delete(empty_bin))
        .route("/bin/{page_id}", delete(purge_page))
        .route(
            "/pages/{page_id}/thumbnails/{source_seq}",
            get(get_thumbnail),
        )
        .route("/realtime-ticket", post(realtime_ticket))
        .route("/telemetry/config", get(telemetry_config))
        .route_layer(middleware::from_fn_with_state(
            state.clone(),
            auth_middleware,
        ));

    // The realtime upgrades authenticate themselves (a ticket, or a bearer):
    // a browser socket cannot carry the header the middleware reads.
    let realtime = Router::new()
        .route("/realtime", get(realtime_socket))
        .route("/pages/{page_id}/realtime", get(page_socket));

    public
        .merge(protected)
        .merge(realtime)
        .layer(Extension(mount))
        .with_state(state.clone())
}

#[tracing::instrument(skip_all)]
async fn meta(
    State(state): State<AppState>,
    Extension(mount): Extension<Mount>,
) -> Json<MetaResponse> {
    Json(MetaResponse {
        app_name: "v-note".to_string(),
        app_version: state.app_version,
        protocol_version: mount.protocol_version(),
    })
}
