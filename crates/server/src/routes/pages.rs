use axum::{
    Extension, Json,
    extract::{Path, State},
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};
use chrono::{DateTime, Utc};
use protocol::{
    CreatePageRequest, LibraryEvent, ListPagesResponse, PageIds, PageResponse, PageServerMessage,
    PageSummary, Paper, ThumbnailMetadata,
};
use tracing::Instrument as _;
use uuid::Uuid;

use crate::AppState;
use crate::api::Mount;
use crate::auth::Claims;
use crate::observability::{db_query_span, metered};

#[derive(sqlx::FromRow)]
struct PageRow {
    id: String,
    title: String,
    created_at: DateTime<Utc>,
    updated_at: DateTime<Utc>,
    thumbnail_status: Option<String>,
    thumbnail_seq: Option<i64>,
    paper: String,
    binned_at: Option<DateTime<Utc>>,
}

impl From<PageRow> for PageSummary {
    fn from(row: PageRow) -> Self {
        let id = row.id;
        let thumbnail = match (row.thumbnail_status.as_deref(), row.thumbnail_seq) {
            (Some("generating"), Some(seq)) => ThumbnailMetadata::Generating {
                source_seq: seq as u64,
            },
            (Some("available"), Some(seq)) => ThumbnailMetadata::Available {
                source_seq: seq as u64,
                url: crate::thumbnails::UNADDRESSED_THUMBNAIL_URL.to_string(),
            },
            (Some("failed"), Some(seq)) => ThumbnailMetadata::Failed {
                source_seq: seq as u64,
            },
            _ => ThumbnailMetadata::Empty,
        };
        Self {
            id,
            title: row.title,
            created_at: row.created_at.to_rfc3339(),
            updated_at: row.updated_at.to_rfc3339(),
            thumbnail,
            // A stored value outside the wire vocabulary is only reachable if
            // the `pages_paper_known` CHECK were dropped; degrade to a blank
            // page rather than failing the whole listing.
            paper: Paper::from_wire(&row.paper).unwrap_or_default(),
            binned_at: row.binned_at.map(|at| at.to_rfc3339()),
        }
    }
}

/// A page read: `$from` names the page rows as `p` (the table, or a CTE with
/// its columns), the newest thumbnail is joined in, and `$rest` filters and
/// orders. A macro rather than `format!` so every query stays a `'static`
/// literal, which is what sqlx accepts as audited SQL.
macro_rules! page_query {
    ($prefix:literal, $from:literal, $rest:literal) => {
        concat!(
            $prefix,
            " SELECT p.id, p.title, p.created_at, p.updated_at, p.paper, p.binned_at,
                     t.status AS thumbnail_status, t.source_seq AS thumbnail_seq
              FROM ",
            $from,
            " LEFT JOIN LATERAL (
                SELECT status, source_seq FROM page_thumbnails
                WHERE page_id = p.id ORDER BY source_seq DESC LIMIT 1
              ) t ON true ",
            $rest
        )
    };
}

/// A page-route failure, as the small half of every `Result` in this module.
///
/// The handlers used to carry an already-built `Response` in the `Err` variant.
/// A `Response` is 128 bytes, so every `Result` here — success path included —
/// was sized by its error (`clippy::result_large_err`). A status plus a static
/// message is 24, and axum renders the identical response through
/// `IntoResponse`: same code, same `text/plain` body.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ApiError {
    status: StatusCode,
    message: &'static str,
}

impl ApiError {
    const PAGE_NOT_FOUND: Self = Self {
        status: StatusCode::FORBIDDEN,
        message: "page not found",
    };
    /// A client-minted page id (#159) that is not `page_` and 32 lowercase
    /// hex digits.
    const INVALID_PAGE_ID: Self = Self {
        status: StatusCode::BAD_REQUEST,
        message: "invalid page id",
    };
    const THUMBNAIL_GONE: Self = Self {
        status: StatusCode::GONE,
        message: "thumbnail revision no longer available",
    };
    /// The page was permanently deleted (#631). Its own status, so a client
    /// tells "gone for good — you hold the only copy" from not-found.
    const PAGE_PURGED: Self = Self {
        status: StatusCode::GONE,
        message: "page permanently deleted",
    };
    /// Permanent deletion is only ever from the bin.
    const NOT_IN_BIN: Self = Self {
        status: StatusCode::CONFLICT,
        message: "page is not in the bin",
    };
    const DB_OPERATION_FAILED: Self = Self {
        status: StatusCode::INTERNAL_SERVER_ERROR,
        message: "database operation failed",
    };
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        (self.status, self.message).into_response()
    }
}

#[utoipa::path(
    get,
    path = "/pages",
    tag = "pages",
    summary = "List the caller's pages",
    description = "The caller's live pages, most recently updated first. Binned pages are not in the library; the bin lists them.",
    responses(
        (status = 200, description = "The library.", body = ListPagesResponse),
        (status = 500, description = "The database operation failed."),
    )
)]
#[tracing::instrument(skip_all, fields(owner_id = %claims.sub))]
pub async fn list_pages(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
    Extension(mount): Extension<Mount>,
) -> Result<Json<ListPagesResponse>, ApiError> {
    // Binned pages (#631) are not in the library; `GET /api/bin` lists them.
    let rows = sqlx::query_as::<_, PageRow>(page_query!(
        "",
        "pages p",
        "WHERE p.owner_id = $1 AND p.binned_at IS NULL
         ORDER BY p.updated_at DESC, p.created_at DESC"
    ))
    .bind(claims.sub.clone())
    .fetch_all(metered(&state.db))
    .instrument(db_query_span!("SELECT", "list_pages"))
    .await
    .map_err(server_error)?;

    // The count is the `db.query` span's `db.response.returned_rows`.
    tracing::debug!("pages listed");
    Ok(Json(ListPagesResponse {
        pages: mount.pages(rows.into_iter().map(PageSummary::from).collect()),
    }))
}

/// `POST /api/pages`. The server picks the id unless the client minted one
/// (#159: Android creates pages offline and replays the create, perhaps more
/// than once, when it reconnects):
///
/// - a new id is a `201` and a `page-created`, as a server-picked one is;
/// - the caller's own existing page is a `200` with the page as it stands
///   (binned or not, whatever the replayed title and paper say) and no event:
///   the replay of a create whose response was lost;
/// - another owner's id is the not-found `403` every page route gives a
///   stranger, so it never reveals the page exists;
/// - the caller's permanently deleted page is the `410` the other routes give,
///   and a malformed id is a `400`.
#[utoipa::path(
    post,
    path = "/pages",
    tag = "pages",
    summary = "Create a page",
    description = "The server picks the id unless the client minted one. A client that creates pages offline mints the id and may replay the create: a repeat by the same owner answers `200` with the page as it stands, so the replay is idempotent.",
    request_body = CreatePageRequest,
    responses(
        (status = 201, description = "The page was created.", body = PageResponse),
        (status = 200, description = "A replayed create: the caller already owns a page with this id. The page as it stands, binned or not, whatever the replayed title and paper say.", body = PageResponse),
        (status = 400, description = "The body is not valid JSON, or the client-minted id is not `page_` and 32 lowercase hex digits."),
        (status = 403, description = "The client-minted id belongs to another owner's page."),
        (status = 410, description = "The client-minted id is a page the caller permanently deleted; an id is never reused."),
        (status = 415, description = "The request is not `Content-Type: application/json`."),
        (status = 422, description = "The JSON does not have the request's shape."),
        (status = 500, description = "The database operation failed."),
    )
)]
#[tracing::instrument(skip_all, fields(owner_id = %claims.sub, page_id, client_minted))]
pub async fn create_page(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
    Extension(mount): Extension<Mount>,
    Json(payload): Json<CreatePageRequest>,
) -> Result<(StatusCode, Json<PageResponse>), ApiError> {
    let metrics = crate::observability::metrics();
    let title = payload
        .title
        .as_deref()
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .unwrap_or("");
    let client_minted = payload.id.is_some();
    let page_id = match payload.id {
        Some(id) if protocol::is_page_id(&id) => id,
        Some(_) => {
            // The id itself is not logged: it failed validation, so it is
            // arbitrary client input.
            tracing::warn!("page create rejected: the client-minted id is malformed");
            metrics.record_page_mutation("create_page", "invalid_id");
            return Err(ApiError::INVALID_PAGE_ID);
        }
        None => format!("page_{}", Uuid::new_v4().simple()),
    };
    let span = tracing::Span::current();
    span.record("page_id", page_id.as_str());
    span.record("client_minted", client_minted);

    let inserted = insert_page(&state, &page_id, &claims.sub, title, payload.paper)
        .await
        .map_err(|error| {
            metrics.record_page_mutation("create_page", "error");
            server_error(error)
        })?;

    let Some(row) = inserted else {
        // The id is taken, or was permanently deleted. Only the caller's own
        // page is answered as such; anything else is the stranger's answer.
        return match owned_page(&state, &page_id, &claims.sub).await? {
            Some(page) => {
                tracing::info!(
                    page_id = %page_id,
                    binned = page.binned_at.is_some(),
                    "page create replayed: the page already exists"
                );
                metrics.record_page_mutation("create_page", "replayed");
                Ok((
                    StatusCode::OK,
                    Json(PageResponse {
                        page: mount.page(page),
                    }),
                ))
            }
            None => Err(missing_page_metered(
                &state,
                &page_id,
                &claims.sub,
                "create_page",
                "page create",
            )
            .await),
        };
    };

    let page = PageSummary::from(row);
    tracing::info!(
        page_id = %page.id,
        paper = page.paper.wire_value(),
        titled = !page.title.is_empty(),
        client_minted,
        "page created",
    );
    state.realtime.publish_library_event(
        &claims.sub,
        LibraryEvent::PageCreated { page: page.clone() },
    );
    metrics.record_page_mutation("create_page", "success");
    Ok((
        StatusCode::CREATED,
        Json(PageResponse {
            page: mount.page(page),
        }),
    ))
}

/// Inserts a new page, or returns `None` when `page_id` is taken by a page
/// (anyone's) or was permanently deleted (by anyone, #631) — a purged id is
/// never reused, or a replayed create would resurrect a page its owner
/// destroyed.
///
/// One transaction, so a purge racing the insert cannot slip between them:
/// `ON CONFLICT DO NOTHING` waits out a concurrent purge's lock on the row it
/// deletes, and the `purged_pages` check runs after that, in its own statement
/// snapshot, so it sees what the purge recorded.
async fn insert_page(
    state: &AppState,
    page_id: &str,
    owner_id: &str,
    title: &str,
    paper: Paper,
) -> Result<Option<PageRow>, sqlx::Error> {
    let mut tx = state
        .db
        .begin()
        .instrument(db_query_span!("BEGIN", "create_page"))
        .await?;
    // A page is born with its paper — one round trip, no revision bump, and no
    // thumbnail job (a page with no ink has nothing to preview yet). Serde has
    // already rejected any value outside the wire vocabulary.
    let row = sqlx::query_as::<_, PageRow>(
        r#"
        INSERT INTO pages (id, owner_id, title, paper)
        VALUES ($1, $2, $3, $4)
        ON CONFLICT (id) DO NOTHING
        RETURNING id, title, created_at, updated_at, paper, binned_at, NULL::text AS thumbnail_status, NULL::bigint AS thumbnail_seq
        "#,
    )
    .bind(page_id)
    .bind(owner_id)
    .bind(title)
    .bind(paper.wire_value())
    .fetch_optional(metered(&mut *tx))
    .instrument(db_query_span!("INSERT", "create_page"))
    .await?;
    if row.is_none() {
        return Ok(None);
    }
    let purged: bool =
        sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM purged_pages WHERE id = $1)")
            .bind(page_id)
            .fetch_one(metered(&mut *tx))
            .instrument(db_query_span!("SELECT", "create_page_purged"))
            .await?;
    if purged {
        // Dropping the transaction rolls the insert back.
        return Ok(None);
    }
    tx.commit()
        .instrument(db_query_span!("COMMIT", "create_page"))
        .await?;
    Ok(row)
}

#[utoipa::path(
    get,
    path = "/pages/{page_id}",
    tag = "pages",
    summary = "Read a page",
    description = "A binned page is still readable, with `binned_at` set.",
    params(("page_id" = String, Path, description = "The page's id: `page_` and 32 lowercase hex digits.")),
    responses(
        (status = 200, description = "The page.", body = PageResponse),
        (status = 403, description = "No such page for this caller: it does not exist or belongs to someone else. One answer for both, so a stranger never learns a page exists."),
        (status = 410, description = "The page was permanently deleted."),
        (status = 500, description = "The database operation failed."),
    )
)]
#[tracing::instrument(skip_all, fields(page_id = %page_id, owner_id = %claims.sub))]
pub async fn get_page(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
    Extension(mount): Extension<Mount>,
    Path(page_id): Path<String>,
) -> Result<Json<PageResponse>, ApiError> {
    // A binned page is still readable (with `binned_at` set): the bin shows it.
    let row = sqlx::query_as::<_, PageRow>(page_query!(
        "",
        "pages p",
        "WHERE p.id = $1 AND p.owner_id = $2"
    ))
    .bind(&page_id)
    .bind(&claims.sub)
    .fetch_optional(metered(&state.db))
    .instrument(db_query_span!("SELECT", "get_page"))
    .await
    .map_err(server_error)?;

    match row {
        Some(row) => {
            tracing::debug!("page read");
            Ok(Json(PageResponse {
                page: mount.page(PageSummary::from(row)),
            }))
        }
        None => Err(missing_page(&state, &page_id, &claims.sub, "page read").await),
    }
}

#[utoipa::path(
    get,
    path = "/pages/{page_id}/thumbnails/{source_seq}",
    tag = "pages",
    summary = "Fetch a page thumbnail",
    description = "One revision of a page's thumbnail, addressed by the `url` of a `ThumbnailMetadata` whose status is `available`. A revision never changes, so the response is cacheable forever.",
    params(
        ("page_id" = String, Path, description = "The page's id: `page_` and 32 lowercase hex digits."),
        ("source_seq" = u64, Path, description = "The page sequence number the thumbnail was rendered from."),
    ),
    responses(
        (status = 200, description = "The thumbnail, as a PNG.", content_type = "image/png"),
        (status = 400, description = "`source_seq` is not an unsigned integer."),
        (status = 403, description = "No such page for this caller: it does not exist or belongs to someone else. One answer for both, so a stranger never learns a page exists."),
        (status = 410, description = "This revision is no longer available: a newer one replaced it, or it is still being generated."),
        (status = 500, description = "The database operation failed."),
    )
)]
#[tracing::instrument(
    skip_all,
    fields(page_id = %page_id, source_seq = source_seq, owner_id = %claims.sub)
)]
pub async fn get_thumbnail(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
    Path((page_id, source_seq)): Path<(String, u64)>,
) -> Result<Response, ApiError> {
    let owned: bool =
        sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM pages WHERE id = $1 AND owner_id = $2)")
            .bind(&page_id)
            .bind(&claims.sub)
            .fetch_one(metered(&state.db))
            .instrument(db_query_span!("SELECT", "get_thumbnail_owner"))
            .await
            .map_err(server_error)?;
    if !owned {
        tracing::warn!(
            page_id = %page_id,
            source_seq,
            "thumbnail read rejected: page not found or not owned by the caller"
        );
        return Err(ApiError::PAGE_NOT_FOUND);
    }
    let png = sqlx::query_scalar::<_, Vec<u8>>(
        "SELECT png FROM page_thumbnails WHERE page_id = $1 AND source_seq = $2 AND status = 'available'",
    )
    .bind(&page_id)
    .bind(source_seq as i64)
    .fetch_optional(metered(&state.db))
    .instrument(db_query_span!("SELECT", "get_thumbnail_png"))
    .await
    .map_err(server_error)?;
    match png {
        Some(bytes) => {
            tracing::debug!("thumbnail served");
            Ok((
                [
                    (header::CONTENT_TYPE, "image/png"),
                    (
                        header::CACHE_CONTROL,
                        "private, max-age=31536000, immutable",
                    ),
                ],
                bytes,
            )
                .into_response())
        }
        None => {
            // A superseded or still-generating revision: the client asked for an
            // artifact that retention (or a newer commit) has moved past.
            tracing::warn!(
                page_id = %page_id,
                source_seq,
                "thumbnail read rejected: revision not available"
            );
            Err(ApiError::THUMBNAIL_GONE)
        }
    }
}

/// Why a page operation found no page for its caller: permanently deleted
/// (`410`, #631), or not found or not theirs — one answer on purpose (a 403
/// either way), so the log line does not distinguish those two either.
async fn missing_page(state: &AppState, page_id: &str, owner_id: &str, what: &str) -> ApiError {
    match crate::realtime::page_was_purged(&state.db, page_id, owner_id).await {
        Ok(true) => {
            tracing::warn!(page_id, "{what} rejected: the page was permanently deleted");
            ApiError::PAGE_PURGED
        }
        Ok(false) => {
            tracing::warn!(
                page_id,
                "{what} rejected: not found or not owned by the caller"
            );
            ApiError::PAGE_NOT_FOUND
        }
        Err(error) => server_error(error),
    }
}

/// [`missing_page`] (`what` names it in the log line), counted under
/// `operation`: `page_gone` for the owner's own permanently deleted page, as
/// the page channel counts it, `not_found` for a missing or foreign one, and
/// `error` when the lookup itself failed.
async fn missing_page_metered(
    state: &AppState,
    page_id: &str,
    owner_id: &str,
    operation: &'static str,
    what: &str,
) -> ApiError {
    let missing = missing_page(state, page_id, owner_id, what).await;
    let result = if missing == ApiError::PAGE_PURGED {
        "page_gone"
    } else if missing == ApiError::PAGE_NOT_FOUND {
        "not_found"
    } else {
        "error"
    };
    crate::observability::metrics().record_page_mutation(operation, result);
    missing
}

/// Reads one of the caller's pages, live or binned.
async fn owned_page(
    state: &AppState,
    page_id: &str,
    owner_id: &str,
) -> Result<Option<PageSummary>, ApiError> {
    let row = sqlx::query_as::<_, PageRow>(page_query!(
        "",
        "pages p",
        "WHERE p.id = $1 AND p.owner_id = $2"
    ))
    .bind(page_id)
    .bind(owner_id)
    .fetch_optional(metered(&state.db))
    .instrument(db_query_span!("SELECT", "owned_page"))
    .await
    .map_err(server_error)?;
    Ok(row.map(PageSummary::from))
}

/// `DELETE /api/pages/{id}` — moves the page to the bin (#631). Nothing is
/// destroyed: ink, tombstones and thumbnails stay, the page simply leaves the
/// library (and search, once #151 lands) on every client. Idempotent: binning
/// a binned page is a `204` that changes and announces nothing.
#[utoipa::path(
    delete,
    path = "/pages/{page_id}",
    tag = "pages",
    summary = "Move a page to the bin",
    description = "Nothing is destroyed: the page leaves the library with its ink intact and can be restored. Idempotent: binning a binned page changes and announces nothing.",
    params(("page_id" = String, Path, description = "The page's id: `page_` and 32 lowercase hex digits.")),
    responses(
        (status = 204, description = "The page is in the bin."),
        (status = 403, description = "No such page for this caller: it does not exist or belongs to someone else. One answer for both, so a stranger never learns a page exists."),
        (status = 410, description = "The page was permanently deleted."),
        (status = 500, description = "The database operation failed."),
    )
)]
#[tracing::instrument(skip_all, fields(page_id = %page_id, owner_id = %claims.sub))]
pub async fn delete_page(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
    Path(page_id): Path<String>,
) -> Result<StatusCode, ApiError> {
    let metrics = crate::observability::metrics();
    // `updated_at` is deliberately untouched: it means "last edited", and a
    // restored page goes back to where it was in the library.
    let binned = sqlx::query_as::<_, PageRow>(page_query!(
        "WITH p AS (
           UPDATE pages SET binned_at = now()
           WHERE id = $1 AND owner_id = $2 AND binned_at IS NULL
           RETURNING id, title, created_at, updated_at, paper, binned_at
         )",
        "p",
        ""
    ))
    .bind(&page_id)
    .bind(&claims.sub)
    .fetch_optional(metered(&state.db))
    .instrument(db_query_span!("UPDATE", "bin_page"))
    .await
    .map_err(|error| {
        metrics.record_page_mutation("bin_page", "error");
        server_error(error)
    })?;

    let Some(row) = binned else {
        return match owned_page(&state, &page_id, &claims.sub).await? {
            Some(_) => {
                tracing::debug!("page already in the bin");
                metrics.record_page_mutation("bin_page", "noop");
                Ok(StatusCode::NO_CONTENT)
            }
            None => {
                Err(
                    missing_page_metered(&state, &page_id, &claims.sub, "bin_page", "page bin")
                        .await,
                )
            }
        };
    };

    let page = PageSummary::from(row);
    let binned_at = page.binned_at.clone().unwrap_or_default();
    tracing::info!(page_id = %page_id, "page moved to the bin");
    state
        .realtime
        .publish_library_event(&claims.sub, LibraryEvent::PageBinned { page });
    // Every open session on the page learns at once, so a device drawing on it
    // can say its ink is going to a binned page.
    state
        .realtime
        .publish_page(&page_id, PageServerMessage::PageBinned { binned_at });
    metrics.record_page_mutation("bin_page", "success");
    Ok(StatusCode::NO_CONTENT)
}

/// `POST /api/pages/{id}/restore` — brings a page back from the bin with all
/// its ink, thumbnails and (once #151 lands) search results, at its old place
/// in the library. Idempotent: restoring a live page returns it unchanged.
#[utoipa::path(
    post,
    path = "/pages/{page_id}/restore",
    tag = "bin",
    summary = "Restore a page from the bin",
    description = "Brings the page back with all its ink, at its old place in the library. Idempotent: restoring a live page returns it unchanged.",
    params(("page_id" = String, Path, description = "The page's id: `page_` and 32 lowercase hex digits.")),
    responses(
        (status = 200, description = "The page, live again.", body = PageResponse),
        (status = 403, description = "No such page for this caller: it does not exist or belongs to someone else. One answer for both, so a stranger never learns a page exists."),
        (status = 410, description = "The page was permanently deleted."),
        (status = 500, description = "The database operation failed."),
    )
)]
#[tracing::instrument(skip_all, fields(page_id = %page_id, owner_id = %claims.sub))]
pub async fn restore_page(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
    Extension(mount): Extension<Mount>,
    Path(page_id): Path<String>,
) -> Result<Json<PageResponse>, ApiError> {
    let metrics = crate::observability::metrics();
    let restored = sqlx::query_as::<_, PageRow>(page_query!(
        "WITH p AS (
           UPDATE pages SET binned_at = NULL
           WHERE id = $1 AND owner_id = $2 AND binned_at IS NOT NULL
           RETURNING id, title, created_at, updated_at, paper, binned_at
         )",
        "p",
        ""
    ))
    .bind(&page_id)
    .bind(&claims.sub)
    .fetch_optional(metered(&state.db))
    .instrument(db_query_span!("UPDATE", "restore_page"))
    .await
    .map_err(|error| {
        metrics.record_page_mutation("restore_page", "error");
        server_error(error)
    })?;

    let Some(row) = restored else {
        return match owned_page(&state, &page_id, &claims.sub).await? {
            Some(page) => {
                tracing::debug!("page is not in the bin; nothing to restore");
                metrics.record_page_mutation("restore_page", "noop");
                Ok(Json(PageResponse {
                    page: mount.page(page),
                }))
            }
            None => Err(missing_page_metered(
                &state,
                &page_id,
                &claims.sub,
                "restore_page",
                "page restore",
            )
            .await),
        };
    };

    let page = PageSummary::from(row);
    tracing::info!(page_id = %page_id, "page restored from the bin");
    state.realtime.publish_library_event(
        &claims.sub,
        LibraryEvent::PageRestored { page: page.clone() },
    );
    state
        .realtime
        .publish_page(&page_id, PageServerMessage::PageRestored);
    metrics.record_page_mutation("restore_page", "success");
    Ok(Json(PageResponse {
        page: mount.page(page),
    }))
}

/// `GET /api/bin` — the caller's binned pages, most recently binned first,
/// each with its thumbnail and `binned_at`.
#[utoipa::path(
    get,
    path = "/bin",
    tag = "bin",
    summary = "List the caller's binned pages",
    description = "Most recently binned first, each with its thumbnail and `binned_at`.",
    responses(
        (status = 200, description = "The bin.", body = ListPagesResponse),
        (status = 500, description = "The database operation failed."),
    )
)]
#[tracing::instrument(skip_all, fields(owner_id = %claims.sub))]
pub async fn list_bin(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
    Extension(mount): Extension<Mount>,
) -> Result<Json<ListPagesResponse>, ApiError> {
    let rows = sqlx::query_as::<_, PageRow>(page_query!(
        "",
        "pages p",
        "WHERE p.owner_id = $1 AND p.binned_at IS NOT NULL
         ORDER BY p.binned_at DESC, p.id"
    ))
    .bind(&claims.sub)
    .fetch_all(metered(&state.db))
    .instrument(db_query_span!("SELECT", "list_bin"))
    .await
    .map_err(server_error)?;
    tracing::debug!("bin listed");
    Ok(Json(ListPagesResponse {
        pages: mount.pages(rows.into_iter().map(PageSummary::from).collect()),
    }))
}

/// Permanently deletes the caller's binned pages among `page_ids` — never a
/// page that is live, another owner's, or not named. One transaction removes
/// the rows — their ink, tombstones and
/// thumbnails go by cascade, and a thumbnail job still in flight finds its row
/// gone and drops itself — and records each id in `purged_pages`, so a later
/// write for it gets the definitive `page_deleted` answer. Returns the ids.
async fn purge_binned(
    state: &AppState,
    owner_id: &str,
    page_ids: &[String],
) -> Result<Vec<String>, sqlx::Error> {
    let mut tx = state
        .db
        .begin()
        .instrument(db_query_span!("BEGIN", "purge_pages"))
        .await?;
    let purged: Vec<String> = sqlx::query_scalar(
        "DELETE FROM pages
         WHERE owner_id = $1 AND binned_at IS NOT NULL AND id = ANY($2)
         RETURNING id",
    )
    .bind(owner_id)
    .bind(page_ids)
    .fetch_all(metered(&mut *tx))
    .instrument(db_query_span!("DELETE", "purge_pages"))
    .await?;
    sqlx::query(
        "INSERT INTO purged_pages (id, owner_id)
         SELECT id, $2 FROM unnest($1::text[]) AS purged(id)
         ON CONFLICT (id) DO NOTHING",
    )
    .bind(&purged)
    .bind(owner_id)
    .execute(metered(&mut *tx))
    .instrument(db_query_span!("INSERT", "record_purged_pages"))
    .await?;
    tx.commit()
        .instrument(db_query_span!("COMMIT", "purge_pages"))
        .await?;
    Ok(purged)
}

/// Tells every client a page is gone for good: the library drops it, and a
/// session still open on it gets the definitive `page_deleted`.
fn announce_purged(state: &AppState, owner_id: &str, page_id: String) {
    state
        .realtime
        .publish_page(&page_id, crate::realtime::page_deleted_error(None));
    state
        .realtime
        .publish_library_event(owner_id, LibraryEvent::PageDeleted { page_id });
}

/// `DELETE /api/bin/{id}` — permanently deletes one page, the only destructive
/// step there is (#631), and only from the bin: a live page is a `409`.
/// Idempotent: a page already permanently deleted is a `204`.
#[utoipa::path(
    delete,
    path = "/bin/{page_id}",
    tag = "bin",
    summary = "Permanently delete a binned page",
    description = "The only destructive operation, and only from the bin. Idempotent: a page already permanently deleted is a `204`.",
    params(("page_id" = String, Path, description = "The page's id: `page_` and 32 lowercase hex digits.")),
    responses(
        (status = 204, description = "The page, its ink and everything derived from it are gone."),
        (status = 403, description = "No such page for this caller: it does not exist or belongs to someone else. One answer for both, so a stranger never learns a page exists."),
        (status = 409, description = "The page is live, not in the bin."),
        (status = 500, description = "The database operation failed."),
    )
)]
#[tracing::instrument(skip_all, fields(page_id = %page_id, owner_id = %claims.sub))]
pub async fn purge_page(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
    Path(page_id): Path<String>,
) -> Result<StatusCode, ApiError> {
    let metrics = crate::observability::metrics();
    let purged = purge_binned(&state, &claims.sub, std::slice::from_ref(&page_id))
        .await
        .map_err(|error| {
            metrics.record_page_mutation("purge_page", "error");
            server_error(error)
        })?;
    if purged.is_empty() {
        if owned_page(&state, &page_id, &claims.sub).await?.is_some() {
            tracing::warn!(page_id = %page_id, "permanent delete rejected: the page is not in the bin");
            metrics.record_page_mutation("purge_page", "not_binned");
            return Err(ApiError::NOT_IN_BIN);
        }
        let missing = missing_page(&state, &page_id, &claims.sub, "permanent delete").await;
        if missing == ApiError::PAGE_PURGED {
            metrics.record_page_mutation("purge_page", "noop");
            return Ok(StatusCode::NO_CONTENT);
        }
        metrics.record_page_mutation("purge_page", "not_found");
        return Err(missing);
    }
    tracing::info!(page_id = %page_id, "page permanently deleted");
    announce_purged(&state, &claims.sub, page_id);
    metrics.record_page_mutation("purge_page", "success");
    Ok(StatusCode::NO_CONTENT)
}

/// `DELETE /api/bin` — empties the bin: permanently deletes the binned pages
/// the body names, which are the ones the user was shown and confirmed, and
/// answers with the ids it deleted. A page binned elsewhere after that is not
/// in the list, so it survives to be restored; a named page restored meanwhile
/// is live, so it survives too and is not in the answer.
#[utoipa::path(
    delete,
    path = "/bin",
    tag = "bin",
    summary = "Empty the bin",
    description = "Permanently deletes the binned pages the body names, which are the ones the user was shown and confirmed. A page binned after that is not named, so it survives; a named page restored meanwhile is live, so it survives too.",
    request_body = PageIds,
    responses(
        (status = 200, description = "The ids that were permanently deleted.", body = PageIds),
        (status = 400, description = "The body is not valid JSON."),
        (status = 415, description = "The request is not `Content-Type: application/json`."),
        (status = 422, description = "The JSON does not have the request's shape."),
        (status = 500, description = "The database operation failed."),
    )
)]
#[tracing::instrument(skip_all, fields(owner_id = %claims.sub, requested = request.page_ids.len(), purged))]
pub async fn empty_bin(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
    Json(request): Json<PageIds>,
) -> Result<Json<PageIds>, ApiError> {
    let metrics = crate::observability::metrics();
    let purged = purge_binned(&state, &claims.sub, &request.page_ids)
        .await
        .map_err(|error| {
            metrics.record_page_mutation("empty_bin", "error");
            server_error(error)
        })?;
    tracing::Span::current().record("purged", purged.len());
    tracing::info!(purged = purged.len(), "bin emptied");
    for page_id in &purged {
        announce_purged(&state, &claims.sub, page_id.clone());
    }
    metrics.record_page_mutation("empty_bin", "success");
    Ok(Json(PageIds { page_ids: purged }))
}

fn server_error(error: sqlx::Error) -> ApiError {
    tracing::error!(error = %error, "page database operation failed");
    ApiError::DB_OPERATION_FAILED
}

#[cfg(test)]
fn test_claims(sub: &str) -> Claims {
    Claims {
        sub: sub.to_string(),
        email: None,
        preferred_username: None,
        scope: None,
        iss: "test".to_string(),
        exp: u64::MAX,
    }
}

#[cfg(test)]
fn client_minted_create(id: &str) -> Json<CreatePageRequest> {
    Json(CreatePageRequest {
        id: Some(id.to_string()),
        title: None,
        paper: Paper::default(),
    })
}

/// `create_page`'s outcomes on the page-mutation metric (#159): the signals
/// that show replayed offline creates and misbehaving clients in production.
/// The metrics are process-wide and tests run in parallel, so each asserts
/// its own count rose rather than an absolute value.
#[cfg(test)]
mod create_page_metrics {
    use super::*;

    #[tokio::test]
    async fn a_malformed_client_minted_id_counts_invalid_id() {
        let metrics = crate::observability::metrics();
        let before = metrics.page_mutation_count("create_page", "invalid_id");

        let result = create_page(
            State(AppState::for_tests()),
            Extension(test_claims("metrics-owner")),
            Extension(crate::api::v10::MOUNT),
            client_minted_create("not-a-page-id"),
        )
        .await;

        assert!(matches!(result, Err(error) if error.status == StatusCode::BAD_REQUEST));
        assert!(metrics.page_mutation_count("create_page", "invalid_id") > before);
    }

    #[cfg(feature = "postgres-tests")]
    #[sqlx::test(migrations = "./migrations")]
    async fn a_replayed_create_counts_replayed(pool: sqlx::PgPool) {
        let metrics = crate::observability::metrics();
        let state = AppState {
            db: pool,
            ..AppState::for_tests()
        };
        let id = "page_0123456789abcdef0123456789abcdef";
        let created_before = metrics.page_mutation_count("create_page", "success");
        let replayed_before = metrics.page_mutation_count("create_page", "replayed");

        let first = create_page(
            State(state.clone()),
            Extension(test_claims("metrics-owner")),
            Extension(crate::api::v10::MOUNT),
            client_minted_create(id),
        )
        .await
        .map(|(status, _)| status);
        let replay = create_page(
            State(state),
            Extension(test_claims("metrics-owner")),
            Extension(crate::api::v10::MOUNT),
            client_minted_create(id),
        )
        .await
        .map(|(status, _)| status);

        assert!(matches!(first, Ok(StatusCode::CREATED)));
        assert!(matches!(replay, Ok(StatusCode::OK)));
        assert!(metrics.page_mutation_count("create_page", "success") > created_before);
        assert!(metrics.page_mutation_count("create_page", "replayed") > replayed_before);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::to_bytes;

    async fn rendered(error: ApiError) -> (StatusCode, String, String) {
        let response = error.into_response();
        let status = response.status();
        let content_type = response
            .headers()
            .get(header::CONTENT_TYPE)
            .and_then(|value| value.to_str().ok())
            .unwrap_or_default()
            .to_string();
        let body = to_bytes(response.into_body(), usize::MAX)
            .await
            .expect("error body should be readable");
        (
            status,
            content_type,
            String::from_utf8(body.to_vec()).expect("error body should be UTF-8"),
        )
    }

    // The Err variant moved from a built `Response` to `ApiError`, so every
    // status/body pair the handlers can return is pinned here — the shrink must
    // not have changed a single byte a client sees.
    #[tokio::test]
    async fn api_errors_render_the_same_responses_as_before() {
        for (error, expected_status, expected_body) in [
            (
                ApiError::PAGE_NOT_FOUND,
                StatusCode::FORBIDDEN,
                "page not found",
            ),
            (
                ApiError::THUMBNAIL_GONE,
                StatusCode::GONE,
                "thumbnail revision no longer available",
            ),
            (
                ApiError::DB_OPERATION_FAILED,
                StatusCode::INTERNAL_SERVER_ERROR,
                "database operation failed",
            ),
            (
                ApiError::PAGE_PURGED,
                StatusCode::GONE,
                "page permanently deleted",
            ),
            (
                ApiError::NOT_IN_BIN,
                StatusCode::CONFLICT,
                "page is not in the bin",
            ),
            (
                ApiError::INVALID_PAGE_ID,
                StatusCode::BAD_REQUEST,
                "invalid page id",
            ),
        ] {
            let (status, content_type, body) = rendered(error).await;
            assert_eq!(status, expected_status);
            assert_eq!(content_type, "text/plain; charset=utf-8");
            assert_eq!(body, expected_body);
        }
    }

    // A sqlx failure must stay a 500 with the generic body — the log line carries
    // the detail, the client never does.
    #[tokio::test]
    async fn server_error_maps_sqlx_failures_to_a_generic_500() {
        let (status, _, body) = rendered(server_error(sqlx::Error::RowNotFound)).await;
        assert_eq!(status, StatusCode::INTERNAL_SERVER_ERROR);
        assert_eq!(body, "database operation failed");
    }

    // The whole point of the change: the success path no longer pays for the
    // error path. 128 bytes is clippy's `result_large_err` threshold, which a
    // bare `Response` hits exactly.
    #[test]
    fn the_error_variant_stays_small() {
        assert!(
            size_of::<ApiError>() < 128,
            "ApiError is {} bytes; result_large_err fires at 128",
            size_of::<ApiError>()
        );
    }
}
