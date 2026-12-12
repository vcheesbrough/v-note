use serde::{Deserialize, Serialize};

pub mod paper;
pub mod settings;
pub mod versioning;

// Named re-exports only — a glob would pull `Paper::None` into scope and shadow
// `Option::None` at every call site.
pub use paper::{
    GRID_SPACING_LARGE, GRID_SPACING_SMALL, MARGIN_COLOR, MARGIN_COLOR_RGB, MARGIN_LINE_WIDTH,
    MARGIN_X, MAX_EXACT_PAPER_WORLD_EXTENT, MAX_PAPER_MARKS_PER_AXIS, MIN_PAPER_MARK_DEVICE_PITCH,
    MIN_PAPER_MARK_DEVICE_WIDTH, PAPER_TEXTURE_COLOR, PAPER_TEXTURE_COLOR_RGB,
    PAPER_TEXTURE_MAX_ALPHA, PAPER_TEXTURE_TILE_SIZE, Paper, PaperMark, PaperMarkKind, RULE_COLOR,
    RULE_COLOR_RGB, RULE_LINE_WIDTH, RULE_SPACING_NARROW, RULE_SPACING_WIDE, WorldViewport,
    is_ink_classified, paper_family_visible, paper_has_texture, paper_mark_device_width,
    paper_marks, paper_texture_alpha, paper_texture_tile, preview_viewport, visit_paper_marks,
};

pub use settings::{
    DrawingSettings, DrawingSettingsUpdate, MAX_CLIENT_ID_LEN, MAX_CLIENT_SEQ, MIN_CLIENT_ID_LEN,
    PEN_TOOL_ID, ToolPreset, is_client_id,
};

/// The protocol version this crate's wire types define: the messages of
/// `v10`, served under `/api/v10/` (#404, [`versioning`]). A change to any of
/// them is a new version with its own wire definition, never an edit here —
/// `docs/PLAN.md` → Client–server version alignment.
pub const PROTOCOL_VERSION: u32 = 10;

/// The request-correlation header. Clients send one per HTTP call and WSS
/// handshake; the server echoes it on the response and stamps it on every log
/// line and span for that request. Lowercase because HTTP header names are
/// case-insensitive and the server builds its `HeaderName` from this literal.
pub const REQUEST_ID_HEADER: &str = "x-request-id";

#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct HealthResponse {
    pub status: String,
}

#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct MetaResponse {
    pub app_name: String,
    pub app_version: String,
    pub protocol_version: u32,
}

#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct MeResponse {
    pub sub: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub email: Option<String>,
}

/// `GET /api/telemetry/config` (#439): where a signed-in client sends its OTLP,
/// and the credential to send it with. Only ever a `200` body — an environment
/// with client telemetry off answers `204` with no body, which a client treats
/// exactly like a failed fetch: telemetry is never initialised.
///
/// Additive: no protocol bump. A client talking to a server that predates the
/// route gets a `404`, which is "no configuration" by the same rule.
#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TelemetryConfigResponse {
    /// Bare origin of the OTLP ingest; the client appends `/v1/traces` and
    /// `/v1/logs`. Configured, never derived from the app's own origin.
    pub endpoint: String,
    /// The OIDC access token the request itself was authenticated with. The
    /// ingest accepts only a bearer, so the SPA — whose session is an `HttpOnly`
    /// cookie — has no other way to hold one. Android ignores it: it already
    /// holds its own.
    pub access_token: String,
    /// The token's `exp`, in Unix seconds, so a client can fetch a fresh one
    /// before it lapses rather than spending a batch on a certain `401`.
    pub expires_at: u64,
}

#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PageSummary {
    pub id: String,
    pub title: String,
    pub created_at: String,
    pub updated_at: String,
    pub thumbnail: ThumbnailMetadata,
    /// The page's paper (rule lines). Always serialized, but defaulted on read
    /// so pre-v5 payloads still parse as blank pages.
    #[serde(default)]
    pub paper: Paper,
    /// When the page was moved to the bin (RFC 3339), or absent for a live
    /// page (#631, protocol 9). Only the bin listing and `page-binned` carry
    /// it: the library listing never holds a binned page.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub binned_at: Option<String>,
}

#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "status", rename_all = "kebab-case")]
pub enum ThumbnailMetadata {
    Empty,
    Generating { source_seq: u64 },
    Available { source_seq: u64, url: String },
    Failed { source_seq: u64 },
}

#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ListPagesResponse {
    pub pages: Vec<PageSummary>,
}

#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PageResponse {
    pub page: PageSummary,
}

#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CreatePageRequest {
    /// A page id the client minted itself (#159): Android creates pages offline
    /// and replays the create when it reconnects, possibly more than once.
    /// Absent ⇒ the server picks one (the SPA's path). Present, it must be a
    /// [`is_page_id`] id; a repeat by the same owner answers `200` with the
    /// page as it stands, so the replay is idempotent.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    /// Paper for the new page. Absent ⇒ `none`. Carrying it on create (rather
    /// than a post-create `SetPaper`) is how a client's sticky default lands:
    /// one round trip, no revision bump, page born with its paper.
    #[serde(default)]
    pub paper: Paper,
}

/// Whether `id` is a well-formed page id: `page_` and 32 lowercase hex digits —
/// the shape the server mints (a simple-form UUID) and the only shape it
/// accepts from a client that mints its own (#159).
pub fn is_page_id(id: &str) -> bool {
    id.strip_prefix("page_").is_some_and(|hex| {
        hex.len() == 32
            && hex
                .bytes()
                .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
    })
}

/// `DELETE /api/bin` (#631), both ways. The request names the binned pages to
/// delete permanently — the ones the user was shown when they confirmed, so a
/// page binned after that is not destroyed unseen. The response names the ones
/// that were: a named page restored meanwhile is not among them.
#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PageIds {
    pub page_ids: Vec<String>,
}

#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct RealtimeTicketResponse {
    pub ticket: String,
    pub expires_at: String,
}

/// The owner's library channel. Since protocol 9 (#631) a page has three
/// states — live, in the bin, permanently deleted — and each transition has
/// its own event: `page-binned` (live → bin), `page-restored` (bin → live)
/// and `page-deleted` (bin → gone, the only destructive one).
///
/// Since protocol 10 (#260) it also carries `drawing-settings-changed` — to
/// the sockets that asked for it when they opened, and to no other.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "type", rename_all = "kebab-case")]
pub enum LibraryEvent {
    PageCreated {
        page: PageSummary,
    },
    /// The page was permanently deleted: it, its ink and everything derived
    /// from it are gone. Before protocol 9 this was the only delete.
    PageDeleted {
        page_id: String,
    },
    /// The page moved to the bin. `page.binned_at` is set; the page leaves
    /// the library and joins the bin.
    PageBinned {
        page: PageSummary,
    },
    /// The page came back from the bin with all its ink. `page.binned_at` is
    /// absent; the page leaves the bin and rejoins the library.
    PageRestored {
        page: PageSummary,
    },
    PageThumbnailUpdated {
        page_id: String,
        thumbnail: ThumbnailMetadata,
    },
    PageUpdated {
        page_id: String,
        updated_at: String,
    },
    /// The owner's drawing settings changed (#260, protocol 10): the whole
    /// settings as they now stand. Sent only to a library socket opened with
    /// `drawing_settings=true`, so a client that does not use the settings
    /// (the SPA) never receives them.
    DrawingSettingsChanged {
        settings: DrawingSettings,
    },
}

impl LibraryEvent {
    /// The serde `type` tag, as a `'static` metric label.
    ///
    /// An exhaustive `match`, deliberately with no wildcard: a new variant does
    /// not compile until it names its label, so it can never land in an `other`
    /// bucket. `tests/message_types.rs` holds every label to the tag serde
    /// actually writes.
    pub fn message_type(&self) -> &'static str {
        match self {
            Self::PageCreated { .. } => "page-created",
            Self::PageDeleted { .. } => "page-deleted",
            Self::PageBinned { .. } => "page-binned",
            Self::PageRestored { .. } => "page-restored",
            Self::PageThumbnailUpdated { .. } => "page-thumbnail-updated",
            Self::PageUpdated { .. } => "page-updated",
            Self::DrawingSettingsChanged { .. } => "drawing-settings-changed",
        }
    }
}

// ---- Canonical ink (stroke geometry) -------------------------------------
//
// Strokes are authored in **world/document coordinates** on the infinite
// canvas — zoom/pan never rewrite stored geometry. A stroke is drawn with a
// single pen (`solid_round`, dark green `#006400` by default) whose nib width is
// modulated by per-point stylus `pressure` (see `docs/PLAN.md` → Stroke tool).

/// Stored styles deliberately carry a discriminator and version so later
/// rendering models cannot reinterpret historical ink.
pub const SOLID_ROUND_TOOL: &str = "solid_round";
/// `solid_round` v2: pressure-modulated nib width (see [`StrokeStyle::rendered_width`]).
/// Points MAY carry a normalised `pressure` in `0.0..=1.0`. The `width`
/// parameter is the full-pressure (`p = 1.0`) diameter.
///
/// This is the **only** accepted style version. A `solid_round` v1 once meant a
/// constant-width nib on which pressure was forbidden; it was retired in
/// iteration 48 and stored v1 ink was migrated up to v2 in place. That upgrade
/// is lossless precisely because a v2 stroke whose points carry no `pressure`
/// renders at constant full `width` — identical to what v1 drew. The number `1`
/// is never reused: it stays permanently invalid so a `2` on the wire means
/// "pressure-modulated" in historical rows and new ones alike.
pub const SOLID_ROUND_PRESSURE_STYLE_VERSION: u32 = 2;
pub const DEFAULT_PEN_COLOR: &str = "#006400";
pub const DEFAULT_PEN_WIDTH: f64 = 4.0;
pub const MIN_PEN_WIDTH: f64 = 1.0;
pub const MAX_PEN_WIDTH: f64 = 32.0;

/// Rendered nib diameter at zero pressure, in world logical pixels — an
/// **absolute** floor, not a fraction of the preset. The shared, cross-platform
/// pressure→width curve interpolates linearly from this floor up to the preset
/// width, so a heavy pen still tapers to a thin line at light pressure:
///
/// `width(p) = min_floor + (preset_width − min_floor) × p`,
/// where `min_floor = min(MIN_PRESSURE_WIDTH, preset_width)`.
///
/// This constant is the single source of truth for the curve; Android mirrors
/// the same value in Kotlin. It is part of the style's defined semantics, not a
/// stored parameter.
pub const MIN_PRESSURE_WIDTH: f64 = 1.5;

#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct SolidRoundParameters {
    pub color: String,
    pub width: f64,
    pub cap_style: String,
    pub join_style: String,
}

#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct StrokeStyle {
    pub tool_kind: String,
    pub style_version: u32,
    pub parameters: SolidRoundParameters,
}

impl StrokeStyle {
    /// Pressure-modulated pen in the default colour and width; the `width` is
    /// the full-pressure (`p = 1.0`) diameter.
    pub fn default_solid_round_pressure() -> Self {
        Self {
            tool_kind: SOLID_ROUND_TOOL.to_string(),
            style_version: SOLID_ROUND_PRESSURE_STYLE_VERSION,
            parameters: SolidRoundParameters {
                color: DEFAULT_PEN_COLOR.to_string(),
                width: DEFAULT_PEN_WIDTH,
                cap_style: "round".to_string(),
                join_style: "round".to_string(),
            },
        }
    }

    /// Rendered nib diameter (world-space logical pixels) for a point carrying
    /// the given optional pressure. This is the single, shared cross-platform
    /// curve — every renderer (thumbnails, SPA, Android) must derive per-point
    /// width from here so geometry matches.
    ///
    /// Linear interpolation from an absolute [`MIN_PRESSURE_WIDTH`] floor
    /// (capped at the preset for very thin pens) up to the preset `width`, with
    /// `p` clamped to `0.0..=1.0`. A point with no pressure renders at full
    /// `width` (`p = 1.0`), which is what migrated pressure-less ink relies on.
    pub fn rendered_width(&self, pressure: Option<f64>) -> f64 {
        let p = pressure.unwrap_or(1.0).clamp(0.0, 1.0);
        let preset = self.parameters.width;
        let floor = MIN_PRESSURE_WIDTH.min(preset);
        floor + (preset - floor) * p
    }

    pub fn validate(&self) -> Result<(), &'static str> {
        if self.tool_kind != SOLID_ROUND_TOOL
            || self.style_version != SOLID_ROUND_PRESSURE_STYLE_VERSION
        {
            return Err("unsupported style");
        }
        let parameters = &self.parameters;
        if parameters.cap_style != "round" || parameters.join_style != "round" {
            return Err("solid_round requires round cap and join");
        }
        let color = &parameters.color;
        if color.len() != 7
            || !color.starts_with('#')
            || !color[1..]
                .bytes()
                .all(|byte| byte.is_ascii_digit() || (b'A'..=b'F').contains(&byte))
        {
            return Err("color must be uppercase #RRGGBB");
        }
        let width = parameters.width;
        if !width.is_finite()
            || !(MIN_PEN_WIDTH..=MAX_PEN_WIDTH).contains(&width)
            || ((width * 2.0).round() - width * 2.0).abs() > f64::EPSILON
        {
            return Err("width must be 1.0..32.0 in 0.5 increments");
        }
        Ok(())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct StrokePoint {
    pub x: f64,
    pub y: f64,
    /// Milliseconds relative to the start of the stroke.
    pub t: i64,
    /// Normalised stylus pressure in `0.0..=1.0`. Optional: a point without
    /// pressure renders at full width (see [`StrokeStyle::rendered_width`]),
    /// which is how ink migrated up from the retired v1 style keeps its
    /// original constant-width appearance.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pressure: Option<f64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Stroke {
    /// Client-assigned immutable identity. Tombstones target this id.
    pub id: String,
    /// Immutable style snapshot captured at stylus-down.
    pub style: StrokeStyle,
    pub points: Vec<StrokePoint>,
}

impl Stroke {
    /// Validate the style and the per-point pressure invariants together:
    /// pressure is optional on every point, but when present must be a finite
    /// value in `0.0..=1.0`. Out-of-range pressure is rejected, never silently
    /// clamped — mirroring the width/colour posture in
    /// [`StrokeStyle::validate`].
    pub fn validate(&self) -> Result<(), &'static str> {
        self.style.validate()?;
        for point in &self.points {
            if let Some(pressure) = point.pressure
                && (!pressure.is_finite() || !(0.0..=1.0).contains(&pressure))
            {
                return Err("pressure must be finite in 0.0..=1.0");
            }
        }
        Ok(())
    }
}

/// A persisted, server-sequenced batch of coalesced strokes on a page.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct StrokeBatch {
    /// Per-page monotonic sequence assigned by the server on commit.
    pub seq: u64,
    /// Client-generated idempotency key; lets reconnect retries dedupe.
    pub client_batch_id: String,
    pub strokes: Vec<Stroke>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TombstoneBatch {
    pub revision: u64,
    pub client_mutation_id: String,
    pub stroke_ids: Vec<String>,
}

/// Full ordered replay of a page's ink (snapshot). Used as the golden
/// page-replay contract and as the server snapshot payload shape: one frame
/// carries every surviving stroke batch, every tombstone batch, and the head
/// `seq` the subscriber is now caught up to, so a dense page costs one frame
/// instead of one per batch (card #323).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct PageReplay {
    pub page_id: String,
    pub last_seq: u64,
    pub batches: Vec<StrokeBatch>,
    /// Every tombstone batch on the page, replayed even when `from_seq` skips
    /// the stroke batches they deleted from — a reconnecting client may still
    /// hold those strokes. `default` keeps the reader tolerant while the schema
    /// keeps this `required`, so the server must always emit it.
    #[serde(default)]
    pub tombstones: Vec<TombstoneBatch>,
}

// ---- Page channel (per-`page_id` WSS) ------------------------------------
//
// Bidirectional, one duplex connection per open page. The client subscribes
// for gap-fill/snapshot and commits coalesced stroke batches, tombstones and
// paper changes; the server fans out ordered deltas to every session on that
// page, the sender included. Any number of sessions may edit one page at once
// (no edit lease since v8, #630): see `docs/PLAN.md` → Wire protocol v1,
// Multi-device / concurrent edit, for the merge rules.

/// Client → server messages on the page channel.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "type", rename_all = "kebab-case")]
pub enum PageClientMessage {
    /// Sent right after connect: request gap-fill of batches with `seq > from_seq`
    /// (`from_seq = 0` ⇒ full snapshot).
    Subscribe { from_seq: u64 },
    /// Commit a coalesced stroke batch (idempotent by `client_batch_id`).
    CommitBatch {
        client_batch_id: String,
        strokes: Vec<Stroke>,
    },
    /// Permanently hide complete strokes by their stable ids.
    CommitTombstones {
        client_mutation_id: String,
        stroke_ids: Vec<String>,
    },
    /// Change the page's paper. Any session may; concurrent changes converge
    /// on the last arrival. `client_mutation_id` exists purely so an `Error`
    /// can be correlated back.
    SetPaper {
        client_mutation_id: String,
        paper: Paper,
    },
}

impl PageClientMessage {
    /// The serde `type` tag, as a `'static` metric label — see
    /// [`LibraryEvent::message_type`] for why the match has no wildcard.
    pub fn message_type(&self) -> &'static str {
        match self {
            Self::Subscribe { .. } => "subscribe",
            Self::CommitBatch { .. } => "commit-batch",
            Self::CommitTombstones { .. } => "commit-tombstones",
            Self::SetPaper { .. } => "set-paper",
        }
    }
}

/// The page-channel error code for a mutation on a page that has been
/// permanently deleted (#631). Its own code, distinct from `commit_failed`:
/// the store did not fail, the page is gone, nothing was stored, and the
/// client holds the only copy of the ink it sent. A client keeps the edit owed
/// and retries it like every other code (#651). Over REST the same state is
/// `410 Gone`.
pub const PAGE_DELETED_ERROR: &str = "page_deleted";

/// The page-channel error code for a mutation from a session whose
/// authenticated owner does not own the page (#159). Ownership is checked when
/// the socket opens and again, under the page's row lock, on every mutation —
/// so a replayed outbox can never write to a page that is not its owner's.
/// Nothing was stored. Like every error code on an open page channel, a client
/// keeps the edit owed and retries it (#651).
pub const FORBIDDEN_ERROR: &str = "forbidden";

/// Server → client messages on the page channel.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "type", rename_all = "kebab-case")]
pub enum PageServerMessage {
    /// First message after connect: session identity, persisted head `seq`,
    /// and the page's paper.
    Welcome {
        session_id: String,
        last_seq: u64,
        /// The page's current paper, so the page channel is self-sufficient
        /// after a reconnect. Defaulted on read, so pre-v5 welcome payloads
        /// still parse.
        #[serde(default)]
        paper: Paper,
    },
    /// A sequenced stroke batch, fanned out live to the page's other sessions
    /// on commit. Replay no longer uses this — see [`Self::PageReplay`].
    StrokeBatch(StrokeBatch),
    /// The whole `subscribe` replay in one frame: surviving batches, every
    /// tombstone batch, and the head `seq`. Subsumes the N x `stroke-batch` +
    /// M x `tombstone-batch` + `synced` sequence it replaced, so receiving it
    /// means the session is caught up to `last_seq`.
    PageReplay(PageReplay),
    TombstoneBatch(TombstoneBatch),
    /// End of gap-fill replay; this session is caught up to `last_seq`.
    Synced {
        last_seq: u64,
    },
    /// The page's paper is now `paper` as of `revision`. Broadcast on a real
    /// change; also sent directly as an ack when a `SetPaper` names the paper
    /// already in force, so a racing client still converges.
    PaperChanged {
        paper: Paper,
        revision: u64,
    },
    /// The page is in the bin (#631, protocol 9): sent right after `welcome`
    /// when a session opens a binned page, and broadcast to every open session
    /// when the page is binned. Commits are still accepted and kept — the page
    /// simply stays binned — so a client tells its user where the ink went.
    PageBinned {
        binned_at: String,
    },
    /// The page came back out of the bin; broadcast to every open session.
    PageRestored,
    /// Recoverable error envelope (e.g. rejected commit).
    ///
    /// `client_mutation_id` names the mutation that failed: the
    /// `client_batch_id` of a `commit-batch` (`commit_failed`,
    /// `invalid_stroke_style`) or the `client_mutation_id` of a tombstone or
    /// paper change. Every code is the same failure to a client (#651): it
    /// keeps the edit owed and retries it with backoff, whatever the code.
    /// A code that names one edit holds back only that edit; the page's other
    /// edits are still sent (#647). The codes differ only in what the server
    /// did: `commit_failed` means the store could not write (the batch was not
    /// persisted, and re-sending it is idempotent); `invalid_stroke_style`,
    /// [`PAGE_DELETED_ERROR`] (protocol 9, the page was permanently deleted) and
    /// [`FORBIDDEN_ERROR`] (the session's owner does not own the page) all mean
    /// nothing was stored. The client keeps the only copy of what it was
    /// sending, so it never discards it on any of them.
    Error {
        code: String,
        message: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        client_mutation_id: Option<String>,
    },
}

impl PageServerMessage {
    /// The serde `type` tag, as a `'static` metric label — see
    /// [`LibraryEvent::message_type`] for why the match has no wildcard.
    pub fn message_type(&self) -> &'static str {
        match self {
            Self::Welcome { .. } => "welcome",
            Self::StrokeBatch(_) => "stroke-batch",
            Self::PageReplay(_) => "page-replay",
            Self::TombstoneBatch(_) => "tombstone-batch",
            Self::Synced { .. } => "synced",
            Self::PaperChanged { .. } => "paper-changed",
            Self::PageBinned { .. } => "page-binned",
            Self::PageRestored => "page-restored",
            Self::Error { .. } => "error",
        }
    }
}
