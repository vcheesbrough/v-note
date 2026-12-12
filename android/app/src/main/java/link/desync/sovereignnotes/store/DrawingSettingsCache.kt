package link.desync.sovereignnotes.store

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import link.desync.sovereignnotes.api.codec.decodeDrawingSettings
import link.desync.sovereignnotes.api.codec.decodeDrawingSettingsUpdate
import link.desync.sovereignnotes.api.codec.encodeDrawingSettings
import link.desync.sovereignnotes.api.codec.encodeDrawingSettingsUpdate
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.DrawingSettings
import link.desync.sovereignnotes.model.DrawingSettingsUpdate
import link.desync.sovereignnotes.model.PEN_TOOL_ID
import link.desync.sovereignnotes.model.StrokeStyle
import link.desync.sovereignnotes.model.ToolPreset
import org.json.JSONObject
import java.util.UUID

// Where [DrawingSettingsCache] keeps its values: the store's key-value table
// on the device, a map in the JVM unit tests.
internal interface KeyValues {
    fun read(key: String): String?

    // A null [value] removes the key.
    fun write(
        key: String,
        value: String?,
    )

    // Every write [block] makes lands, or none does.
    fun <T> transaction(block: () -> T): T
}

// The device's copy of the user's drawing settings (#260), and the change
// made here that the server has not yet answered for. The server's copy is
// the canonical one; this is its cache, so the settings are there offline and
// before the first answer, plus one pending update.
//
// What the app draws with is [current]: the server's last snapshot with the
// pending update laid over it. A change is applied here at once and never
// waits for the server; however many are made before the server answers,
// they are one update — the settings changed and their latest values — under
// a counter that goes up with each, which is what lets the server drop a
// retry or a late duplicate.
//
// Kept in the local store, so a different identity signing in starts from
// nothing (`LocalStore.resetAll`), and clearing the app's data loses only
// the cache: the next fetch brings the settings back.
class DrawingSettingsCache internal constructor(
    private val values: KeyValues,
    private val newClientId: () -> String = { UUID.randomUUID().toString() },
) {
    fun current(): DrawingSettings {
        val confirmed = confirmed()
        return pending()?.let(confirmed::with) ?: confirmed
    }

    // The update still owed to the server, if any.
    fun pending(): DrawingSettingsUpdate? = values.read(KEY_PENDING)?.let { decodeDrawingSettingsUpdate(JSONObject(it)) }

    // A change made on this device: applied here now, owed to the server.
    fun change(
        pen: StrokeStyle? = null,
        newPagePaper: Paper? = null,
    ) {
        if (pen == null && newPagePaper == null) return
        values.transaction {
            val owed = pending()
            val seq = (values.read(KEY_CLIENT_SEQ)?.toLongOrNull() ?: 0L) + 1
            val update =
                DrawingSettingsUpdate(
                    clientId = clientId(),
                    clientSeq = seq,
                    tools = pen?.let { listOf(ToolPreset(PEN_TOOL_ID, it)) } ?: owed?.tools.orEmpty(),
                    newPagePaper = newPagePaper ?: owed?.newPagePaper,
                )
            values.write(KEY_CLIENT_SEQ, seq.toString())
            values.write(KEY_PENDING, encodeDrawingSettingsUpdate(update).toString())
        }
    }

    // The settings as the server has them — an answer, or an event from
    // another device. Kept only when newer than what is held: an answer or an
    // event that arrives late never puts an older value back. True when kept.
    fun accept(settings: DrawingSettings): Boolean =
        values.transaction {
            val held = values.read(KEY_CONFIRMED)
            if (held != null && settings.revision <= decodeDrawingSettings(JSONObject(held)).revision) {
                false
            } else {
                values.write(KEY_CONFIRMED, encodeDrawingSettings(settings).toString())
                true
            }
        }

    // The server answered for the update numbered [clientSeq] — it applied
    // it, already had it, or refused it. Either way it is owed no longer. A
    // change made since has a higher number and stays owed.
    fun settle(clientSeq: Long) {
        values.transaction {
            if (pending()?.clientSeq == clientSeq) values.write(KEY_PENDING, null)
        }
    }

    private fun confirmed(): DrawingSettings =
        values.read(KEY_CONFIRMED)?.let { decodeDrawingSettings(JSONObject(it)) } ?: DrawingSettings()

    // This install's id, minted once. The server only ever compares it.
    private fun clientId(): String = values.read(KEY_CLIENT_ID) ?: newClientId().also { values.write(KEY_CLIENT_ID, it) }

    private companion object {
        const val KEY_CONFIRMED = "settings.drawing.confirmed"
        const val KEY_PENDING = "settings.drawing.pending"
        const val KEY_CLIENT_ID = "settings.client_id"
        const val KEY_CLIENT_SEQ = "settings.client_seq"
    }
}

// [KeyValues] in the local store's key-value table.
internal class StoredKeyValues(
    private val store: LocalStore,
) : KeyValues {
    override fun read(key: String): String? =
        store.db.rawQuery("SELECT value FROM $META WHERE key = ?", arrayOf(key)).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }

    override fun write(
        key: String,
        value: String?,
    ) {
        if (value == null) {
            store.db.delete(META, "key = ?", arrayOf(key))
            return
        }
        val row =
            ContentValues().apply {
                put("key", key)
                put("value", value)
            }
        store.db.insertWithOnConflict(META, null, row, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun <T> transaction(block: () -> T): T = store.transaction { block() }
}
