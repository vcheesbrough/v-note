//! Axum handlers for the two WebSocket endpoints and the connection loops
//! behind them. Authentication and the socket lifecycle live here; what a
//! message *does* is `dispatch`, and where it is stored is `store`.

use std::time::Instant;

use axum::{
    Extension, Json,
    extract::{Path, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
};
use futures_util::stream::SplitSink;
use futures_util::{SinkExt, StreamExt};
use protocol::{LibraryEvent, PageClientMessage, PageServerMessage, RealtimeTicketResponse};
use serde::Deserialize;
use tokio::sync::broadcast;
use tracing::Instrument as _;
use yawc::close::CloseCode;
use yawc::frame::{Frame, OpCode};
use yawc::{HttpWebSocket, IncomingUpgrade, Options};

use super::dispatch::{PageContext, dispatch_page_client_message, send_page, send_page_frame};
use super::hub::{Fanout, Subscription, fanout_delivery_span, random_hex};
use super::store::{PageStore, PgPageStore};
use crate::AppState;
use crate::api::Mount;
use crate::auth::{Claims, extract_bearer, validate_jwt};

/// The sending half of an upgraded realtime socket, which is what `dispatch`
/// writes replies to.
type PageSender = SplitSink<HttpWebSocket, Frame>;

/// Largest inbound message accepted on either channel.
///
/// Set explicitly rather than inherited: `yawc` defaults to 1 MiB where
/// `axum`/`tungstenite` defaulted to 64 MiB, so leaving it unstated would
/// silently tighten an inbound limit by 64x as a side effect of #342. 1 MiB is
/// the right number on its own merits — the largest thing a client sends is a
/// `commit-batch`, p95 ~8 KB on dev, so this is ~100x headroom — and it caps
/// what a `permessage-deflate` peer can force us to inflate. It bounds reads
/// only; the server's own replay frames are megabytes and are not affected.
const MAX_INBOUND_MESSAGE_BYTES: usize = 1024 * 1024;

/// WebSocket options for a realtime upgrade, with `permessage-deflate` offered
/// only when `realtime.compression` is on (#342).
///
/// **Compression level 6 with context takeover** (`Options::with_balanced_compression`,
/// whose doc comment claiming "no context takeover" contradicts its own body —
/// it leaves both `*_no_context_takeover` flags false). Both halves of that are
/// deliberate:
///
/// - **Context takeover is kept on** because the continuous win here is live
///   `stroke-batch` fan-out, where consecutive frames are near-identical JSON
///   from the same page and a carried-over dictionary is most of the benefit.
///   It costs a per-connection zlib window, which is the number #342 requires
///   be measured before this flag goes on in a deployed environment. Turning it
///   off would save little in `yawc` anyway: `no_context_takeover` *resets* the
///   compressor between messages rather than freeing it.
/// - **Level 6, not 9**, because #323 bought a 13% replay latency win that
///   compression trades CPU against, and level 9 on a multi-megabyte replay
///   frame is where that gets given back. Level 6 is the starting point the
///   dev measurement is taken from, not a tuned result.
///
/// When the flag is off, no extension is offered, so every client is served
/// exactly the pre-#342 wire.
fn realtime_ws_options(state: &AppState) -> Options {
    let options = Options::default().with_max_payload_read(MAX_INBOUND_MESSAGE_BYTES);
    if state.realtime_compression {
        options.with_balanced_compression()
    } else {
        options
    }
}

/// Completes an upgrade: turns `yawc`'s handshake response into an axum one and
/// spawns `handler` on the upgraded socket.
///
/// `upgrade_span` is the upgrade request's span. `yawc` hands back a future we
/// spawn ourselves rather than `axum`'s `on_upgrade` callback, so — exactly as
/// before — the connection is instrumented back into the request's span, which
/// keeps it in the same trace as the upgrade (and so under Traefik's edge span).
fn spawn_upgraded<F, Fut>(
    upgrade: IncomingUpgrade,
    options: Options,
    channel: &'static str,
    handler: F,
) -> Response
where
    F: FnOnce(HttpWebSocket) -> Fut + Send + 'static,
    Fut: Future<Output = ()> + Send,
{
    let (response, upgraded) = match upgrade.upgrade(options) {
        Ok(pair) => pair,
        Err(error) => {
            // `warn`, not `error`: the handshake is the client's to get right
            // and this is the 400 that says it did not. Nothing here failed.
            tracing::warn!(error = %error, channel, "websocket upgrade failed");
            crate::observability::metrics().record_realtime_event(channel, "upgrade_error");
            return (StatusCode::BAD_REQUEST, "websocket upgrade failed").into_response();
        }
    };

    // Whether `permessage-deflate` was actually agreed, read off the handshake
    // response we are about to send rather than inferred from our own config:
    // agreement needs the client to have offered it too, so the flag being on
    // is necessary and not sufficient. This is the only server-side signal that
    // #342 is live on a connection, and it is what the e2e test asserts.
    //
    // Counted **here, at the handshake** — not after `upgraded.await` with the
    // other connection events. That makes these two the only values in this
    // counter that are not connection-lifecycle events, which is a deliberate
    // trade rather than an oversight: what the rollout needs to know is what
    // share of *upgrades* agreed the extension, and an upgrade that negotiates
    // and then fails to come up is still evidence the negotiation works. Such a
    // connection is counted both here and as `upgrade_error` below, so the two
    // do not sum to the connection count when upgrades are failing.
    let negotiated = response
        .headers()
        .contains_key(axum::http::header::SEC_WEBSOCKET_EXTENSIONS);
    crate::observability::metrics().record_realtime_event(
        channel,
        if negotiated {
            "compressed"
        } else {
            "uncompressed"
        },
    );
    tracing::Span::current().record("permessage_deflate", negotiated);

    let upgrade_span = tracing::Span::current();
    tokio::spawn(
        async move {
            match upgraded.await {
                Ok(socket) => handler(socket).await,
                // The 101 has already been written, so there is no status left
                // to return: the handshake completed and the connection then
                // failed to come up. Counted so it is not invisible.
                Err(error) => {
                    tracing::warn!(error = %error, channel, "websocket never came up");
                    crate::observability::metrics().record_realtime_event(channel, "upgrade_error");
                }
            }
        }
        .instrument(upgrade_span),
    );

    response.map(axum::body::Body::new)
}

/// Classifies the end of an inbound stream into the same `closed` / `recv_error`
/// split the pre-#342 socket reported, which `yawc`'s `Stream` impl would
/// otherwise collapse.
///
/// `yawc` maps a read error to `Poll::Ready(None)` (`impl Stream for WebSocket`),
/// so after `split()` an error is indistinguishable from the stream ending. The
/// distinction survives because it does not need the `Result`: a peer closing
/// cleanly sends a `Close` frame, which `yawc` passes through to the reader
/// before the stream ends. So a `Close` frame is `closed`, and the stream ending
/// without one is abnormal — a protocol error, or a peer that dropped the
/// connection without the closing handshake.
///
/// This is if anything closer to the truth than what it replaces: `axum`
/// previously reported a dropped connection as `Some(Err(_))` → `recv_error`,
/// but bare stream exhaustion as `closed`.
fn record_stream_end(channel: &'static str) {
    crate::observability::metrics().record_realtime_event(channel, "recv_error");
}

#[utoipa::path(
    post,
    path = "/realtime-ticket",
    tag = "realtime",
    summary = "Issue a realtime ticket",
    description = "A short-lived, one-use ticket that authenticates one WebSocket upgrade as the caller, for clients that cannot send a bearer token on the upgrade itself.",
    responses((status = 200, description = "The ticket.", body = RealtimeTicketResponse))
)]
pub async fn realtime_ticket(
    State(state): State<AppState>,
    Extension(claims): Extension<Claims>,
) -> Json<RealtimeTicketResponse> {
    // The span context of *this* request, which sits inside the client's trace
    // when the client sent a `traceparent`. Stored with the ticket so the
    // connection that redeems it can be parented there — see `Ticket::origin`.
    Json(
        state
            .realtime
            .issue_ticket(claims.sub, crate::observability::current_span_context()),
    )
}

#[derive(Debug, Deserialize)]
pub struct RealtimeQuery {
    ticket: Option<String>,
}

/// The library upgrade's query: the ticket, and what the socket asks to be
/// sent beyond the page events every library socket gets.
#[derive(Debug, Deserialize)]
pub struct LibraryQuery {
    ticket: Option<String>,
    /// `true` subscribes the socket to `drawing-settings-changed` (#260).
    /// Absent or `false`, the owner's settings are never sent on it: the SPA
    /// has no use for them and does not ask.
    #[serde(default)]
    drawing_settings: bool,
}

#[utoipa::path(
    get,
    path = "/realtime",
    tag = "realtime",
    summary = "Open the library channel",
    description = "A WebSocket upgrade, documented here only as the HTTP request that opens it. The frames it carries are the `library-event` JSON Schema's, not part of this document.",
    params(
        ("ticket" = Option<String>, Query, description = "A one-use ticket from `POST /realtime-ticket`: how a browser, which cannot set a header on a WebSocket, authenticates. Without it the request must carry a bearer token."),
        ("drawing_settings" = Option<bool>, Query, description = "`true` to also be sent `drawing-settings-changed` when the caller's drawing settings change. Absent or `false`, the settings are never sent on this socket."),
    ),
    responses(
        (status = 101, description = "Switching protocols: the library channel is open."),
        (status = 400, description = "Not a well-formed WebSocket upgrade, or a `drawing_settings` that is not `true` or `false`."),
        (status = 401, description = "No ticket or bearer token, or one that is spent, expired or invalid."),
        (status = 403, description = "The bearer token lacks the required scope."),
    ),
    security(("bearer" = []), ("realtime_ticket" = []))
)]
#[tracing::instrument(skip_all, fields(permessage_deflate))]
pub async fn realtime_socket(
    State(state): State<AppState>,
    Extension(mount): Extension<Mount>,
    headers: HeaderMap,
    Query(query): Query<LibraryQuery>,
    ws: IncomingUpgrade,
) -> Response {
    // Unchanged by #342: `IncomingUpgrade` is an extractor, so authentication
    // still runs here, before anything is upgraded. A rejected request never
    // reaches `spawn_upgraded` and so never switches protocols.
    let RealtimeCaller { owner_id, origin } =
        match authenticate_realtime(&state, &headers, query.ticket.as_deref()).await {
            Ok(caller) => caller,
            Err(status) => {
                crate::observability::metrics().record_auth_failure("realtime_auth");
                tracing::warn!(
                    status = status.as_u16(),
                    "realtime upgrade rejected: authentication failed"
                );
                return (status, "realtime authentication failed").into_response();
            }
        };

    // Subscribed before the upgrade is answered, not once the socket task
    // runs: a client may load the page list as soon as its socket is open, and
    // an event published between that list and a later subscription would be
    // lost (#631 — a restore made while the library reconnected never showed).
    let receiver = state.realtime.subscribe_library(&owner_id);
    let options = realtime_ws_options(&state);
    spawn_upgraded(ws, options, "library", move |socket| {
        let span = tracing::info_span!("handle_library_socket");
        crate::observability::set_remote_parent(&span, &origin);
        let subscriber = LibrarySubscriber {
            owner_id,
            mount,
            drawing_settings: query.drawing_settings,
        };
        handle_library_socket(subscriber, receiver, socket).instrument(span)
    })
}

/// Who is on the other end of a realtime upgrade, and the trace to put the
/// connection in.
struct RealtimeCaller {
    owner_id: String,
    /// Valid only for a ticket that was requested inside a trace. Invalid for a
    /// bearer caller, which needs nothing carried for it: it can send
    /// `traceparent` on the upgrade itself, so the connection is already in its
    /// trace by way of the request span.
    origin: opentelemetry::trace::SpanContext,
}

async fn authenticate_realtime(
    state: &AppState,
    headers: &HeaderMap,
    ticket: Option<&str>,
) -> Result<RealtimeCaller, StatusCode> {
    if let Some(ticket) = ticket {
        return state
            .realtime
            .consume_ticket(ticket)
            .map(|redeemed| RealtimeCaller {
                owner_id: redeemed.owner_id,
                origin: redeemed.origin,
            })
            .ok_or(StatusCode::UNAUTHORIZED);
    }

    let token = extract_bearer(headers).ok_or(StatusCode::UNAUTHORIZED)?;
    validate_jwt(&token, &state.auth, &state.jwks_cache)
        .await
        .map(|claims| RealtimeCaller {
            owner_id: claims.sub,
            origin: opentelemetry::trace::SpanContext::empty_context(),
        })
        .map_err(|error| match error {
            crate::auth::TokenValidationError::MissingScope => StatusCode::FORBIDDEN,
            crate::auth::TokenValidationError::Invalid(_) => StatusCode::UNAUTHORIZED,
        })
}

/// Its span is built by the caller, not by `#[tracing::instrument]`, because the
/// parent has to be chosen before the span is entered — see `realtime_socket`.
async fn handle_library_socket(
    subscriber: LibrarySubscriber,
    mut receiver: Subscription<LibraryEvent>,
    socket: HttpWebSocket,
) {
    let owner_id = subscriber.owner_id.as_str();
    let _connection_guard = crate::observability::metrics().realtime_connection_guard();
    crate::observability::metrics().record_realtime_event("library", "connected");
    tracing::info!(owner_id = %owner_id, "library socket connected");
    let (mut sender, mut inbound) = socket.split();

    let reason = loop {
        tokio::select! {
            event = receiver.recv() => {
                if let Err(reason) = forward_library_fanout(event, &subscriber, &mut sender).await {
                    break reason;
                }
            }
            message = inbound.next() => {
                match message {
                    Some(frame) if frame.opcode() == OpCode::Close => {
                        crate::observability::metrics().record_realtime_event("library", "closed");
                        break "client closed";
                    }
                    // The library channel is server→client only; anything else
                    // the peer sends (including its `ping`/`pong`, which `yawc`
                    // answers itself) is ignored.
                    Some(_) => {}
                    None => {
                        record_stream_end("library");
                        break "stream ended without a close frame";
                    }
                }
            }
        }
    };
    tracing::info!(owner_id = %owner_id, reason, "library socket closed");
}

/// One library socket, as the fan-out sees it: whose it is, which version's
/// routes it was opened on, and what it asked for.
struct LibrarySubscriber {
    owner_id: String,
    mount: Mount,
    /// Whether it subscribed to `drawing-settings-changed` (#260).
    drawing_settings: bool,
}

impl LibrarySubscriber {
    /// Whether `event` is one this socket is sent. Every socket gets the page
    /// events; the owner's drawing settings go only to those that asked.
    fn receives(&self, event: &LibraryEvent) -> bool {
        match event {
            LibraryEvent::DrawingSettingsChanged { .. } => self.drawing_settings,
            LibraryEvent::PageCreated { .. }
            | LibraryEvent::PageDeleted { .. }
            | LibraryEvent::PageBinned { .. }
            | LibraryEvent::PageRestored { .. }
            | LibraryEvent::PageThumbnailUpdated { .. }
            | LibraryEvent::PageUpdated { .. } => true,
        }
    }
}

/// Sends one library-channel event to this socket, or decides the connection
/// is over (`Err` is the reason). A lagged subscriber is closed exactly like a
/// lagged page subscriber (#279) — see [`forward_page_fanout`] — and recovers
/// the same way: the client reconnects and refetches the list.
async fn forward_library_fanout<S>(
    event: Result<Fanout<LibraryEvent>, broadcast::error::RecvError>,
    subscriber: &LibrarySubscriber,
    sender: &mut S,
) -> Result<(), &'static str>
where
    S: futures_util::Sink<Frame> + Unpin,
{
    let Fanout {
        message: event,
        origin,
    } = match event {
        Ok(fanout) => fanout,
        Err(broadcast::error::RecvError::Lagged(skipped)) => {
            crate::observability::metrics().record_realtime_event("library", "lagged");
            tracing::warn!(
                owner_id = subscriber.owner_id,
                skipped,
                "library subscriber lagged; closing so the client reconnects"
            );
            let _ = sender
                .send(Frame::close(LAGGED_CLOSE_CODE, LAGGED_CLOSE_REASON))
                .await;
            return Err("lagged: the subscriber fell behind the library channel");
        }
        Err(broadcast::error::RecvError::Closed) => return Err("library channel closed"),
    };
    if !subscriber.receives(&event) {
        return Ok(());
    }
    // One published event reaches sockets of every version; each sends it
    // addressed to its own routes.
    let event = subscriber.mount.library_event(event);
    let message_type = event.message_type();
    let Ok(payload) = serde_json::to_string(&event) else {
        return Ok(());
    };
    let bytes = payload.len();
    let delivery = fanout_delivery_span("library", message_type, &origin);
    delivery.record("bytes", bytes);
    if sender
        .send(Frame::text(payload))
        .instrument(delivery)
        .await
        .is_err()
    {
        crate::observability::metrics().record_realtime_event("library", "send_error");
        return Err("send failed");
    }
    crate::observability::metrics().observe_realtime_message_bytes("library", message_type, bytes);
    Ok(())
}

// ---- Page channel (per-`page_id` ink WSS) --------------------------------

/// Per-page ink socket. Authenticates like the library socket (Bearer for
/// Android, realtime ticket for SPA), then enforces owner-only access to the
/// page before upgrading. Bidirectional: gap-fill/snapshot, plus coalesced
/// stroke-batch, tombstone and paper commits from any session, fanned out to
/// every session on the page (#630: there is no edit lease).
#[utoipa::path(
    get,
    path = "/pages/{page_id}/realtime",
    tag = "realtime",
    summary = "Open a page's ink channel",
    description = "A WebSocket upgrade, documented here only as the HTTP request that opens it. The frames it carries are the `page-client-message` and `page-server-message` JSON Schemas', not part of this document.",
    params(
        ("page_id" = String, Path, description = "The page's id: `page_` and 32 lowercase hex digits."),
        ("ticket" = Option<String>, Query, description = "A one-use ticket from `POST /realtime-ticket`: how a browser, which cannot set a header on a WebSocket, authenticates. Without it the request must carry a bearer token."),
    ),
    responses(
        (status = 101, description = "Switching protocols: the page channel is open."),
        (status = 400, description = "Not a well-formed WebSocket upgrade."),
        (status = 401, description = "No ticket or bearer token, or one that is spent, expired or invalid."),
        (status = 403, description = "The bearer token lacks the required scope, or there is no such page for this caller: it does not exist or belongs to someone else."),
        (status = 410, description = "The page was permanently deleted."),
        (status = 500, description = "The ownership check failed."),
    ),
    security(("bearer" = []), ("realtime_ticket" = []))
)]
#[tracing::instrument(skip_all, fields(page_id = %page_id, permessage_deflate))]
pub async fn page_socket(
    State(state): State<AppState>,
    Path(page_id): Path<String>,
    headers: HeaderMap,
    Query(query): Query<RealtimeQuery>,
    ws: IncomingUpgrade,
) -> Response {
    // Both gates below still run before any upgrade — see `realtime_socket`.
    let RealtimeCaller { owner_id, origin } =
        match authenticate_realtime(&state, &headers, query.ticket.as_deref()).await {
            Ok(caller) => caller,
            Err(status) => {
                crate::observability::metrics().record_auth_failure("realtime_auth");
                tracing::warn!(
                    status = status.as_u16(),
                    "realtime upgrade rejected: authentication failed"
                );
                return (status, "realtime authentication failed").into_response();
            }
        };

    let store = PgPageStore::new(state.db.clone());

    match store.page_belongs_to_owner(&page_id, &owner_id).await {
        Ok(true) => {}
        Ok(false) => {
            // Permanently deleted (#631) is its own answer: the client holds
            // the only copy of anything it meant to send here, and must not
            // read it as the not-found-or-not-yours 403.
            match store.page_was_purged(&page_id, &owner_id).await {
                Ok(true) => {
                    tracing::warn!(
                        page_id = %page_id,
                        "page socket rejected: the page was permanently deleted"
                    );
                    return (StatusCode::GONE, "page permanently deleted").into_response();
                }
                Ok(false) => {}
                Err(error) => {
                    tracing::error!(error = %error, "page purge check failed");
                    return (StatusCode::INTERNAL_SERVER_ERROR, "ownership check failed")
                        .into_response();
                }
            }
            tracing::warn!(
                page_id = %page_id,
                "page socket rejected: page not found or not owned by the caller"
            );
            return (StatusCode::FORBIDDEN, "page not found").into_response();
        }
        Err(error) => {
            tracing::error!(error = %error, "page ownership check failed");
            return (StatusCode::INTERNAL_SERVER_ERROR, "ownership check failed").into_response();
        }
    }

    let options = realtime_ws_options(&state);
    spawn_upgraded(ws, options, "page", move |socket| {
        // Same name and fields `#[tracing::instrument]` produced, so nothing
        // that queries for this span changes — only where it hangs. With a valid
        // `origin` that is the trace the SPA opened the page in; without one it
        // stays under the upgrade request, exactly as before #354.
        let span = tracing::info_span!(
            "handle_page_socket",
            page_id = %page_id,
            session_id = tracing::field::Empty,
        );
        crate::observability::set_remote_parent(&span, &origin);
        handle_page_socket(state, store, page_id, owner_id, socket).instrument(span)
    })
}

/// Span built by the caller — see `page_socket`.
async fn handle_page_socket(
    state: AppState,
    store: PgPageStore,
    page_id: String,
    owner_id: String,
    socket: HttpWebSocket,
) {
    let _connection_guard = crate::observability::metrics().realtime_connection_guard();
    crate::observability::metrics().record_realtime_event("page", "connected");
    let session_id = format!("session_{}", random_hex(16));
    tracing::Span::current().record("session_id", session_id.as_str());
    // Repeated from the connection span: the OTLP log bridge carries an
    // event's own fields only.
    tracing::info!(page_id = %page_id, session_id = %session_id, "page socket connected");
    let mut receiver = state.realtime.subscribe_page(&page_id);
    let (mut sender, mut inbound) = socket.split();

    if let Err(reason) = send_welcome(&store, &page_id, &session_id, &mut sender).await {
        tracing::info!(page_id = %page_id, session_id = %session_id, reason, "page socket closed");
        return;
    }

    let reason = loop {
        tokio::select! {
            event = receiver.recv() => {
                if let Err(reason) = forward_page_fanout(event, &mut sender, &page_id, &session_id).await {
                    break reason;
                }
            }
            inbound_message = inbound.next() => {
                match inbound_message {
                    Some(frame) if frame.opcode() == OpCode::Text => {
                        // `yawc` has already inflated the payload if the peer
                        // compressed it, so the dispatch path below sees the
                        // same JSON either way. A text frame whose payload is
                        // not UTF-8 is a protocol violation, not a message.
                        let Ok(text) = std::str::from_utf8(frame.payload()) else {
                            crate::observability::metrics().record_realtime_event("page", "recv_error");
                            break "text frame was not UTF-8";
                        };
                        if !handle_page_client_message(
                            &state, &store, &page_id, &session_id, &owner_id, &mut sender, text,
                        )
                        .await
                        {
                            break "send failed";
                        }
                    }
                    Some(frame) if frame.opcode() == OpCode::Close => {
                        crate::observability::metrics().record_realtime_event("page", "closed");
                        break "client closed";
                    }
                    Some(_) => {}
                    None => {
                        record_stream_end("page");
                        break "stream ended without a close frame";
                    }
                }
            }
        }
    };
    tracing::info!(page_id = %page_id, session_id = %session_id, reason, "page socket closed");
}

/// Close code sent to a subscriber that fell behind its broadcast channel:
/// RFC 6455 **1013 Try Again Later** — the server is telling the client to come
/// back, not that anything it did was wrong.
///
/// Not a protocol change (#279): a server-initiated close was always possible
/// (a restart, a deploy, a proxy timeout), every client already treats any
/// close as "reconnect", and none of them branches on the code. The code and the
/// `lagged` reason are there for whoever reads a client log or a packet capture.
const LAGGED_CLOSE_CODE: CloseCode = CloseCode::Again;
const LAGGED_CLOSE_REASON: &str = "lagged";

/// Sends one page-channel fan-out message to this socket, or decides the
/// connection is over. `Err` carries the reason the socket closes.
///
/// **A lagged subscriber is closed, not skipped past (#279).** `Lagged` means
/// the broadcast channel overwrote messages this socket never sent — ink, a
/// tombstone, a paper change — and nothing re-delivers them on an open socket:
/// `subscribe` replays only when asked, and paper is only read into `welcome`.
/// Closing hands recovery to the path every client already has and every test
/// already covers: reconnect, fresh `welcome` (current paper and head `seq`),
/// then `subscribe` from the client's cursor. That cursor is sound, because a
/// lag is detected at the first missing message, so everything this socket did
/// deliver is an unbroken prefix of the channel.
///
/// The close is sent as a frame rather than by dropping the connection so a
/// client sees a clean close with [`LAGGED_CLOSE_CODE`] instead of an abnormal
/// 1006. Note what this does *not* bound: lag is only noticed at the next
/// `recv`, after the send in progress completes, and fan-out sends have no
/// timeout — a peer that stops reading entirely holds this task in `send`
/// until TCP itself gives up on the connection (pre-existing, not #279's).
async fn forward_page_fanout<S>(
    event: Result<Fanout<PageServerMessage>, broadcast::error::RecvError>,
    sender: &mut S,
    page_id: &str,
    session_id: &str,
) -> Result<(), &'static str>
where
    S: futures_util::Sink<Frame> + Unpin,
{
    match event {
        Ok(Fanout { message, origin }) => {
            let delivery = fanout_delivery_span("page", message.message_type(), &origin);
            delivery.record("session_id", session_id);
            match send_page_frame(sender, message)
                .instrument(delivery.clone())
                .await
            {
                Some(bytes) => {
                    delivery.record("bytes", bytes);
                    Ok(())
                }
                None => {
                    crate::observability::metrics().record_realtime_event("page", "send_error");
                    Err("send failed")
                }
            }
        }
        Err(broadcast::error::RecvError::Lagged(skipped)) => {
            crate::observability::metrics().record_realtime_event("page", "lagged");
            // The counter says how often; this names the session and how far
            // behind it was, which is what sizing the channel would need.
            tracing::warn!(
                page_id,
                session_id,
                skipped,
                "page subscriber lagged; closing so the client resubscribes"
            );
            // Best effort: a failed send means the peer is gone already.
            let _ = sender
                .send(Frame::close(LAGGED_CLOSE_CODE, LAGGED_CLOSE_REASON))
                .await;
            Err("lagged: the subscriber fell behind the page channel")
        }
        Err(broadcast::error::RecvError::Closed) => Err("page channel closed"),
    }
}

/// The first frame of a page connection: the session, the head `seq` and the
/// paper. `Err` is the reason the connection closes instead.
async fn send_welcome(
    store: &PgPageStore,
    page_id: &str,
    session_id: &str,
    sender: &mut PageSender,
) -> Result<(), &'static str> {
    let last_seq = store.max_seq(page_id).await.unwrap_or(0);
    // Carrying paper here makes the page channel self-sufficient: a reconnecting
    // client gets the authoritative value without a second REST round trip, which
    // is also what self-corrects a stale `PageSummary.paper` in an open library.
    //
    // A read failure closes the connection rather than degrading to `none`.
    // Unlike `last_seq` above — where a wrong value is repaired by the next
    // gap-fill — nothing downstream re-reads paper: `Subscribe` replays only ink
    // and tombstones, so a synthesized blank would render as a blank page for as
    // long as the socket stayed open. Failing loudly is recoverable; rendering
    // the wrong page silently is not.
    let paper = match store.current_paper(page_id).await {
        Ok(paper) => paper,
        Err(error) => {
            tracing::error!(error = %error, %page_id, "could not read page paper");
            crate::observability::metrics().record_realtime_event("page", "paper_read_error");
            send_page(
                sender,
                PageServerMessage::Error {
                    code: "welcome_failed".to_string(),
                    message: "could not load the page".to_string(),
                    client_mutation_id: None,
                },
            )
            .await;
            return Err("page paper could not be read");
        }
    };
    let welcome = PageServerMessage::Welcome {
        session_id: session_id.to_string(),
        last_seq,
        paper,
    };
    if !send_page(sender, welcome).await {
        crate::observability::metrics().record_realtime_event("page", "send_error");
        return Err("welcome send failed");
    }
    // A binned page (#631) opens like any other — its ink is kept and commits
    // are accepted — but the session is told at once, so a device that opens
    // or reconnects to it can say where its ink is going. Best effort: the
    // bin state is a notice, not data, so a failed read leaves it unsaid
    // rather than closing a page that is otherwise fine.
    match store.binned_at(page_id).await {
        Ok(Some(binned_at)) => {
            if !send_page(sender, PageServerMessage::PageBinned { binned_at }).await {
                crate::observability::metrics().record_realtime_event("page", "send_error");
                return Err("page-binned send failed");
            }
        }
        Ok(None) => {}
        Err(error) => {
            tracing::warn!(error = %error, %page_id, "could not read the page's bin state");
        }
    }
    Ok(())
}

/// Parses, dispatches and times one inbound page-channel message. Returns false
/// when the socket should close (send failure).
///
/// Each message is its own trace root, *linked* to the connection span rather
/// than nested in it: a page socket stays open for hours, and a trace rooted at
/// the connection would not be complete — or usefully searchable by duration —
/// in Tempo until the socket closed.
#[tracing::instrument(
    skip_all,
    parent = None,
    follows_from = [tracing::Span::current().id()],
    fields(page_id = %page_id, session_id = %session_id, message_type),
)]
async fn handle_page_client_message(
    state: &AppState,
    store: &PgPageStore,
    page_id: &str,
    session_id: &str,
    owner_id: &str,
    sender: &mut PageSender,
    text: &str,
) -> bool {
    let received = Instant::now();
    let message: PageClientMessage = match serde_json::from_str(text) {
        Ok(message) => message,
        Err(error) => {
            // The category and position only: serde's message can quote the
            // offending value, and the payload may be ink.
            tracing::warn!(
                page_id,
                session_id,
                category = ?error.classify(),
                column = error.column(),
                "page-channel message rejected: could not parse"
            );
            return send_page(
                sender,
                PageServerMessage::Error {
                    code: "bad_message".to_string(),
                    message: "could not parse client message".to_string(),
                    client_mutation_id: None,
                },
            )
            .await;
        }
    };
    let message_type = message.message_type();
    tracing::Span::current().record("message_type", message_type);

    let ctx = PageContext {
        state,
        store,
        page_id,
        session_id,
        owner_id,
    };
    let keep_open = dispatch_page_client_message(&ctx, sender, message, received).await;
    // Server-side handling only — parse to the last frame this handler sends.
    // Not end-to-end freshness, which needs client timestamps (#154).
    crate::observability::metrics()
        .observe_realtime_message_handling(message_type, received.elapsed().as_secs_f64());
    keep_open
}

#[cfg(test)]
mod tests {
    //! The upgrade options this server chooses (#342). Negotiation itself is
    //! `yawc`'s to get right — and is covered end to end against a real browser
    //! by the `permessage-deflate` e2e test — so what is worth pinning here is
    //! the part Sovereign Notes decides: whether the extension is offered at all, and
    //! the two settings that were chosen rather than inherited.

    use super::*;

    /// The flag off must offer **no** extension, so a rollback is a true
    /// rollback: with nothing negotiated, every client is served the exact
    /// pre-#342 wire rather than a differently-tuned compressed one.
    #[tokio::test]
    async fn compression_off_offers_no_extension() {
        let state = AppState {
            realtime_compression: false,
            ..AppState::for_tests()
        };

        assert!(
            realtime_ws_options(&state).compression.is_none(),
            "the rollback path must not offer permessage-deflate"
        );
    }

    /// The flag on offers compression at the level and context-takeover setting
    /// `realtime_ws_options` documents. Both are deliberate choices #342 has to
    /// justify with measurements, so a silent change to either should fail here.
    #[tokio::test]
    async fn compression_on_offers_level_six_with_context_takeover() {
        let state = AppState {
            realtime_compression: true,
            ..AppState::for_tests()
        };

        let deflate = realtime_ws_options(&state)
            .compression
            .expect("compression should be offered");

        assert_eq!(
            deflate.level.level(),
            6,
            "level 6 is the documented trade against #323's replay-latency win"
        );
        // Context takeover on: the live `stroke-batch` fan-out win depends on
        // carrying the dictionary between messages. `yawc`'s own doc comment on
        // `balanced()` claims the opposite of what its body does, so this is
        // asserted against behaviour rather than trusted from the docs.
        assert!(
            !deflate.server_no_context_takeover,
            "server-side context takeover should stay on"
        );
        assert!(
            !deflate.client_no_context_takeover,
            "the server should not force clients to drop their context"
        );
    }

    // ---- Library subscription ordering (#631, #636) ------------------------

    /// The library socket is subscribed by the time its upgrade is answered
    /// (#631): a client may fetch its page list the moment the socket opens, so
    /// an event published after that 101 must already have a receiver.
    ///
    /// The receiver count is read in a response middleware — after
    /// `realtime_socket` has returned the 101, but before hyper has written it
    /// and so before the upgrade can complete and the spawned socket task run.
    /// That makes the check deterministic both ways:
    /// - **Passes as the code is:** `realtime_socket` subscribes before it
    ///   answers, and the receiver waits in the spawned task, so the count is 1.
    /// - **Fails with `subscribe_library` moved back into
    ///   `handle_library_socket`:** that task cannot start until the upgrade
    ///   completes, which is after this middleware returns, so the count is
    ///   always 0 — there is no scheduling for the old ordering to win.
    ///
    /// The REST-driven `a_library_socket_hears_an_event_published_the_moment_it_opens`
    /// in `tests/page_bin.rs` cannot tell the two apart: its publish awaits a
    /// Postgres `UPDATE` first, by which time either ordering has subscribed.
    #[tokio::test]
    async fn the_library_socket_is_subscribed_before_its_upgrade_is_answered() {
        use std::sync::{Arc, Mutex};

        let state = AppState::for_tests();
        let hub = Arc::clone(&state.realtime);
        let at_answer: Arc<Mutex<Option<usize>>> = Arc::default();
        let app = axum::Router::new()
            .route("/api/v10/realtime", axum::routing::get(realtime_socket))
            .layer(Extension(crate::api::v10::MOUNT))
            .with_state(state)
            .layer(axum::middleware::map_response({
                let hub = Arc::clone(&hub);
                let at_answer = Arc::clone(&at_answer);
                move |response: Response| {
                    // No `.await` between the handler returning and this read.
                    let receivers = hub.library_receiver_count("owner_1");
                    *at_answer.lock().expect("slot mutex") = Some(receivers);
                    async move { response }
                }
            }));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
            .await
            .expect("binds");
        let address = listener.local_addr().expect("has an address");
        tokio::spawn(async move { axum::serve(listener, app).await });

        // A ticket rather than a bearer token: it authenticates without JWKS.
        let ticket = hub
            .issue_ticket(
                "owner_1".to_string(),
                opentelemetry::trace::SpanContext::empty_context(),
            )
            .ticket;
        let stream = tokio::net::TcpStream::connect(address)
            .await
            .expect("connects");
        let socket = yawc::WebSocket::handshake(
            format!("ws://{address}/api/v10/realtime?ticket={ticket}")
                .parse()
                .expect("url"),
            stream,
            Options::default(),
        )
        .await
        .expect("upgrades");

        assert_eq!(
            *at_answer.lock().expect("slot mutex"),
            Some(1),
            "the library socket must be subscribed before its 101 is sent"
        );
        drop(socket);
    }

    // ---- Lagged subscribers (#279) ----------------------------------------

    use crate::realtime::hub::{LIBRARY_CHANNEL_CAPACITY, PAGE_CHANNEL_CAPACITY, RealtimeHub};

    fn synced(n: usize) -> PageServerMessage {
        PageServerMessage::Synced { last_seq: n as u64 }
    }

    /// A subscriber that falls past the channel's capacity is closed with a
    /// clean 1013 and counted, rather than left open with a hole in what it
    /// was sent. The reconnect that follows is the clients' to make; this is
    /// the server's half of the policy.
    #[tokio::test]
    async fn a_lagged_page_subscriber_is_closed_with_try_again_later_and_counted() {
        let hub = RealtimeHub::default();
        let mut receiver = hub.subscribe_page("page_1");
        for n in 0..PAGE_CHANNEL_CAPACITY + 3 {
            hub.publish_page("page_1", synced(n));
        }
        let lagged_before = crate::observability::metrics().realtime_event_count("page", "lagged");

        let mut sink: Vec<Frame> = Vec::new();
        let outcome =
            forward_page_fanout(receiver.recv().await, &mut sink, "page_1", "session_a").await;

        assert_eq!(
            outcome,
            Err("lagged: the subscriber fell behind the page channel")
        );
        let [close] = sink.as_slice() else {
            panic!("expected exactly one frame, got {}", sink.len());
        };
        assert_eq!(close.opcode(), OpCode::Close);
        assert_eq!(close.close_code(), Some(CloseCode::Again));
        assert_eq!(close.close_reason().expect("utf-8"), Some("lagged"));
        // Only this test moves the page `lagged` series in this binary, so the
        // delta is exact.
        assert_eq!(
            crate::observability::metrics().realtime_event_count("page", "lagged"),
            lagged_before + 1
        );
    }

    /// The library channel follows the same policy: past its capacity the
    /// subscriber is sent a 1013 "lagged" close and the lag is counted.
    #[tokio::test]
    async fn a_lagged_library_subscriber_is_closed_with_try_again_later_and_counted() {
        let hub = RealtimeHub::default();
        let mut receiver = hub.subscribe_library("owner_1");
        for n in 0..LIBRARY_CHANNEL_CAPACITY + 3 {
            hub.publish_library_event(
                "owner_1",
                LibraryEvent::PageDeleted {
                    page_id: format!("page_{n}"),
                },
            );
        }
        let lagged_before =
            crate::observability::metrics().realtime_event_count("library", "lagged");

        let mut sink: Vec<Frame> = Vec::new();
        let outcome = forward_library_fanout(
            receiver.recv().await,
            &library_subscriber(crate::api::v10::MOUNT, false),
            &mut sink,
        )
        .await;

        assert_eq!(
            outcome,
            Err("lagged: the subscriber fell behind the library channel")
        );
        let [close] = sink.as_slice() else {
            panic!("expected exactly one frame, got {}", sink.len());
        };
        assert_eq!(close.opcode(), OpCode::Close);
        assert_eq!(close.close_code(), Some(CloseCode::Again));
        assert_eq!(close.close_reason().expect("utf-8"), Some("lagged"));
        assert_eq!(
            crate::observability::metrics().realtime_event_count("library", "lagged"),
            lagged_before + 1
        );
    }

    fn library_subscriber(mount: Mount, drawing_settings: bool) -> LibrarySubscriber {
        LibrarySubscriber {
            owner_id: "owner_1".to_string(),
            mount,
            drawing_settings,
        }
    }

    /// The owner's drawing settings (#260) reach only the library sockets
    /// that asked for them when they opened: one that did not — the SPA's —
    /// is sent nothing, and stays open. Page events reach both.
    #[tokio::test]
    async fn drawing_settings_are_sent_only_to_the_library_sockets_that_asked() {
        let hub = RealtimeHub::default();
        let mut asked = hub.subscribe_library("owner_1");
        let mut did_not = hub.subscribe_library("owner_1");
        hub.publish_library_event(
            "owner_1",
            LibraryEvent::DrawingSettingsChanged {
                settings: protocol::DrawingSettings::default(),
            },
        );
        hub.publish_library_event(
            "owner_1",
            LibraryEvent::PageDeleted {
                page_id: "page_1".to_string(),
            },
        );

        let mut sent = Vec::new();
        for (receiver, drawing_settings) in [(&mut asked, true), (&mut did_not, false)] {
            let subscriber = library_subscriber(crate::api::v10::MOUNT, drawing_settings);
            let mut sink: Vec<Frame> = Vec::new();
            for _ in 0..2 {
                forward_library_fanout(receiver.recv().await, &subscriber, &mut sink)
                    .await
                    .expect("the socket stays open");
            }
            let types: Vec<String> = sink
                .iter()
                .map(|frame| {
                    let event: serde_json::Value =
                        serde_json::from_slice(frame.payload()).expect("a JSON event");
                    event["type"].as_str().expect("a type tag").to_string()
                })
                .collect();
            sent.push(types);
        }

        assert_eq!(
            sent,
            [
                vec!["drawing-settings-changed", "page-deleted"],
                vec!["page-deleted"],
            ]
        );
    }

    /// One published event reaches a socket of each version, and each sends
    /// the thumbnail URL of its own routes (#404): the hub knows no version.
    #[tokio::test]
    async fn a_library_event_is_addressed_to_the_routes_its_socket_was_opened_on() {
        let hub = RealtimeHub::default();
        let mut on_v10 = hub.subscribe_library("owner_1");
        let mut on_v9000 = hub.subscribe_library("owner_1");
        hub.publish_library_event(
            "owner_1",
            LibraryEvent::PageThumbnailUpdated {
                page_id: "page_1".to_string(),
                thumbnail: protocol::ThumbnailMetadata::Available {
                    source_seq: 3,
                    url: crate::thumbnails::UNADDRESSED_THUMBNAIL_URL.to_string(),
                },
            },
        );

        let mut sent = Vec::new();
        for (receiver, mount) in [
            (&mut on_v10, crate::api::v10::MOUNT),
            (&mut on_v9000, Mount::new("/api/v9000", 9000)),
        ] {
            let mut sink: Vec<Frame> = Vec::new();
            let subscriber = library_subscriber(mount, false);
            forward_library_fanout(receiver.recv().await, &subscriber, &mut sink)
                .await
                .expect("the event is forwarded");
            let [frame] = sink.as_slice() else {
                panic!("expected exactly one frame, got {}", sink.len());
            };
            let event: serde_json::Value =
                serde_json::from_slice(frame.payload()).expect("a JSON event");
            sent.push(event["thumbnail"]["url"].as_str().map(str::to_string));
        }

        assert_eq!(
            sent,
            [
                Some("/api/v10/pages/page_1/thumbnails/3".to_string()),
                Some("/api/v9000/pages/page_1/thumbnails/3".to_string()),
            ]
        );
    }

    /// Up to capacity nothing is dropped, so nothing closes: every message is
    /// forwarded, in order, as a text frame.
    #[tokio::test]
    async fn a_subscriber_within_capacity_is_sent_every_message_in_order() {
        let hub = RealtimeHub::default();
        let mut receiver = hub.subscribe_page("page_1");
        for n in 0..PAGE_CHANNEL_CAPACITY {
            hub.publish_page("page_1", synced(n));
        }

        let mut sink: Vec<Frame> = Vec::new();
        for _ in 0..PAGE_CHANNEL_CAPACITY {
            forward_page_fanout(receiver.recv().await, &mut sink, "page_1", "session_a")
                .await
                .expect("a subscriber within capacity stays open");
        }

        let sent: Vec<PageServerMessage> = sink
            .iter()
            .map(|frame| {
                assert_eq!(frame.opcode(), OpCode::Text);
                serde_json::from_slice(frame.payload()).expect("a page server message")
            })
            .collect();
        let expected: Vec<PageServerMessage> = (0..PAGE_CHANNEL_CAPACITY).map(synced).collect();
        assert_eq!(sent, expected);
    }

    /// The inbound cap is stated rather than inherited, in both settings —
    /// `yawc` defaults to 1 MiB where `axum`/`tungstenite` defaulted to 64 MiB,
    /// and that difference should be a decision, not a side effect of #342.
    #[tokio::test]
    async fn the_inbound_cap_is_stated_whether_or_not_compression_is_on() {
        for compression in [false, true] {
            let state = AppState {
                realtime_compression: compression,
                ..AppState::for_tests()
            };

            assert_eq!(
                realtime_ws_options(&state).max_payload_read,
                Some(MAX_INBOUND_MESSAGE_BYTES),
                "inbound cap should be explicit with compression {compression}"
            );
        }
    }
}
