package link.desync.sovereignnotes.store

import android.content.ContentValues
import android.database.Cursor
import link.desync.sovereignnotes.api.codec.decodeStroke
import link.desync.sovereignnotes.api.codec.encodeStroke
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.Stroke
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

// What an outbox entry asks the server to do.
enum class OpKind(
    internal val wire: String,
) {
    CreatePage("create_page"),
    CommitBatch("commit_batch"),
    Erase("erase"),
    SetPaper("set_paper"),
    ;

    internal companion object {
        fun of(wire: String): OpKind = entries.first { it.wire == wire }
    }
}

// Where an entry is on its way to the server (#159). `Pending` was never
// sent; `Sent` went out on a socket that may have dropped before the answer.
// Both are replayed until `Acknowledged`, which the server's own echo sets.
// There is no other way out (#651): no failure, whatever it is, ends an
// entry — it stays owed and is retried until the server takes it.
enum class OpState(
    internal val wire: String,
) {
    Pending("pending"),
    Sent("sent"),
    Acknowledged("acknowledged"),
    ;

    internal companion object {
        fun of(wire: String): OpState = entries.first { it.wire == wire }
    }
}

data class OutboxOp(
    val position: Long,
    val opId: String,
    val pageId: String,
    val kind: OpKind,
    val state: OpState,
    internal val payload: JSONObject,
) {
    val strokes: List<Stroke>
        get() = payload.optJSONArray("strokes").toStrokes()

    val strokeIds: List<String>
        get() = payload.optJSONArray("stroke_ids").toStrings()

    val paper: Paper
        get() = Paper.fromWire(payload.optString("paper").ifBlank { null }) ?: Paper.None

    val title: String
        get() = payload.optString("title")
}

// The durable outbox (#159): every edit is written here, in one transaction,
// before the canvas reports it accepted, and stays until the server
// acknowledges it. A process kill, a reboot or a week offline loses nothing.
class SyncOutbox internal constructor(
    private val store: LocalStore,
) {
    // One edit, made on [pageId] under its immutable id, and the page's
    // last-updated time moved to now with it (#657).
    fun enqueue(
        pageId: String,
        edit: Edit,
    ): OutboxOp =
        store.transaction {
            val op =
                when (edit) {
                    is Edit.Batch -> {
                        val payload = JSONObject().put("strokes", edit.strokes.toJson())
                        insert(pageId, OpKind.CommitBatch, edit.clientBatchId, payload)
                    }
                    is Edit.Erase -> {
                        val payload = JSONObject().put("stroke_ids", JSONArray(edit.strokeIds.toList()))
                        insert(pageId, OpKind.Erase, edit.clientMutationId, payload)
                    }
                    is Edit.SetPaper -> {
                        val payload = JSONObject().put("paper", edit.paper.wireValue)
                        insert(pageId, OpKind.SetPaper, edit.clientMutationId, payload)
                    }
                }
            touchPage(pageId, Instant.now().toString())
            op
        }

    // A page made on this device: the page row and its create, together. The
    // page's own id is the create's idempotency key on the server.
    fun createPage(page: PageSummary) {
        store.transaction {
            store.library.insertLocal(page)
            insert(page.id, OpKind.CreatePage, page.id, JSONObject().put("title", page.title).put("paper", page.paper.wireValue))
        }
    }

    fun markSent(opId: String) = setState(opId, OpState.Sent)

    // The server's answer for this entry arrived. [InkCache] calls this inside
    // the transaction that stores the confirmed ink, so the two never part.
    fun acknowledge(opId: String) = setState(opId, OpState.Acknowledged)

    // The user kept a permanently deleted page's edits as a new page: the
    // entries the deleted page still owed, which can never land, go.
    fun discardPage(pageId: String) {
        store.transaction { db -> db.delete(OUTBOX, "page_id = ? AND state <> ?", arrayOf(pageId, OpState.Acknowledged.wire)) }
    }

    // Acknowledged rows have done their job; kept only until the next start so
    // their final state is inspectable meanwhile.
    fun pruneAcknowledged() {
        store.transaction { db -> db.delete(OUTBOX, "state = ?", arrayOf(OpState.Acknowledged.wire)) }
    }

    private fun insert(
        pageId: String,
        kind: OpKind,
        opId: String,
        payload: JSONObject,
    ): OutboxOp =
        store.transaction { db ->
            val values =
                ContentValues().apply {
                    put("op_id", opId)
                    put("page_id", pageId)
                    put("kind", kind.wire)
                    put("payload", payload.toString())
                    put("state", OpState.Pending.wire)
                }
            val position = db.insertOrThrow(OUTBOX, null, values)
            OutboxOp(position, opId, pageId, kind, OpState.Pending, payload)
        }

    // The page was updated [at] now, by an edit made here (#657), so its
    // last-updated time in the device's copy says so offline too. It never
    // moves back, whatever this device's clock says. The server's own time
    // replaces it the next time the library is written from the server
    // ([LibraryCache.write] takes the server's row as it is): the server's wins.
    //
    // `ink_synced_at` moves with it when the page's ink was current: this
    // device's own edit is not a change made elsewhere, and must not make the
    // page look stale ([LibraryCache.staleInk]). A page already stale stays
    // stale. Once the server's time arrives the two differ again, and the
    // page's ink is caught up once, as after any edit the server stamps.
    private fun touchPage(
        pageId: String,
        at: String,
    ) {
        store.db.execSQL(
            "UPDATE $PAGES SET ink_synced_at = CASE WHEN ink_synced_at = updated_at THEN ? ELSE ink_synced_at END, " +
                "updated_at = ? WHERE id = ? AND updated_at < ?",
            arrayOf<Any>(at, at, pageId, at),
        )
    }

    private fun setState(
        opId: String,
        state: OpState,
    ) {
        store.transaction { db ->
            // Never moves an entry out of its final state: a resend of an
            // acknowledged one is ignored.
            db.update(
                OUTBOX,
                ContentValues().apply { put("state", state.wire) },
                "op_id = ? AND state IN (?, ?)",
                arrayOf(opId, OpState.Pending.wire, OpState.Sent.wire),
            )
        }
    }

    // The read side, split from the writes so each stays one concern.
    val read = OutboxQueries(store)
}

// The edits a page can make, each under the id the server is idempotent on.
sealed interface Edit {
    data class Batch(
        val clientBatchId: String,
        val strokes: List<Stroke>,
    ) : Edit

    data class Erase(
        val clientMutationId: String,
        val strokeIds: Collection<String>,
    ) : Edit

    data class SetPaper(
        val clientMutationId: String,
        val paper: Paper,
    ) : Edit
}

// What the outbox holds: per page, and overall.
class OutboxQueries internal constructor(
    private val store: LocalStore,
) {
    // Entries read back in full, each payload parsed: the cost that must stay
    // off the per-stroke path (#665). Counted so a test can hold it there.
    private val entriesParsed = AtomicLong()
    internal val entriesRead: Long get() = entriesParsed.get()

    // Unacknowledged entries for one page, in the order they were made.
    fun forPage(pageId: String): List<OutboxOp> = query("page_id = ? AND state <> ?", arrayOf(pageId, OpState.Acknowledged.wire))

    // The next [limit] of one page's unacknowledged edits for its channel —
    // no create — made after outbox [position]: a backlog read back a few
    // entries at a time, so no one read holds the main thread (#673).
    fun forPageAfter(
        pageId: String,
        position: Long,
        limit: Int,
    ): List<OutboxOp> =
        query(
            "page_id = ? AND state <> ? AND kind <> ? AND position > ?",
            arrayOf(pageId, OpState.Acknowledged.wire, OpKind.CreatePage.wire, position.toString()),
            limit,
        )

    fun pendingCreates(): List<OutboxOp> =
        query("kind = ? AND state IN (?, ?)", arrayOf(OpKind.CreatePage.wire, OpState.Pending.wire, OpState.Sent.wire))

    // The pages with edits still to replay, oldest first.
    fun pagesWithWork(): List<String> =
        store.db
            .rawQuery(
                "SELECT page_id FROM $OUTBOX WHERE state IN (?, ?) AND kind <> ? GROUP BY page_id ORDER BY MIN(position)",
                arrayOf(OpState.Pending.wire, OpState.Sent.wire, OpKind.CreatePage.wire),
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    // Edits made here the server has not yet acknowledged — what the status
    // icon counts, and what a different identity signing in would delete.
    fun unsyncedCount(): Int =
        store.db
            .rawQuery(
                "SELECT COUNT(*) FROM $OUTBOX WHERE state <> ?",
                arrayOf(OpState.Acknowledged.wire),
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }

    private fun query(
        where: String,
        args: Array<String>,
        limit: Int? = null,
    ): List<OutboxOp> =
        store.db
            .rawQuery(
                "SELECT position, op_id, page_id, kind, state, payload FROM $OUTBOX " +
                    "WHERE $where ORDER BY position" + (limit?.let { " LIMIT $it" } ?: ""),
                args,
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toOp()) } }

    private fun Cursor.toOp(): OutboxOp =
        OutboxOp(
            position = getLong(0),
            opId = getString(1),
            pageId = getString(2),
            kind = OpKind.of(getString(3)),
            state = OpState.of(getString(4)),
            payload = JSONObject(getString(5)),
        ).also { entriesParsed.incrementAndGet() }
}

internal fun List<Stroke>.toJson(): JSONArray = JSONArray().also { array -> forEach { array.put(encodeStroke(it)) } }

internal fun JSONArray?.toStrokes(): List<Stroke> =
    if (this == null) emptyList() else List(length()) { index -> decodeStroke(getJSONObject(index)) }

private fun JSONArray?.toStrings(): List<String> = if (this == null) emptyList() else List(length()) { index -> getString(index) }
