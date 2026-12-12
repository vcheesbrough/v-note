package link.desync.sovereignnotes.store

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.Stroke
import org.json.JSONArray
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

// One page's confirmed ink as the device holds it: the server's batches in
// server order, the stroke ids it erased, and its replay cursor.
data class CachedInk(
    val batches: List<ConfirmedBatch>,
    val tombstones: Set<String>,
    val lastSeq: Long,
    // The paper the server last confirmed, or null before the first connect.
    val paper: Paper?,
)

data class ConfirmedBatch(
    val seq: Long,
    val clientBatchId: String,
    val strokes: List<Stroke>,
)

// Server-confirmed ink per page (#159), so every page opens offline. Each
// confirmation also acknowledges the outbox entry it answers, in the same
// transaction: an acknowledged edit is always confirmed ink, never neither.
class InkCache internal constructor(
    private val store: LocalStore,
) {
    // Strokes read back out of the store, counted so a test can hold a
    // session that draws nothing to reading none (#666).
    private val strokesUnpacked = AtomicLong()
    internal val strokesRead: Long get() = strokesUnpacked.get()

    // Where ink an older version stored as text is packed (#666): one thread,
    // so two reads of a page never pack it against each other.
    private val repacking: Executor =
        Executors.newSingleThreadExecutor { task -> Thread(task, "sovereign-notes-ink-repack").apply { isDaemon = true } }

    // The page's confirmed ink. Without [strokes] every batch comes back
    // empty: its id and place are read and its ink is not (#666), which is all
    // a session with no screen needs, and costs the same however much ink the
    // page holds.
    fun load(
        pageId: String,
        strokes: Boolean = true,
    ): CachedInk {
        val db = store.db
        val batches = if (strokes) readBatches(pageId) else readBatchIds(pageId)
        val tombstones =
            db.rawQuery("SELECT stroke_id FROM $TOMBSTONES WHERE page_id = ?", arrayOf(pageId)).use {
                buildSet { while (it.moveToNext()) add(it.getString(0)) }
            }
        return db.rawQuery("SELECT last_seq, paper FROM $PAGE_INK WHERE page_id = ?", arrayOf(pageId)).use { cursor ->
            val found = cursor.moveToFirst()
            CachedInk(
                batches = batches,
                tombstones = tombstones,
                lastSeq = if (found) cursor.getLong(0) else 0,
                paper = if (found && !cursor.isNull(1)) Paper.fromWire(cursor.getString(1)) else null,
            )
        }
    }

    private fun readBatchIds(pageId: String): List<ConfirmedBatch> =
        store.db.rawQuery("SELECT seq, client_batch_id FROM $BATCHES WHERE page_id = ? ORDER BY seq", arrayOf(pageId)).use {
            buildList { while (it.moveToNext()) add(ConfirmedBatch(it.getLong(0), it.getString(1), emptyList())) }
        }

    // Batches stored before #666 are JSON text. They are read as they are,
    // and packed afterwards, off the caller's thread ([repack]): the page
    // pays for that parse once more, the first time it is opened, and for
    // nothing else while it waits to be drawn.
    private fun readBatches(pageId: String): List<ConfirmedBatch> {
        val asText = mutableListOf<ConfirmedBatch>()
        val batches =
            store.db.rawQuery("SELECT seq, client_batch_id, strokes FROM $BATCHES WHERE page_id = ? ORDER BY seq", arrayOf(pageId)).use {
                buildList {
                    while (it.moveToNext()) {
                        val packed = it.getType(2) == Cursor.FIELD_TYPE_BLOB
                        val strokes = if (packed) unpackStrokes(it.getBlob(2)) else JSONArray(it.getString(2)).toStrokes()
                        strokesUnpacked.addAndGet(strokes.size.toLong())
                        val batch = ConfirmedBatch(it.getLong(0), it.getString(1), strokes)
                        if (!packed) asText += batch
                        add(batch)
                    }
                }
            }
        if (asText.isNotEmpty()) repacking.execute { repack(store, pageId, asText) }
        return batches
    }

    // A batch the server holds — this device's echo, a replayed one, or
    // another device's — and the outbox entry it acknowledges, if ours.
    fun confirmBatch(
        pageId: String,
        batch: ConfirmedBatch,
    ) {
        store.transaction { db ->
            val values =
                ContentValues().apply {
                    put("page_id", pageId)
                    put("client_batch_id", batch.clientBatchId)
                    put("seq", batch.seq)
                    put("strokes", packStrokes(batch.strokes))
                }
            db.insertWithOnConflict(BATCHES, null, values, SQLiteDatabase.CONFLICT_IGNORE)
            advance(db, pageId, batch.seq)
            store.outbox.acknowledge(batch.clientBatchId)
        }
    }

    // Stroke ids the server erased, and the erase entry it acknowledges.
    fun confirmTombstones(
        pageId: String,
        clientMutationId: String,
        strokeIds: Collection<String>,
    ) {
        store.transaction { db ->
            strokeIds.forEach { strokeId ->
                val values =
                    ContentValues().apply {
                        put("page_id", pageId)
                        put("stroke_id", strokeId)
                    }
                db.insertWithOnConflict(TOMBSTONES, null, values, SQLiteDatabase.CONFLICT_IGNORE)
            }
            store.outbox.acknowledge(clientMutationId)
        }
    }

    // The paper in force on the server. [acknowledged] are the paper entries
    // it answers: last arrival wins, so the change now in force settles every
    // earlier one this device made too.
    fun confirmPaper(
        pageId: String,
        paper: Paper,
        acknowledged: Collection<String> = emptyList(),
    ) {
        store.transaction { db ->
            ensureRow(db, pageId)
            db.update(PAGE_INK, ContentValues().apply { put("paper", paper.wireValue) }, "page_id = ?", arrayOf(pageId))
            acknowledged.forEach(store.outbox::acknowledge)
        }
    }

    fun advance(
        pageId: String,
        seq: Long,
    ) {
        store.transaction { db -> advance(db, pageId, seq) }
    }

    // The page was permanently deleted: its confirmed ink goes with it. Any
    // outbox entries stay owed, and are offered as a new page (#651).
    fun forget(pageId: String) {
        store.transaction { db ->
            listOf(BATCHES, TOMBSTONES, PAGE_INK).forEach { table -> db.delete(table, "page_id = ?", arrayOf(pageId)) }
        }
    }

    private fun advance(
        db: SQLiteDatabase,
        pageId: String,
        seq: Long,
    ) {
        ensureRow(db, pageId)
        db.execSQL("UPDATE $PAGE_INK SET last_seq = MAX(last_seq, ?) WHERE page_id = ?", arrayOf<Any>(seq, pageId))
    }

    private fun ensureRow(
        db: SQLiteDatabase,
        pageId: String,
    ) {
        db.insertWithOnConflict(PAGE_INK, null, ContentValues().apply { put("page_id", pageId) }, SQLiteDatabase.CONFLICT_IGNORE)
    }
}

// Stores [batches] again, packed (#666). A few at a time: SQLite takes one
// writer, so a stroke drawn meanwhile waits for one short transaction, not
// for the whole page. A confirmed batch never changes, so what was read is
// still what is stored; a page forgotten meanwhile has no rows left to update.
private fun repack(
    store: LocalStore,
    pageId: String,
    batches: List<ConfirmedBatch>,
) {
    batches.chunked(REPACK_CHUNK).forEach { chunk ->
        store.transaction { db ->
            chunk.forEach { batch ->
                db.update(
                    BATCHES,
                    ContentValues().apply { put("strokes", packStrokes(batch.strokes)) },
                    "page_id = ? AND client_batch_id = ?",
                    arrayOf(pageId, batch.clientBatchId),
                )
            }
        }
    }
}

private const val REPACK_CHUNK = 100
