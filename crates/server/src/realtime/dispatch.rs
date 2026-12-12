//! What each inbound page-channel message does: commits, paper changes, and
//! replay. Transport-agnostic — replies go to any
//! `Sink<Frame>`, persistence goes through [`PageStore`] — so every message
//! type is unit-tested below against an in-memory store.

use std::collections::HashSet;
use std::time::Instant;

use futures_util::{Sink, SinkExt};
use protocol::{
    LibraryEvent, PageClientMessage, PageReplay, PageServerMessage, Paper, Stroke, StrokeBatch,
    ThumbnailMetadata, TombstoneBatch,
};

use yawc::frame::Frame;

use super::store::{PageStore, StoreError};
use crate::AppState;

/// The connection a page-channel message arrived on: the shared state and the
/// store it acts on, the page, the sending session, and the subject it
/// authenticated as — which every mutation re-checks owns the page (#159).
pub(super) struct PageContext<'a, S> {
    pub(super) state: &'a AppState,
    pub(super) store: &'a S,
    pub(super) page_id: &'a str,
    pub(super) session_id: &'a str,
    pub(super) owner_id: &'a str,
}

/// Routes one parsed page-channel message to its handler. Returns false when
/// the socket should close (a send failed).
pub(super) async fn dispatch_page_client_message<S, Tx>(
    ctx: &PageContext<'_, S>,
    sender: &mut Tx,
    message: PageClientMessage,
    received: Instant,
) -> bool
where
    S: PageStore,
    Tx: Sink<Frame> + Unpin,
{
    match message {
        PageClientMessage::Subscribe { from_seq } => {
            replay_page(
                ctx.store,
                ctx.page_id,
                sender,
                from_seq,
                received,
                ctx.state.coalesce_replay,
            )
            .await
        }
        PageClientMessage::CommitBatch {
            client_batch_id,
            strokes,
        } => commit_batch(ctx, sender, client_batch_id, strokes).await,
        PageClientMessage::CommitTombstones {
            client_mutation_id,
            stroke_ids,
        } => commit_tombstones(ctx, sender, client_mutation_id, stroke_ids).await,
        PageClientMessage::SetPaper {
            client_mutation_id,
            paper,
        } => set_paper(ctx, sender, client_mutation_id, paper).await,
    }
}

async fn commit_batch<S, Tx>(
    ctx: &PageContext<'_, S>,
    sender: &mut Tx,
    client_batch_id: String,
    strokes: Vec<Stroke>,
) -> bool
where
    S: PageStore,
    Tx: Sink<Frame> + Unpin,
{
    if strokes
        .iter()
        .any(|stroke| stroke.id.is_empty() || stroke.validate().is_err())
    {
        tracing::warn!(
            page_id = ctx.page_id,
            session_id = ctx.session_id,
            client_batch_id = %client_batch_id,
            strokes = strokes.len(),
            "stroke batch rejected: a stroke has no id or an unsupported style"
        );
        return send_page(
            sender,
            PageServerMessage::Error {
                code: "invalid_stroke_style".to_string(),
                message: "strokes require a supported immutable solid_round style \
                          with in-range pressure"
                    .to_string(),
                client_mutation_id: Some(client_batch_id),
            },
        )
        .await;
    }
    let persisted = match ctx
        .store
        .persist_batch(ctx.page_id, ctx.owner_id, &client_batch_id, &strokes)
        .await
    {
        Ok(persisted) => persisted,
        Err(StoreError::PageGone) => {
            return reject_purged_page(ctx, sender, "commit_batch", client_batch_id).await;
        }
        Err(StoreError::NotOwner) => {
            return reject_not_owner(ctx, sender, "commit_batch", client_batch_id).await;
        }
        Err(StoreError::Db(error)) => {
            tracing::error!(error = %error, "stroke commit failed");
            crate::observability::metrics().record_page_mutation("commit_batch", "error");
            return send_page(
                sender,
                PageServerMessage::Error {
                    code: "commit_failed".to_string(),
                    message: "could not persist strokes".to_string(),
                    client_mutation_id: Some(client_batch_id),
                },
            )
            .await;
        }
    };
    crate::observability::metrics().record_page_mutation("commit_batch", "success");
    // The outcome of the ink write path's one mutation, with what the store did
    // to it: counts and ids only, never stroke geometry. `page_id` and
    // `session_id` are repeated from the message span because the OTLP log
    // bridge carries an event's own fields, not its span's.
    tracing::info!(
        page_id = ctx.page_id,
        session_id = ctx.session_id,
        client_batch_id = %client_batch_id,
        seq = persisted.seq,
        revision = persisted.revision,
        submitted = strokes.len(),
        visible = persisted.visible_strokes.len(),
        thumbnail_queued = persisted.thumbnail_job_created,
        "stroke batch committed"
    );
    // Delete-wins: broadcast only strokes that survived tombstone
    // filtering. An add fully suppressed by tombstones changes no
    // visible state, so it is acknowledged without a fan-out.
    if !persisted.visible_strokes.is_empty() {
        ctx.state.realtime.publish_page(
            ctx.page_id,
            PageServerMessage::StrokeBatch(StrokeBatch {
                seq: persisted.seq,
                client_batch_id,
                strokes: persisted.visible_strokes,
            }),
        );
    }
    if let Some(updated_at) = persisted.updated_at {
        publish_page_updated(ctx, &persisted.owner_id, updated_at);
    }
    if persisted.thumbnail_job_created {
        queue_thumbnail(ctx, persisted.owner_id, persisted.revision);
    }
    true
}

async fn commit_tombstones<S, Tx>(
    ctx: &PageContext<'_, S>,
    sender: &mut Tx,
    client_mutation_id: String,
    stroke_ids: Vec<String>,
) -> bool
where
    S: PageStore,
    Tx: Sink<Frame> + Unpin,
{
    let persisted = match ctx
        .store
        .persist_tombstones(ctx.page_id, ctx.owner_id, &client_mutation_id, &stroke_ids)
        .await
    {
        Ok(persisted) => persisted,
        Err(StoreError::PageGone) => {
            return reject_purged_page(ctx, sender, "commit_tombstones", client_mutation_id).await;
        }
        Err(StoreError::NotOwner) => {
            return reject_not_owner(ctx, sender, "commit_tombstones", client_mutation_id).await;
        }
        Err(StoreError::Db(error)) => {
            tracing::error!(error = %error, "tombstone commit failed");
            crate::observability::metrics().record_page_mutation("commit_tombstones", "error");
            return send_page(
                sender,
                PageServerMessage::Error {
                    code: "tombstone_failed".to_string(),
                    message: "could not persist deleted strokes".to_string(),
                    client_mutation_id: Some(client_mutation_id),
                },
            )
            .await;
        }
    };
    tracing::info!(
        page_id = ctx.page_id,
        session_id = ctx.session_id,
        client_mutation_id = %client_mutation_id,
        revision = persisted.revision,
        requested = stroke_ids.len(),
        tombstoned = persisted.stroke_ids.len(),
        thumbnail_queued = persisted.thumbnail_job_created,
        "tombstones committed"
    );
    ctx.state.realtime.publish_page(
        ctx.page_id,
        PageServerMessage::TombstoneBatch(TombstoneBatch {
            revision: persisted.revision,
            client_mutation_id,
            stroke_ids: persisted.stroke_ids,
        }),
    );
    if let Some(updated_at) = persisted.updated_at {
        publish_page_updated(ctx, &persisted.owner_id, updated_at);
    }
    if persisted.thumbnail_job_created {
        queue_thumbnail(ctx, persisted.owner_id, persisted.revision);
    }
    crate::observability::metrics().record_page_mutation("commit_tombstones", "success");
    true
}

async fn set_paper<S, Tx>(
    ctx: &PageContext<'_, S>,
    sender: &mut Tx,
    client_mutation_id: String,
    paper: Paper,
) -> bool
where
    S: PageStore,
    Tx: Sink<Frame> + Unpin,
{
    // Any session may set the paper. Concurrent changes converge on the last
    // arrival: the store serialises them under the page lock, and each real
    // change is broadcast to every session, the sender included.
    let persisted = match ctx
        .store
        .persist_paper(ctx.page_id, ctx.owner_id, paper)
        .await
    {
        Ok(persisted) => persisted,
        Err(StoreError::PageGone) => {
            return reject_purged_page(ctx, sender, "set_paper", client_mutation_id).await;
        }
        Err(StoreError::NotOwner) => {
            return reject_not_owner(ctx, sender, "set_paper", client_mutation_id).await;
        }
        Err(StoreError::Db(error)) => {
            tracing::error!(error = %error, "paper change failed");
            crate::observability::metrics().record_page_mutation("set_paper", "error");
            return send_page(
                sender,
                PageServerMessage::Error {
                    code: "paper_failed".to_string(),
                    message: "could not persist the page paper".to_string(),
                    client_mutation_id: Some(client_mutation_id),
                },
            )
            .await;
        }
    };
    if !persisted.changed {
        // Value-idempotent: nothing bumped, nothing fanned out.
        // Ack directly so a racing client still converges.
        crate::observability::metrics().record_page_mutation("set_paper", "noop");
        return send_page(
            sender,
            PageServerMessage::PaperChanged {
                paper,
                revision: persisted.revision,
            },
        )
        .await;
    }
    tracing::info!(
        page_id = ctx.page_id,
        session_id = ctx.session_id,
        client_mutation_id = %client_mutation_id,
        paper = paper.wire_value(),
        revision = persisted.revision,
        thumbnail_queued = persisted.thumbnail_job_created,
        "paper changed"
    );
    // The broadcast reaches the sender too, as with StrokeBatch.
    ctx.state.realtime.publish_page(
        ctx.page_id,
        PageServerMessage::PaperChanged {
            paper,
            revision: persisted.revision,
        },
    );
    if let Some(updated_at) = persisted.updated_at {
        publish_page_updated(ctx, &persisted.owner_id, updated_at);
    }
    if persisted.thumbnail_job_created {
        queue_thumbnail(ctx, persisted.owner_id, persisted.revision);
    }
    crate::observability::metrics().record_page_mutation("set_paper", "success");
    true
}

/// Answers a mutation on a page that was permanently deleted while this socket
/// was open (#631) with the definitive `page_deleted` class: not stored, never
/// to be stored, and not `commit_failed` — which a client would retry forever.
async fn reject_purged_page<S, Tx>(
    ctx: &PageContext<'_, S>,
    sender: &mut Tx,
    operation: &'static str,
    client_mutation_id: String,
) -> bool
where
    Tx: Sink<Frame> + Unpin,
{
    tracing::warn!(
        page_id = ctx.page_id,
        session_id = ctx.session_id,
        client_mutation_id = %client_mutation_id,
        operation,
        "page-channel mutation rejected: the page was permanently deleted"
    );
    crate::observability::metrics().record_page_mutation(operation, "page_gone");
    send_page(sender, page_deleted_error(Some(client_mutation_id))).await
}

/// Answers a mutation from a session whose owner does not own the page (#159)
/// with the definitive `forbidden` class. Pages never change owner today, so
/// this is defence in depth behind the upgrade's check: a replayed outbox can
/// never write to a page that is not its owner's. Ids only in the log line.
async fn reject_not_owner<S, Tx>(
    ctx: &PageContext<'_, S>,
    sender: &mut Tx,
    operation: &'static str,
    client_mutation_id: String,
) -> bool
where
    Tx: Sink<Frame> + Unpin,
{
    tracing::warn!(
        page_id = ctx.page_id,
        session_id = ctx.session_id,
        client_mutation_id = %client_mutation_id,
        operation,
        "page-channel mutation rejected: the page is not the session owner's"
    );
    crate::observability::metrics().record_page_mutation(operation, "forbidden");
    send_page(
        sender,
        PageServerMessage::Error {
            code: protocol::FORBIDDEN_ERROR.to_string(),
            message: "this page belongs to another account".to_string(),
            client_mutation_id: Some(client_mutation_id),
        },
    )
    .await
}

/// The `page_deleted` error envelope: the reply to a mutation on a permanently
/// deleted page, and the notice broadcast to its open sessions when it goes.
pub(crate) fn page_deleted_error(client_mutation_id: Option<String>) -> PageServerMessage {
    PageServerMessage::Error {
        code: protocol::PAGE_DELETED_ERROR.to_string(),
        message: "this page was permanently deleted".to_string(),
        client_mutation_id,
    }
}

/// Tells the owner's library the page was just edited, so it re-sorts.
fn publish_page_updated<S>(ctx: &PageContext<'_, S>, owner_id: &str, updated_at: String) {
    ctx.state.realtime.publish_library_event(
        owner_id,
        LibraryEvent::PageUpdated {
            page_id: ctx.page_id.to_string(),
            updated_at,
        },
    );
}

/// Announces the thumbnail job the store just created, then starts rendering it.
/// The queue-depth gauge is counted by `thumbnails::enqueue`, so every mutation
/// that mints a job moves it identically.
fn queue_thumbnail<S>(ctx: &PageContext<'_, S>, owner_id: String, revision: u64) {
    ctx.state.realtime.publish_library_event(
        &owner_id,
        LibraryEvent::PageThumbnailUpdated {
            page_id: ctx.page_id.to_string(),
            thumbnail: ThumbnailMetadata::Generating {
                source_seq: revision,
            },
        },
    );
    crate::thumbnails::enqueue(
        ctx.state.clone(),
        ctx.page_id.to_string(),
        owner_id,
        revision,
    );
}

/// What one replay put on the wire.
#[derive(Debug, Default, PartialEq, Eq)]
struct ReplayCost {
    frames: u64,
    bytes: u64,
}

impl ReplayCost {
    fn add_frame(&mut self, bytes: usize) {
        self.frames += 1;
        self.bytes += bytes as u64;
    }
}

/// Replays a page to one subscriber.
///
/// With `coalesce` (the `realtime.coalesce-replay` default) it is a **single**
/// `page-replay` frame: surviving stroke batches, every tombstone batch, and the
/// head `seq` the subscriber is now caught up to. With the flag off it is the
/// pre-#323 shape — a `stroke-batch` per stored batch, a `tombstone-batch` per
/// tombstone batch, then `synced` — which every client still understands, so the
/// flag is a runtime rollback rather than a rebuild.
///
/// Its frames, bytes and duration are recorded once the last frame is sent; a
/// replay cut short by a failed read or send records none.
#[tracing::instrument(skip_all, fields(from_seq = from_seq, coalesced = coalesce, frames, bytes))]
async fn replay_page<S, Tx>(
    store: &S,
    page_id: &str,
    sender: &mut Tx,
    from_seq: u64,
    received: Instant,
    coalesce: bool,
) -> bool
where
    S: PageStore,
    Tx: Sink<Frame> + Unpin,
{
    let (batches, tombstones) = match store.load_page_replay(page_id, from_seq).await {
        Ok(replay) => replay,
        Err(error) => {
            tracing::error!(error = %error, "stroke replay failed");
            crate::observability::metrics().record_realtime_event("page", "replay_error");
            return send_page(
                sender,
                PageServerMessage::Error {
                    code: "replay_failed".to_string(),
                    message: "could not load page ink".to_string(),
                    client_mutation_id: None,
                },
            )
            .await;
        }
    };
    let last_seq = store.max_seq(page_id).await.unwrap_or(from_seq);
    let mut cost = ReplayCost::default();
    if coalesce {
        let replay = build_page_replay(page_id, last_seq, batches, tombstones);
        let Some(bytes) = send_page_frame(sender, PageServerMessage::PageReplay(replay)).await
        else {
            tracing::info!(
                page_id,
                outcome = "aborted",
                "page replay cut short: send failed"
            );
            return false;
        };
        cost.add_frame(bytes);
    } else {
        if !send_replay_frames(sender, batches, tombstones, &mut cost).await {
            tracing::info!(
                page_id,
                outcome = "aborted",
                "page replay cut short: send failed"
            );
            return false;
        }
        let Some(bytes) = send_page_frame(sender, PageServerMessage::Synced { last_seq }).await
        else {
            tracing::info!(
                page_id,
                outcome = "aborted",
                "page replay cut short: send failed"
            );
            return false;
        };
        cost.add_frame(bytes);
    }
    // The outcome and where the subscriber now stands. Frames, bytes and
    // duration are this span's fields and the replay histograms, not this line.
    tracing::info!(page_id, outcome = "synced", last_seq, "page replay sent");

    let span = tracing::Span::current();
    span.record("frames", cost.frames);
    span.record("bytes", cost.bytes);
    crate::observability::metrics().observe_realtime_replay(
        cost.frames,
        cost.bytes,
        received.elapsed().as_secs_f64(),
    );
    true
}

/// Assembles one replay payload: stroke batches with delete-wins applied, and
/// every tombstone batch. Tombstones ride along even when `from_seq` skips the
/// batches they deleted from, because a reconnecting client may still cache
/// those strokes.
fn build_page_replay(
    page_id: &str,
    last_seq: u64,
    mut batches: Vec<StrokeBatch>,
    tombstones: Vec<TombstoneBatch>,
) -> PageReplay {
    let deleted_ids: HashSet<&str> = tombstones
        .iter()
        .flat_map(|batch| batch.stroke_ids.iter().map(String::as_str))
        .collect();
    for batch in &mut batches {
        batch
            .strokes
            .retain(|stroke| !deleted_ids.contains(stroke.id.as_str()));
    }
    PageReplay {
        page_id: page_id.to_string(),
        last_seq,
        batches,
        tombstones,
    }
}

/// The pre-#323 replay shape, kept behind `realtime.coalesce-replay = false`:
/// one `stroke-batch` frame per stored batch, then one per tombstone batch,
/// adding each to `cost`. Returns false when a send fails.
async fn send_replay_frames<S>(
    sender: &mut S,
    batches: Vec<StrokeBatch>,
    tombstones: Vec<TombstoneBatch>,
    cost: &mut ReplayCost,
) -> bool
where
    S: Sink<Frame> + Unpin,
{
    let deleted_ids: HashSet<&str> = tombstones
        .iter()
        .flat_map(|batch| batch.stroke_ids.iter().map(String::as_str))
        .collect();
    for mut batch in batches {
        batch
            .strokes
            .retain(|stroke| !deleted_ids.contains(stroke.id.as_str()));
        let Some(bytes) = send_page_frame(sender, PageServerMessage::StrokeBatch(batch)).await
        else {
            return false;
        };
        cost.add_frame(bytes);
    }
    // Replaying tombstones is required even when `from_seq` skips their
    // source stroke batches: a reconnecting client may still cache them.
    for batch in tombstones {
        let Some(bytes) = send_page_frame(sender, PageServerMessage::TombstoneBatch(batch)).await
        else {
            return false;
        };
        cost.add_frame(bytes);
    }
    true
}

pub(super) async fn send_page<S>(sender: &mut S, message: PageServerMessage) -> bool
where
    S: Sink<Frame> + Unpin,
{
    send_page_frame(sender, message).await.is_some()
}

/// Serializes and sends one page-channel frame, returning its size in bytes, or
/// `None` when the socket should close. Every server→client page frame passes
/// through here, so this is where frame size is recorded — after the send, so
/// the histogram counts only frames that reached the socket.
pub(super) async fn send_page_frame<S>(sender: &mut S, message: PageServerMessage) -> Option<usize>
where
    S: Sink<Frame> + Unpin,
{
    let message_type = message.message_type();
    let payload = serde_json::to_string(&message).ok()?;
    let bytes = payload.len();
    // `bytes` is the JSON length, i.e. the payload *before* `permessage-deflate`
    // (#342) — the frame on the wire is smaller whenever the extension is
    // negotiated. Kept as the uncompressed size deliberately: this histogram
    // exists to track how large our messages are, which is a property of the
    // protocol, not of whether a given peer offered compression. Wire cost is
    // measured at the socket instead.
    sender.send(Frame::text(payload)).await.ok()?;
    crate::observability::metrics().observe_realtime_message_bytes("page", message_type, bytes);
    Some(bytes)
}

#[cfg(test)]
mod tests {
    //! Every page-channel message type against an in-memory [`PageStore`].
    //!
    //! `send_page_frame_records_the_bytes_it_sent` asserts an exact
    //! process-wide frame count for `welcome`, which only the socket sends,
    //! outside every unit test, so no other test in this binary moves it.
    //! Tests asserting exact deltas on the thumbnail queue-depth gauge hold
    //! [`METRICS_LOCK`], as does every other test that moves it, in this module
    //! or another (`thumbnails` Postgres tests).

    use std::sync::Mutex;

    use yawc::frame::OpCode;

    use super::*;
    use crate::realtime::hub::Subscription;
    use crate::realtime::store::{PersistedBatch, PersistedPaper, PersistedTombstones};

    const PAGE: &str = "page_1";
    const SESSION: &str = "session_a";
    const OWNER: &str = "owner_1";
    const EDITED_AT: &str = "2026-09-15T00:00:00+00:00";

    // Serializes the tests that move process-wide metrics they assert on.
    use crate::observability::TEST_METRICS_LOCK as METRICS_LOCK;

    fn fixture_stroke(id: &str) -> Stroke {
        let mut stroke: Stroke =
            serde_json::from_str(include_str!("../../../../contracts/fixtures/stroke.json"))
                .expect("stroke fixture should parse");
        stroke.id = id.to_string();
        stroke
    }

    fn text_frames(sink: &[Frame]) -> Vec<&str> {
        sink.iter()
            .map(|frame| match frame.into_parts_str() {
                Ok((OpCode::Text, text)) => text,
                Ok((opcode, _)) => panic!("expected a text frame, got {opcode:?}"),
                Err(error) => panic!("frame payload should be UTF-8: {error}"),
            })
            .collect()
    }

    /// Canned results for each mutation, taken on first use — a test that does
    /// not set one up proves dispatch never reached the store for it — plus a
    /// log of every call dispatch made. Like the Postgres store's row lock, it
    /// refuses a mutation from anyone but [`OWNER`] with `NotOwner` before
    /// touching the canned result (#159).
    #[derive(Default)]
    struct FakeStore {
        batch: Mutex<Option<Result<PersistedBatch, StoreError>>>,
        tombstones: Mutex<Option<Result<PersistedTombstones, StoreError>>>,
        paper: Mutex<Option<Result<PersistedPaper, StoreError>>>,
        replay: (Vec<StrokeBatch>, Vec<TombstoneBatch>),
        head_seq: u64,
        calls: Mutex<Vec<String>>,
    }

    impl FakeStore {
        fn record(&self, call: String) {
            self.calls.lock().expect("calls lock").push(call);
        }

        fn calls(&self) -> Vec<String> {
            self.calls.lock().expect("calls lock").clone()
        }

        fn take<T>(
            slot: &Mutex<Option<Result<T, StoreError>>>,
            owner_id: &str,
            call: &str,
        ) -> Result<T, StoreError> {
            if owner_id != OWNER {
                return Err(StoreError::NotOwner);
            }
            slot.lock()
                .expect("slot lock")
                .take()
                .unwrap_or_else(|| panic!("dispatch made an unexpected {call} call"))
        }
    }

    /// ` as <owner>` for an owner other than [`OWNER`], else nothing.
    fn as_other(owner_id: &str) -> String {
        if owner_id == OWNER {
            String::new()
        } else {
            format!(" as {owner_id}")
        }
    }

    fn joined<'a>(ids: impl Iterator<Item = &'a str>) -> String {
        ids.collect::<Vec<_>>().join(",")
    }

    impl PageStore for FakeStore {
        async fn page_belongs_to_owner(
            &self,
            _page_id: &str,
            _owner_id: &str,
        ) -> Result<bool, sqlx::Error> {
            unreachable!("ownership is checked at upgrade, never by dispatch")
        }

        async fn page_was_purged(
            &self,
            _page_id: &str,
            _owner_id: &str,
        ) -> Result<bool, sqlx::Error> {
            unreachable!("a purge is checked at upgrade, never by dispatch")
        }

        async fn current_paper(&self, _page_id: &str) -> Result<Paper, sqlx::Error> {
            unreachable!("paper is read for the welcome, never by dispatch")
        }

        async fn binned_at(&self, _page_id: &str) -> Result<Option<String>, sqlx::Error> {
            unreachable!("the bin state is read for the welcome, never by dispatch")
        }

        async fn max_seq(&self, page_id: &str) -> Result<u64, sqlx::Error> {
            self.record(format!("max_seq {page_id}"));
            Ok(self.head_seq)
        }

        async fn load_page_replay(
            &self,
            page_id: &str,
            from_seq: u64,
        ) -> Result<(Vec<StrokeBatch>, Vec<TombstoneBatch>), sqlx::Error> {
            self.record(format!("load_page_replay {page_id} {from_seq}"));
            Ok(self.replay.clone())
        }

        // The owner is in the log only when it is not [`OWNER`], so every
        // existing assertion on the calls reads as it did before #159.
        async fn persist_batch(
            &self,
            page_id: &str,
            owner_id: &str,
            client_batch_id: &str,
            strokes: &[Stroke],
        ) -> Result<PersistedBatch, StoreError> {
            let ids = joined(strokes.iter().map(|stroke| stroke.id.as_str()));
            self.record(format!(
                "persist_batch {page_id}{} {client_batch_id} {ids}",
                as_other(owner_id)
            ));
            Self::take(&self.batch, owner_id, "persist_batch")
        }

        async fn persist_tombstones(
            &self,
            page_id: &str,
            owner_id: &str,
            client_mutation_id: &str,
            stroke_ids: &[String],
        ) -> Result<PersistedTombstones, StoreError> {
            let ids = joined(stroke_ids.iter().map(String::as_str));
            self.record(format!(
                "persist_tombstones {page_id}{} {client_mutation_id} {ids}",
                as_other(owner_id)
            ));
            Self::take(&self.tombstones, owner_id, "persist_tombstones")
        }

        async fn persist_paper(
            &self,
            page_id: &str,
            owner_id: &str,
            paper: Paper,
        ) -> Result<PersistedPaper, StoreError> {
            self.record(format!(
                "persist_paper {page_id}{} {}",
                as_other(owner_id),
                paper.wire_value()
            ));
            Self::take(&self.paper, owner_id, "persist_paper")
        }
    }

    /// Dispatches `message` from [`SESSION`] on [`PAGE`]. Returns whether the
    /// socket stays open and every frame sent straight back to the sender.
    async fn handle(
        state: &AppState,
        store: &FakeStore,
        message: PageClientMessage,
    ) -> (bool, Vec<PageServerMessage>) {
        handle_as(state, store, SESSION, message).await
    }

    /// [`handle`], from `session_id` instead of [`SESSION`].
    async fn handle_as(
        state: &AppState,
        store: &FakeStore,
        session_id: &str,
        message: PageClientMessage,
    ) -> (bool, Vec<PageServerMessage>) {
        handle_from(state, store, session_id, OWNER, message).await
    }

    /// [`handle_as`], from a session authenticated as `owner_id`.
    async fn handle_from(
        state: &AppState,
        store: &FakeStore,
        session_id: &str,
        owner_id: &str,
        message: PageClientMessage,
    ) -> (bool, Vec<PageServerMessage>) {
        let ctx = PageContext {
            state,
            store,
            page_id: PAGE,
            session_id,
            owner_id,
        };
        let mut sink: Vec<Frame> = Vec::new();
        let keep_open =
            dispatch_page_client_message(&ctx, &mut sink, message, Instant::now()).await;
        let replies = text_frames(&sink)
            .into_iter()
            .map(|frame| serde_json::from_str(frame).expect("a page server message"))
            .collect();
        (keep_open, replies)
    }

    /// Everything broadcast on a channel so far, without waiting.
    fn drain<T: Clone>(receiver: &mut Subscription<T>) -> Vec<T> {
        std::iter::from_fn(|| receiver.try_recv().ok().map(|fanout| fanout.message)).collect()
    }

    fn commit(ids: &[&str]) -> PageClientMessage {
        PageClientMessage::CommitBatch {
            client_batch_id: "batch_1".to_string(),
            strokes: ids.iter().copied().map(fixture_stroke).collect(),
        }
    }

    fn persisted_batch(visible_strokes: Vec<Stroke>) -> PersistedBatch {
        PersistedBatch {
            seq: 5,
            revision: 9,
            owner_id: OWNER.to_string(),
            visible_strokes,
            thumbnail_job_created: false,
            updated_at: Some(EDITED_AT.to_string()),
        }
    }

    fn page_updated() -> LibraryEvent {
        LibraryEvent::PageUpdated {
            page_id: PAGE.to_string(),
            updated_at: EDITED_AT.to_string(),
        }
    }

    fn set_paper_message() -> PageClientMessage {
        PageClientMessage::SetPaper {
            client_mutation_id: "paper_1".to_string(),
            paper: Paper::RuledWide,
        }
    }

    fn persisted_paper(changed: bool) -> PersistedPaper {
        PersistedPaper {
            changed,
            revision: 3,
            owner_id: OWNER.to_string(),
            thumbnail_job_created: false,
            updated_at: changed.then(|| EDITED_AT.to_string()),
        }
    }

    fn erase_message() -> PageClientMessage {
        PageClientMessage::CommitTombstones {
            client_mutation_id: "erase_1".to_string(),
            stroke_ids: vec!["s1".to_string()],
        }
    }

    fn persisted_tombstones() -> PersistedTombstones {
        PersistedTombstones {
            revision: 9,
            owner_id: OWNER.to_string(),
            stroke_ids: vec!["s1".to_string()],
            thumbnail_job_created: false,
            updated_at: None,
        }
    }

    /// One of each page mutation, labelled for assertion messages.
    fn every_mutation() -> [(&'static str, PageClientMessage); 3] {
        [
            ("commit-batch", commit(&["kept"])),
            ("commit-tombstones", erase_message()),
            ("set-paper", set_paper_message()),
        ]
    }

    // ---- commit-batch -------------------------------------------------------

    #[tokio::test]
    async fn commit_batch_persists_then_fans_out_only_the_visible_strokes() {
        let state = AppState::for_tests();
        let mut page = state.realtime.subscribe_page(PAGE);
        let mut library = state.realtime.subscribe_library(OWNER);
        let store = FakeStore {
            batch: Mutex::new(Some(Ok(persisted_batch(vec![fixture_stroke("kept")])))),
            ..FakeStore::default()
        };

        let (keep_open, replies) = handle(&state, &store, commit(&["kept", "erased"])).await;

        assert!(keep_open);
        assert!(
            replies.is_empty(),
            "a commit is acknowledged by its fan-out, not a reply"
        );
        assert_eq!(store.calls(), ["persist_batch page_1 batch_1 kept,erased"]);
        assert_eq!(
            drain(&mut page),
            [PageServerMessage::StrokeBatch(StrokeBatch {
                seq: 5,
                client_batch_id: "batch_1".to_string(),
                strokes: vec![fixture_stroke("kept")],
            })]
        );
        assert_eq!(drain(&mut library), [page_updated()]);
    }

    /// #630: there is no edit lease. Two sessions on the same page each reach
    /// the store with every mutation, in arrival order, and each change is
    /// fanned out to every session on the page — the other device included.
    #[tokio::test]
    async fn every_mutation_from_two_sessions_on_one_page_reaches_the_store_and_fans_out() {
        let state = AppState::for_tests();

        for (name, message) in every_mutation() {
            let mut page = state.realtime.subscribe_page(PAGE);
            for session in ["session_a", "session_b"] {
                let store = FakeStore {
                    batch: Mutex::new(Some(Ok(persisted_batch(vec![fixture_stroke("kept")])))),
                    tombstones: Mutex::new(Some(Ok(persisted_tombstones()))),
                    paper: Mutex::new(Some(Ok(persisted_paper(true)))),
                    ..FakeStore::default()
                };

                let (keep_open, replies) =
                    handle_as(&state, &store, session, message.clone()).await;

                assert!(keep_open, "{name} from {session}");
                assert!(
                    replies.is_empty(),
                    "{name} from {session} is acknowledged by its fan-out: {replies:?}"
                );
                assert_eq!(
                    store.calls().len(),
                    1,
                    "{name} from {session} reached the store"
                );
            }
            let fanned_out: Vec<&'static str> = drain(&mut page)
                .iter()
                .map(PageServerMessage::message_type)
                .collect();
            let expected = match name {
                "commit-batch" => "stroke-batch",
                "commit-tombstones" => "tombstone-batch",
                _ => "paper-changed",
            };
            assert_eq!(fanned_out, [expected, expected], "{name}");
        }
    }

    #[tokio::test]
    async fn commit_batch_with_an_invalid_style_is_rejected_before_reaching_the_store() {
        let state = AppState::for_tests();
        let mut stroke = fixture_stroke("bad");
        stroke.style.parameters.width = 0.3;
        let store = FakeStore::default();
        let message = PageClientMessage::CommitBatch {
            client_batch_id: "batch_1".to_string(),
            strokes: vec![stroke],
        };

        let (keep_open, replies) = handle(&state, &store, message).await;

        assert!(keep_open);
        assert_eq!(
            replies,
            [PageServerMessage::Error {
                code: "invalid_stroke_style".to_string(),
                message: "strokes require a supported immutable solid_round style with \
                          in-range pressure"
                    .to_string(),
                client_mutation_id: Some("batch_1".to_string()),
            }]
        );
        assert!(store.calls().is_empty());
    }

    #[tokio::test]
    async fn commit_batch_store_failure_replies_commit_failed_and_broadcasts_nothing() {
        let state = AppState::for_tests();
        let mut page = state.realtime.subscribe_page(PAGE);
        let store = FakeStore {
            batch: Mutex::new(Some(Err(sqlx::Error::RowNotFound.into()))),
            ..FakeStore::default()
        };

        let (keep_open, replies) = handle(&state, &store, commit(&["kept"])).await;

        assert!(keep_open);
        assert_eq!(
            replies,
            [PageServerMessage::Error {
                code: "commit_failed".to_string(),
                message: "could not persist strokes".to_string(),
                client_mutation_id: Some("batch_1".to_string()),
            }]
        );
        assert!(drain(&mut page).is_empty());
    }

    /// A page permanently deleted while a session had it open (#631): every
    /// mutation is answered with the definitive `page_deleted` class — never
    /// `commit_failed`, which a client would retry forever — names what it
    /// rejected, and broadcasts nothing.
    #[tokio::test]
    async fn every_mutation_on_a_permanently_deleted_page_is_rejected_as_page_deleted() {
        let state = AppState::for_tests();
        for (name, message) in every_mutation() {
            let mut page = state.realtime.subscribe_page(PAGE);
            let mut library = state.realtime.subscribe_library(OWNER);
            let store = FakeStore {
                batch: Mutex::new(Some(Err(StoreError::PageGone))),
                tombstones: Mutex::new(Some(Err(StoreError::PageGone))),
                paper: Mutex::new(Some(Err(StoreError::PageGone))),
                ..FakeStore::default()
            };
            let mutation_id = match &message {
                PageClientMessage::CommitBatch {
                    client_batch_id, ..
                } => client_batch_id.clone(),
                PageClientMessage::CommitTombstones {
                    client_mutation_id, ..
                }
                | PageClientMessage::SetPaper {
                    client_mutation_id, ..
                } => client_mutation_id.clone(),
                PageClientMessage::Subscribe { .. } => unreachable!("not a mutation"),
            };

            let (keep_open, replies) = handle(&state, &store, message).await;

            assert!(keep_open, "{name}");
            assert_eq!(
                replies,
                [PageServerMessage::Error {
                    code: protocol::PAGE_DELETED_ERROR.to_string(),
                    message: "this page was permanently deleted".to_string(),
                    client_mutation_id: Some(mutation_id),
                }],
                "{name}"
            );
            assert!(drain(&mut page).is_empty(), "{name}");
            assert!(drain(&mut library).is_empty(), "{name}");
        }
    }

    /// #159: a session whose authenticated owner does not own the page has
    /// every mutation refused by the store with the definitive `forbidden`
    /// class, naming what it rejected, counted as `forbidden`, and nothing is
    /// broadcast — not to the page, and not to either owner's library.
    #[tokio::test]
    async fn every_mutation_from_a_session_that_does_not_own_the_page_is_forbidden() {
        let state = AppState::for_tests();
        for (name, message) in every_mutation() {
            let operation = match name {
                "commit-batch" => "commit_batch",
                "commit-tombstones" => "commit_tombstones",
                _ => "set_paper",
            };
            let before = forbidden_count(operation);
            let mut page = state.realtime.subscribe_page(PAGE);
            let mut library = state.realtime.subscribe_library(OWNER);
            let mut intruder_library = state.realtime.subscribe_library("intruder");
            // Canned successes the owner check must never reach.
            let store = FakeStore {
                batch: Mutex::new(Some(Ok(persisted_batch(vec![fixture_stroke("kept")])))),
                tombstones: Mutex::new(Some(Ok(persisted_tombstones()))),
                paper: Mutex::new(Some(Ok(persisted_paper(true)))),
                ..FakeStore::default()
            };
            let mutation_id = match &message {
                PageClientMessage::CommitBatch {
                    client_batch_id, ..
                } => client_batch_id.clone(),
                PageClientMessage::CommitTombstones {
                    client_mutation_id, ..
                }
                | PageClientMessage::SetPaper {
                    client_mutation_id, ..
                } => client_mutation_id.clone(),
                PageClientMessage::Subscribe { .. } => unreachable!("not a mutation"),
            };

            let (keep_open, replies) =
                handle_from(&state, &store, SESSION, "intruder", message).await;

            assert!(keep_open, "{name}");
            assert_eq!(
                replies,
                [PageServerMessage::Error {
                    code: protocol::FORBIDDEN_ERROR.to_string(),
                    message: "this page belongs to another account".to_string(),
                    client_mutation_id: Some(mutation_id),
                }],
                "{name}"
            );
            let calls = store.calls();
            assert_eq!(calls.len(), 1, "{name}: {calls:?}");
            assert!(
                calls[0].starts_with(&format!("{} {PAGE} as intruder", operation_call(name))),
                "{name}: the store was asked as the session's owner: {calls:?}"
            );
            assert!(drain(&mut page).is_empty(), "{name}");
            assert!(drain(&mut library).is_empty(), "{name}");
            assert!(drain(&mut intruder_library).is_empty(), "{name}");
            assert_eq!(forbidden_count(operation), before + 1, "{name}");
        }
    }

    fn operation_call(name: &str) -> &'static str {
        match name {
            "commit-batch" => "persist_batch",
            "commit-tombstones" => "persist_tombstones",
            _ => "persist_paper",
        }
    }

    fn forbidden_count(operation: &str) -> u64 {
        crate::observability::metrics().page_mutation_count(operation, "forbidden")
    }

    #[tokio::test]
    async fn a_batch_fully_suppressed_by_tombstones_is_acknowledged_without_a_fan_out() {
        let state = AppState::for_tests();
        let mut page = state.realtime.subscribe_page(PAGE);
        let mut library = state.realtime.subscribe_library(OWNER);
        let store = FakeStore {
            batch: Mutex::new(Some(Ok(PersistedBatch {
                updated_at: None,
                ..persisted_batch(Vec::new())
            }))),
            ..FakeStore::default()
        };

        let (keep_open, replies) = handle(&state, &store, commit(&["erased"])).await;

        assert!(keep_open);
        assert!(replies.is_empty());
        assert!(drain(&mut page).is_empty());
        assert!(drain(&mut library).is_empty());
    }

    // Leaves the process-wide `sovereign_notes_thumbnail_queue_depth` gauge three higher:
    // the render jobs it spawns are cancelled with the test runtime, so their
    // decrements never run. Only this test moves that gauge in this binary.
    #[tokio::test]
    async fn every_mutation_that_creates_a_thumbnail_job_queues_and_announces_it() {
        let _metrics = METRICS_LOCK.lock().await;
        let metrics = crate::observability::metrics();

        for (name, message) in every_mutation() {
            let state = AppState::for_tests();
            let mut library = state.realtime.subscribe_library(OWNER);
            let store = FakeStore {
                batch: Mutex::new(Some(Ok(PersistedBatch {
                    thumbnail_job_created: true,
                    updated_at: None,
                    ..persisted_batch(vec![fixture_stroke("kept")])
                }))),
                tombstones: Mutex::new(Some(Ok(PersistedTombstones {
                    thumbnail_job_created: true,
                    ..persisted_tombstones()
                }))),
                paper: Mutex::new(Some(Ok(PersistedPaper {
                    revision: 9,
                    thumbnail_job_created: true,
                    updated_at: None,
                    ..persisted_paper(true)
                }))),
                ..FakeStore::default()
            };
            let before = metrics.thumbnail_queue_depth();

            let (keep_open, _) = handle(&state, &store, message).await;

            assert!(keep_open, "{name}");
            // Read before this task yields: the render job dispatch spawned has
            // not run, so neither its `finished` decrement nor its eventual
            // `failed` update (the test pool never connects) can interleave.
            assert_eq!(
                metrics.thumbnail_queue_depth(),
                before + 1,
                "{name} should count its thumbnail job as queued"
            );
            assert_eq!(
                drain(&mut library),
                [LibraryEvent::PageThumbnailUpdated {
                    page_id: PAGE.to_string(),
                    thumbnail: ThumbnailMetadata::Generating { source_seq: 9 },
                }],
                "{name}"
            );
        }
    }

    // ---- what the ink write path says (#417) ---------------------------------
    //
    // These keep the logging sweep from rotting: the realtime store and hub
    // logged nothing before #417, so a commit was visible in Tempo and silent
    // in Loki.

    #[tokio::test]
    async fn a_committed_batch_logs_its_outcome_and_counts_never_its_ink() {
        let (_guard, logs) = crate::observability::log_capture::capture();
        let state = AppState::for_tests();
        let store = FakeStore {
            batch: Mutex::new(Some(Ok(persisted_batch(vec![fixture_stroke("kept")])))),
            ..FakeStore::default()
        };

        handle(&state, &store, commit(&["kept", "erased"])).await;

        let line = logs.only("stroke batch committed");
        assert_eq!(line.level, tracing::Level::INFO);
        assert_eq!(line.field("client_batch_id"), Some("batch_1"));
        // On the line itself: the OTLP bridge does not copy span fields.
        assert_eq!(line.field("page_id"), Some(PAGE));
        assert_eq!(line.field("session_id"), Some(SESSION));
        assert_eq!(line.field("seq"), Some("5"));
        assert_eq!(line.field("revision"), Some("9"));
        assert_eq!(line.field("submitted"), Some("2"));
        assert_eq!(line.field("visible"), Some("1"));
        assert!(
            line.fields.keys().all(|key| !key.contains("point")),
            "no stroke geometry on the line: {:?}",
            line.fields
        );
    }

    #[tokio::test]
    async fn committed_tombstones_and_a_paper_change_log_at_info() {
        let (_guard, logs) = crate::observability::log_capture::capture();
        let state = AppState::for_tests();
        let store = FakeStore {
            tombstones: Mutex::new(Some(Ok(persisted_tombstones()))),
            paper: Mutex::new(Some(Ok(persisted_paper(true)))),
            ..FakeStore::default()
        };

        handle(&state, &store, erase_message()).await;
        handle(&state, &store, set_paper_message()).await;

        let erased = logs.only("tombstones committed");
        assert_eq!(erased.level, tracing::Level::INFO);
        assert_eq!(erased.field("client_mutation_id"), Some("erase_1"));
        assert_eq!(erased.field("tombstoned"), Some("1"));
        assert_eq!(erased.field("page_id"), Some(PAGE));
        let paper = logs.only("paper changed");
        assert_eq!(paper.level, tracing::Level::INFO);
        assert_eq!(paper.field("paper"), Some("ruled-wide"));
        assert_eq!(paper.field("page_id"), Some(PAGE));
    }

    // ---- commit-tombstones --------------------------------------------------

    #[tokio::test]
    async fn commit_tombstones_broadcasts_the_batch_the_store_recorded() {
        let state = AppState::for_tests();
        let mut page = state.realtime.subscribe_page(PAGE);
        let mut library = state.realtime.subscribe_library(OWNER);
        let store = FakeStore {
            tombstones: Mutex::new(Some(Ok(PersistedTombstones {
                revision: 4,
                owner_id: OWNER.to_string(),
                stroke_ids: vec!["s1".to_string()],
                thumbnail_job_created: false,
                updated_at: Some(EDITED_AT.to_string()),
            }))),
            ..FakeStore::default()
        };
        let message = PageClientMessage::CommitTombstones {
            client_mutation_id: "erase_1".to_string(),
            stroke_ids: vec!["s1".to_string(), "s1".to_string()],
        };

        let (keep_open, replies) = handle(&state, &store, message).await;

        assert!(keep_open);
        assert!(replies.is_empty());
        // Dedupe is the store's job: dispatch passes the request through as sent.
        assert_eq!(store.calls(), ["persist_tombstones page_1 erase_1 s1,s1"]);
        assert_eq!(
            drain(&mut page),
            [PageServerMessage::TombstoneBatch(TombstoneBatch {
                revision: 4,
                client_mutation_id: "erase_1".to_string(),
                stroke_ids: vec!["s1".to_string()],
            })]
        );
        assert_eq!(drain(&mut library), [page_updated()]);
    }

    #[tokio::test]
    async fn commit_tombstones_failure_echoes_the_client_mutation_id() {
        let state = AppState::for_tests();
        let store = FakeStore {
            tombstones: Mutex::new(Some(Err(sqlx::Error::RowNotFound.into()))),
            ..FakeStore::default()
        };
        let message = PageClientMessage::CommitTombstones {
            client_mutation_id: "erase_1".to_string(),
            stroke_ids: vec!["s1".to_string()],
        };

        let (keep_open, replies) = handle(&state, &store, message).await;

        assert!(keep_open);
        assert_eq!(
            replies,
            [PageServerMessage::Error {
                code: "tombstone_failed".to_string(),
                message: "could not persist deleted strokes".to_string(),
                client_mutation_id: Some("erase_1".to_string()),
            }]
        );
    }

    // ---- set-paper ----------------------------------------------------------

    #[tokio::test]
    async fn set_paper_to_the_paper_already_in_force_is_acked_directly() {
        let state = AppState::for_tests();
        let mut page = state.realtime.subscribe_page(PAGE);
        let store = FakeStore {
            paper: Mutex::new(Some(Ok(persisted_paper(false)))),
            ..FakeStore::default()
        };

        let (keep_open, replies) = handle(&state, &store, set_paper_message()).await;

        assert!(keep_open);
        assert_eq!(
            replies,
            [PageServerMessage::PaperChanged {
                paper: Paper::RuledWide,
                revision: 3,
            }]
        );
        assert!(drain(&mut page).is_empty(), "a no-op is not fanned out");
        assert_eq!(store.calls(), ["persist_paper page_1 ruled-wide"]);
    }

    #[tokio::test]
    async fn a_real_paper_change_is_broadcast_rather_than_replied() {
        let state = AppState::for_tests();
        let mut page = state.realtime.subscribe_page(PAGE);
        let mut library = state.realtime.subscribe_library(OWNER);
        let store = FakeStore {
            paper: Mutex::new(Some(Ok(persisted_paper(true)))),
            ..FakeStore::default()
        };

        let (keep_open, replies) = handle(&state, &store, set_paper_message()).await;

        assert!(keep_open);
        assert!(
            replies.is_empty(),
            "the sender hears the change through the broadcast"
        );
        assert_eq!(
            drain(&mut page),
            [PageServerMessage::PaperChanged {
                paper: Paper::RuledWide,
                revision: 3,
            }]
        );
        assert_eq!(drain(&mut library), [page_updated()]);
    }

    // ---- subscribe ----------------------------------------------------------

    /// The whole replay is **one** `page-replay` message — surviving ink,
    /// every tombstone batch, and the head `seq` that used to arrive as a
    /// separate `synced` (#323).
    #[tokio::test]
    async fn subscribe_replays_surviving_ink_and_tombstones_in_one_message() {
        let state = AppState::for_tests();
        let tombstones = TombstoneBatch {
            revision: 2,
            client_mutation_id: "erase_1".to_string(),
            stroke_ids: vec!["erased".to_string()],
        };
        let store = FakeStore {
            replay: (
                vec![StrokeBatch {
                    seq: 1,
                    client_batch_id: "batch_1".to_string(),
                    strokes: vec![fixture_stroke("kept"), fixture_stroke("erased")],
                }],
                vec![tombstones.clone()],
            ),
            head_seq: 1,
            ..FakeStore::default()
        };

        let (keep_open, replies) =
            handle(&state, &store, PageClientMessage::Subscribe { from_seq: 0 }).await;

        assert!(keep_open);
        assert_eq!(
            replies,
            [PageServerMessage::PageReplay(PageReplay {
                page_id: PAGE.to_string(),
                last_seq: 1,
                batches: vec![StrokeBatch {
                    seq: 1,
                    client_batch_id: "batch_1".to_string(),
                    strokes: vec![fixture_stroke("kept")],
                }],
                tombstones: vec![tombstones],
            })]
        );
        assert_eq!(
            store.calls(),
            ["load_page_replay page_1 0", "max_seq page_1"]
        );
    }

    /// `realtime.coalesce-replay = false` restores the pre-#323 wire shape, so
    /// the change can be rolled back at runtime rather than by rebuilding. The
    /// ink and the tombstones delivered are identical; only the framing differs.
    #[tokio::test]
    async fn the_flag_off_restores_the_per_message_replay_shape() {
        let mut state = AppState::for_tests();
        state.coalesce_replay = false;
        let tombstones = TombstoneBatch {
            revision: 2,
            client_mutation_id: "erase_1".to_string(),
            stroke_ids: vec!["erased".to_string()],
        };
        let store = FakeStore {
            replay: (
                vec![StrokeBatch {
                    seq: 1,
                    client_batch_id: "batch_1".to_string(),
                    strokes: vec![fixture_stroke("kept"), fixture_stroke("erased")],
                }],
                vec![tombstones.clone()],
            ),
            head_seq: 1,
            ..FakeStore::default()
        };

        let (keep_open, replies) =
            handle(&state, &store, PageClientMessage::Subscribe { from_seq: 0 }).await;

        assert!(keep_open);
        assert_eq!(
            replies,
            [
                PageServerMessage::StrokeBatch(StrokeBatch {
                    seq: 1,
                    client_batch_id: "batch_1".to_string(),
                    strokes: vec![fixture_stroke("kept")],
                }),
                PageServerMessage::TombstoneBatch(tombstones),
                PageServerMessage::Synced { last_seq: 1 },
            ],
            "delete-wins still applied, and `synced` still closes the replay"
        );
    }

    /// Both shapes are counted by the same #324 instrumentation, so the
    /// `frames` histogram is what tells an operator which shape is in force.
    #[tokio::test]
    async fn both_replay_shapes_are_counted_by_the_same_instrumentation() {
        let batches: Vec<StrokeBatch> = (1..=3)
            .map(|seq| StrokeBatch {
                seq,
                client_batch_id: format!("batch_{seq}"),
                strokes: vec![fixture_stroke(&format!("stroke_{seq}"))],
            })
            .collect();
        let store = || FakeStore {
            replay: (batches.clone(), Vec::new()),
            head_seq: 3,
            ..FakeStore::default()
        };

        let mut coalesced: Vec<Frame> = Vec::new();
        assert!(replay_page(&store(), PAGE, &mut coalesced, 0, Instant::now(), true).await);
        let mut per_message: Vec<Frame> = Vec::new();
        assert!(replay_page(&store(), PAGE, &mut per_message, 0, Instant::now(), false).await);

        assert_eq!(text_frames(&coalesced).len(), 1);
        // 3 x stroke-batch + synced — the shape #323 replaced.
        assert_eq!(text_frames(&per_message).len(), 4);
    }

    /// Gap-fill: `from_seq` is passed through to the store untouched, and the
    /// head `seq` the client is told about is the store's, not `from_seq`.
    #[tokio::test]
    async fn subscribe_from_a_seq_asks_the_store_for_only_later_batches() {
        let state = AppState::for_tests();
        let store = FakeStore {
            replay: (
                vec![StrokeBatch {
                    seq: 8,
                    client_batch_id: "batch_8".to_string(),
                    strokes: vec![fixture_stroke("late")],
                }],
                Vec::new(),
            ),
            head_seq: 8,
            ..FakeStore::default()
        };

        let (keep_open, replies) =
            handle(&state, &store, PageClientMessage::Subscribe { from_seq: 7 }).await;

        assert!(keep_open);
        match &replies[..] {
            [PageServerMessage::PageReplay(replay)] => {
                assert_eq!(replay.last_seq, 8);
                assert_eq!(
                    replay
                        .batches
                        .iter()
                        .map(|batch| batch.seq)
                        .collect::<Vec<_>>(),
                    vec![8]
                );
            }
            other => panic!("expected one page-replay, got {other:?}"),
        }
        assert_eq!(
            store.calls(),
            ["load_page_replay page_1 7", "max_seq page_1"]
        );
    }

    /// A reconnecting client may still cache strokes a tombstone deleted, so
    /// tombstones replay even when `from_seq` skips their source batches.
    #[tokio::test]
    async fn subscribe_replays_tombstones_even_when_from_seq_skips_their_batches() {
        let state = AppState::for_tests();
        let tombstones = TombstoneBatch {
            revision: 4,
            client_mutation_id: "erase_1".to_string(),
            stroke_ids: vec!["erased".to_string()],
        };
        let store = FakeStore {
            replay: (Vec::new(), vec![tombstones.clone()]),
            head_seq: 9,
            ..FakeStore::default()
        };

        let (keep_open, replies) =
            handle(&state, &store, PageClientMessage::Subscribe { from_seq: 9 }).await;

        assert!(keep_open);
        assert_eq!(
            replies,
            [PageServerMessage::PageReplay(PageReplay {
                page_id: PAGE.to_string(),
                last_seq: 9,
                batches: Vec::new(),
                tombstones: vec![tombstones],
            })]
        );
    }

    // ---- frame chokepoint ---------------------------------------------------

    // `send_page_frame` is generic over the sink precisely so the chokepoint can
    // be exercised without a socket: a `Vec<Frame>` is a sink that never fails.
    #[tokio::test]
    async fn send_page_frame_records_the_bytes_it_sent() {
        let metrics = crate::observability::metrics();
        let before = metrics.realtime_message_count("page", "welcome");
        let mut sink: Vec<Frame> = Vec::new();
        let welcome = PageServerMessage::Welcome {
            session_id: SESSION.to_string(),
            last_seq: 3,
            paper: Paper::None,
        };

        let bytes = send_page_frame(&mut sink, welcome)
            .await
            .expect("a Vec sink never fails");

        let frames = text_frames(&sink);
        assert_eq!(
            frames,
            [r#"{"type":"welcome","session_id":"session_a","last_seq":3,"paper":"none"}"#]
        );
        assert_eq!(bytes, frames[0].len());
        // No other test in this binary sends `welcome` as a frame, so the delta on the
        // process-wide histogram is exact.
        assert_eq!(
            metrics.realtime_message_count("page", "welcome"),
            before + 1
        );
    }

    /// N stored batches cost **one** frame, whatever N is, and the #324
    /// `frames`/`bytes` instrumentation counts that one frame (#323).
    #[tokio::test]
    async fn a_dense_replay_is_one_frame_whatever_the_batch_count() {
        let batches: Vec<StrokeBatch> = (1..=50)
            .map(|seq| StrokeBatch {
                seq,
                client_batch_id: format!("batch_{seq}"),
                strokes: vec![fixture_stroke(&format!("stroke_{seq}"))],
            })
            .collect();
        let store = FakeStore {
            replay: (batches, Vec::new()),
            head_seq: 50,
            ..FakeStore::default()
        };
        let mut sink: Vec<Frame> = Vec::new();

        assert!(
            replay_page(&store, PAGE, &mut sink, 0, Instant::now(), true).await,
            "a successful replay keeps the socket open"
        );

        let frames = text_frames(&sink);
        assert_eq!(frames.len(), 1, "50 stored batches must cost one frame");
        let payload: serde_json::Value =
            serde_json::from_str(frames[0]).expect("frame should be JSON");
        assert_eq!(payload["type"], "page-replay");
        assert_eq!(payload["last_seq"], 50);
        assert_eq!(
            payload["batches"].as_array().expect("batches array").len(),
            50,
            "every batch still reaches the client"
        );
    }

    /// Delete-wins is applied before the frame is built, so a tombstoned
    /// stroke never reaches the client — and the one frame is what the #324
    /// counters see.
    #[tokio::test]
    async fn the_replay_frame_applies_delete_wins_and_is_counted_once() {
        let batches = vec![
            StrokeBatch {
                seq: 1,
                client_batch_id: "batch_1".to_string(),
                strokes: vec![fixture_stroke("kept"), fixture_stroke("erased")],
            },
            StrokeBatch {
                seq: 2,
                client_batch_id: "batch_2".to_string(),
                strokes: vec![fixture_stroke("later")],
            },
        ];
        let tombstones = vec![TombstoneBatch {
            revision: 3,
            client_mutation_id: "erase_1".to_string(),
            stroke_ids: vec!["erased".to_string()],
        }];

        let replay = build_page_replay(PAGE, 2, batches, tombstones);
        assert_eq!(replay.page_id, PAGE);
        assert_eq!(replay.last_seq, 2);
        let surviving: Vec<&str> = replay
            .batches
            .iter()
            .flat_map(|batch| batch.strokes.iter().map(|stroke| stroke.id.as_str()))
            .collect();
        assert_eq!(
            surviving,
            ["kept", "later"],
            "delete-wins filtering must still drop tombstoned strokes"
        );
        assert_eq!(replay.tombstones.len(), 1);

        let store = FakeStore {
            replay: (replay.batches.clone(), replay.tombstones.clone()),
            head_seq: 2,
            ..FakeStore::default()
        };
        let mut sink: Vec<Frame> = Vec::new();
        assert!(replay_page(&store, PAGE, &mut sink, 0, Instant::now(), true).await);

        let frames = text_frames(&sink);
        assert_eq!(frames.len(), 1);
        assert!(frames[0].contains(r#""id":"kept""#));
        assert!(!frames[0].contains(r#""id":"erased""#));
    }
}
