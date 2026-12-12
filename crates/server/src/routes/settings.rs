//! The user's drawing settings (#260): the pen preset and the paper new pages
//! start with, held per user so they follow the user from device to device.
//!
//! The first user-scoped storage the server has. A user who has never changed
//! a setting has no row and is answered the defaults; the rows appear with
//! their first change.

use axum::{
    Extension, Json,
    extract::State,
    http::StatusCode,
    response::{IntoResponse, Response},
};
use protocol::{DrawingSettings, DrawingSettingsUpdate, LibraryEvent, Paper, ToolPreset};
use sqlx::types::Json as Stored;
use tracing::Instrument as _;

use crate::AppState;
use crate::auth::Claims;
use crate::observability::{db_query_span, metered};

/// A settings-route failure: a status and a static reason, rendered as a
/// `text/plain` body like the page routes' errors.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SettingsError {
    status: StatusCode,
    message: &'static str,
}

impl SettingsError {
    const DB_OPERATION_FAILED: Self = Self {
        status: StatusCode::INTERNAL_SERVER_ERROR,
        message: "database operation failed",
    };

    fn invalid(message: &'static str) -> Self {
        Self {
            status: StatusCode::UNPROCESSABLE_ENTITY,
            message,
        }
    }
}

impl IntoResponse for SettingsError {
    fn into_response(self) -> Response {
        (self.status, self.message).into_response()
    }
}

fn server_error(error: sqlx::Error) -> SettingsError {
    tracing::error!(error = %error, "drawing settings database operation failed");
    SettingsError::DB_OPERATION_FAILED
}

/// A user's settings as stored: the scalar row, and their tool presets
/// gathered into one JSON array by the same statement, so the two are read at
/// one snapshot.
#[derive(sqlx::FromRow)]
struct SettingsRow {
    revision: i64,
    new_page_paper: String,
    tools: Stored<Vec<serde_json::Value>>,
}

/// The one read both routes share. A `'static` literal, which is what sqlx
/// accepts as audited SQL.
/// How many installations' counters are kept per user: far more than the
/// devices anyone draws on, few enough that the table cannot be grown by
/// sending a new `client_id` with every update.
const MAX_SETTINGS_CLIENTS: i64 = 32;

const SELECT_SETTINGS: &str = r#"
    SELECT s.revision, s.new_page_paper,
           COALESCE(
               (SELECT jsonb_agg(jsonb_build_object('id', t.tool_id, 'style', t.style))
                FROM user_tool_presets t WHERE t.owner_id = s.owner_id),
               '[]'::jsonb
           ) AS tools
    FROM user_settings s
    WHERE s.owner_id = $1
"#;

impl From<SettingsRow> for DrawingSettings {
    /// Always whole: every tool this version knows is answered, stored or
    /// not. A stored preset this version cannot read — a tool or a style a
    /// later release wrote before a rollback — is left out rather than failing
    /// the read, and its tool falls back to the default.
    fn from(row: SettingsRow) -> Self {
        let stored: Vec<ToolPreset> = row
            .tools
            .0
            .into_iter()
            .filter_map(|tool| serde_json::from_value::<ToolPreset>(tool).ok())
            .filter(|tool| tool.style.validate().is_ok())
            .collect();
        let defaults = DrawingSettings::default();
        let tools = defaults
            .tools
            .into_iter()
            .map(|default| {
                stored
                    .iter()
                    .find(|tool| tool.id == default.id)
                    .cloned()
                    .unwrap_or(default)
            })
            .collect();
        Self {
            revision: u64::try_from(row.revision).unwrap_or_default(),
            tools,
            new_page_paper: Paper::from_wire(&row.new_page_paper).unwrap_or_default(),
        }
    }
}

#[utoipa::path(
    get,
    path = "/settings/drawing",
    tag = "settings",
    summary = "The caller's drawing settings",
    description = "The pen preset and the paper new pages start with, as they follow the caller from device to device. A caller who has never changed a setting is answered the defaults, at revision `0`.",
    responses(
        (status = 200, description = "The settings, whole.", body = DrawingSettings),
        (status = 500, description = "The database operation failed."),
    )
)]
#[tracing::instrument(skip_all, fields(owner_id = %claims.sub))]
pub async fn get_drawing_settings(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
) -> Result<Json<DrawingSettings>, SettingsError> {
    let row = sqlx::query_as::<_, SettingsRow>(SELECT_SETTINGS)
        .bind(&claims.sub)
        .fetch_optional(metered(&state.db))
        .instrument(db_query_span!("SELECT", "get_drawing_settings"))
        .await
        .map_err(server_error)?;
    let settings = row.map(DrawingSettings::from).unwrap_or_default();
    tracing::debug!(revision = settings.revision, "drawing settings read");
    Ok(Json(settings))
}

/// `PATCH /settings/drawing`. Updates are applied in the order they arrive,
/// each changing only what it names — except one the server has already seen
/// or that was overtaken: an update whose `client_seq` is not above the
/// highest applied for its `client_id` changes nothing. Either way the answer
/// is the settings as they now stand, so a client that retries a lost answer
/// is told the truth without putting its old value back over a newer one.
#[utoipa::path(
    patch,
    path = "/settings/drawing",
    tag = "settings",
    summary = "Change the caller's drawing settings",
    description = "Changes the settings the body names and leaves the rest. Updates are applied in the order the server receives them. An update whose `client_seq` is not above the highest already applied for its `client_id` — a duplicate, a retry whose answer was lost, or one that was overtaken — is not applied. Either way the answer is the settings as they now stand. An applied update is sent to the caller's library sockets that asked for it, as `drawing-settings-changed`.",
    request_body = DrawingSettingsUpdate,
    responses(
        (status = 200, description = "The settings as they now stand, whether or not this update was applied.", body = DrawingSettings),
        (status = 400, description = "The body is not valid JSON."),
        (status = 415, description = "The request is not `Content-Type: application/json`."),
        (status = 422, description = "The JSON does not have the request's shape, or names a value that is not accepted: an unknown paper or tool, a style outside the stroke style's rules, a malformed `client_id`, a `client_seq` below 1, or nothing to change. Nothing was stored."),
        (status = 500, description = "The database operation failed."),
    )
)]
#[tracing::instrument(skip_all, fields(owner_id = %claims.sub))]
pub async fn update_drawing_settings(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
    Json(update): Json<DrawingSettingsUpdate>,
) -> Result<Json<DrawingSettings>, SettingsError> {
    let metrics = crate::observability::metrics();
    if let Err(reason) = update.validate() {
        // The reason is one of a fixed set; the values that failed are
        // arbitrary client input and are not logged.
        tracing::warn!(reason, "drawing settings update rejected: invalid");
        metrics.record_settings_update("invalid");
        return Err(SettingsError::invalid(reason));
    }

    let (settings, applied) =
        apply_update(&state, &claims.sub, &update)
            .await
            .map_err(|error| {
                metrics.record_settings_update("error");
                server_error(error)
            })?;

    if applied {
        tracing::info!(
            revision = settings.revision,
            pen = !update.tools.is_empty(),
            new_page_paper = update.new_page_paper.is_some(),
            "drawing settings updated"
        );
        metrics.record_settings_update("applied");
        state.realtime.publish_library_event(
            &claims.sub,
            LibraryEvent::DrawingSettingsChanged {
                settings: settings.clone(),
            },
        );
    } else {
        tracing::info!(
            revision = settings.revision,
            "drawing settings update not applied: already seen or overtaken"
        );
        metrics.record_settings_update("stale");
    }
    Ok(Json(settings))
}

/// Applies `update` unless it is stale, and reads the settings back, in one
/// transaction that holds the user's `user_settings` row lock throughout: a
/// user's updates are applied one at a time, in the order they take the lock,
/// and each answer is the settings exactly as that update left them.
async fn apply_update(
    state: &AppState,
    owner_id: &str,
    update: &DrawingSettingsUpdate,
) -> Result<(DrawingSettings, bool), sqlx::Error> {
    let mut tx = state
        .db
        .begin()
        .instrument(db_query_span!("BEGIN", "update_drawing_settings"))
        .await?;

    // The row the lock is taken on; a no-op for a user who already has one.
    sqlx::query(
        "INSERT INTO user_settings (owner_id) VALUES ($1) ON CONFLICT (owner_id) DO NOTHING",
    )
    .bind(owner_id)
    .execute(metered(&mut *tx))
    .instrument(db_query_span!("INSERT", "update_drawing_settings_ensure"))
    .await?;
    sqlx::query("SELECT revision FROM user_settings WHERE owner_id = $1 FOR UPDATE")
        .bind(owner_id)
        .fetch_one(metered(&mut *tx))
        .instrument(db_query_span!("SELECT", "update_drawing_settings_lock"))
        .await?;

    // `validate` bounds `client_seq` to what a BIGINT holds.
    let client_seq = i64::try_from(update.client_seq).unwrap_or(i64::MAX);
    let fresh = sqlx::query(
        r#"
        INSERT INTO user_settings_clients (owner_id, client_id, last_seq)
        VALUES ($1, $2, $3)
        ON CONFLICT (owner_id, client_id)
        DO UPDATE SET last_seq = EXCLUDED.last_seq, last_seen_at = clock_timestamp()
        WHERE user_settings_clients.last_seq < EXCLUDED.last_seq
        "#,
    )
    .bind(owner_id)
    .bind(&update.client_id)
    .bind(client_seq)
    .execute(metered(&mut *tx))
    .instrument(db_query_span!("INSERT", "update_drawing_settings_client"))
    .await?
    .rows_affected()
        > 0;

    if fresh {
        // Bounded per owner: a `client_id` is the caller's to choose, and an
        // honest device mints a new one on every reinstall. The installations
        // least recently applied for go. One of those coming back is a new
        // installation to the server: its next update is applied whatever
        // its counter, which is right for a device, and all an update
        // replayed from that long ago can do is what any update can.
        sqlx::query(
            r#"
            DELETE FROM user_settings_clients
            WHERE owner_id = $1 AND client_id IN (
                SELECT client_id FROM user_settings_clients
                WHERE owner_id = $1
                ORDER BY last_seen_at DESC, client_id
                OFFSET $2
            )
            "#,
        )
        .bind(owner_id)
        .bind(MAX_SETTINGS_CLIENTS)
        .execute(metered(&mut *tx))
        .instrument(db_query_span!("DELETE", "update_drawing_settings_evict"))
        .await?;
        for tool in &update.tools {
            sqlx::query(
                r#"
                INSERT INTO user_tool_presets (owner_id, tool_id, style)
                VALUES ($1, $2, $3)
                ON CONFLICT (owner_id, tool_id) DO UPDATE SET style = EXCLUDED.style
                "#,
            )
            .bind(owner_id)
            .bind(&tool.id)
            .bind(Stored(&tool.style))
            .execute(metered(&mut *tx))
            .instrument(db_query_span!("INSERT", "update_drawing_settings_tool"))
            .await?;
        }
        sqlx::query(
            r#"
            UPDATE user_settings
            SET revision = revision + 1,
                new_page_paper = COALESCE($2, new_page_paper),
                updated_at = now()
            WHERE owner_id = $1
            "#,
        )
        .bind(owner_id)
        .bind(update.new_page_paper.map(Paper::wire_value))
        .execute(metered(&mut *tx))
        .instrument(db_query_span!("UPDATE", "update_drawing_settings"))
        .await?;
    }

    let row = sqlx::query_as::<_, SettingsRow>(SELECT_SETTINGS)
        .bind(owner_id)
        .fetch_one(metered(&mut *tx))
        .instrument(db_query_span!("SELECT", "update_drawing_settings_read"))
        .await?;
    tx.commit()
        .instrument(db_query_span!("COMMIT", "update_drawing_settings"))
        .await?;
    Ok((DrawingSettings::from(row), fresh))
}

#[cfg(test)]
mod tests {
    use protocol::PEN_TOOL_ID;

    use super::*;

    fn row(tools: serde_json::Value, paper: &str) -> SettingsRow {
        SettingsRow {
            revision: 4,
            new_page_paper: paper.to_string(),
            tools: Stored(tools.as_array().expect("an array").clone()),
        }
    }

    fn pen(color: &str) -> serde_json::Value {
        let mut preset = ToolPreset::default_pen();
        preset.style.parameters.color = color.to_string();
        serde_json::to_value(preset).expect("serialises")
    }

    #[test]
    fn a_stored_pen_and_paper_are_answered_as_stored() {
        let settings =
            DrawingSettings::from(row(serde_json::json!([pen("#1E3A8A")]), "ruled-wide"));
        assert_eq!(settings.revision, 4);
        assert_eq!(settings.new_page_paper, Paper::RuledWide);
        assert_eq!(settings.tools.len(), 1);
        assert_eq!(
            settings
                .tool_style(PEN_TOOL_ID)
                .map(|style| style.parameters.color.as_str()),
            Some("#1E3A8A")
        );
    }

    /// A user who only ever changed the paper still has a pen.
    #[test]
    fn a_tool_never_stored_is_answered_as_its_default() {
        let settings = DrawingSettings::from(row(serde_json::json!([]), "squared-small"));
        assert_eq!(settings.tools, vec![ToolPreset::default_pen()]);
        assert_eq!(settings.new_page_paper, Paper::SquaredSmall);
    }

    /// What a later release may have stored before a rollback: none of it may
    /// fail the read or reach a client that would refuse it.
    #[test]
    fn what_this_version_cannot_read_falls_back_to_the_defaults() {
        let mut highlighter = pen("#FFFF00");
        highlighter["id"] = "highlighter".into();
        let mut future_style = pen("#000000");
        future_style["style"]["style_version"] = 3.into();
        let settings = DrawingSettings::from(row(
            serde_json::json!([highlighter, future_style, {"not": "a preset"}]),
            "dotted",
        ));
        assert_eq!(settings.tools, vec![ToolPreset::default_pen()]);
        assert_eq!(settings.new_page_paper, Paper::None);
    }
}
