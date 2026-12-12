package link.desync.sovereignnotes

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.ink.PageInkSession
import link.desync.sovereignnotes.ink.SessionSync
import link.desync.sovereignnotes.ink.renderedInk
import link.desync.sovereignnotes.model.SOLID_ROUND_PRESSURE_STYLE_VERSION
import link.desync.sovereignnotes.model.SolidRoundParameters
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.model.StrokeStyle
import link.desync.sovereignnotes.store.BATCHES
import link.desync.sovereignnotes.store.LocalStore
import link.desync.sovereignnotes.store.toJson
import link.desync.sovereignnotes.store.unpackStrokes
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Measurement fixture for card #666 — **not** part of the test suite.
 *
 * Times what opening and closing a page costs as its ink grows, entirely on
 * the device: it seeds a private store with a page of `strokes` strokes of
 * `points` points each and never touches the network or the app's own data.
 *
 * ```
 * adb shell am instrument -r -w \
 *   -e class link.desync.sovereignnotes.ManyStrokesMeasurement \
 *   -e strokes 2000 -e points 40 \
 *   link.desync.sovereignnotes.dev.test/link.desync.sovereignnotes.SovereignNotesTestRunner
 * ```
 *
 * Every figure is in milliseconds, the median of [RUNS] runs after one
 * warm-up — except the first open of ink stored as text, which happens once —
 * and is reported as instrumentation status and to logcat under `ManyStrokes`.
 */
@MeasurementFixture
@RunWith(AndroidJUnit4::class)
class ManyStrokesMeasurement {
    @Test
    fun openAndClose() {
        val arguments = InstrumentationRegistry.getArguments()
        val strokeCount = arguments.getString("strokes")?.toIntOrNull()
        assumeTrue("measurement fixture — pass `-e strokes <n>` to run it", strokeCount != null)
        val pointCount = arguments.getString("points")?.toIntOrNull() ?: DEFAULT_POINTS
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(DB_NAME)
        val store = LocalStore(context, DB_NAME)
        try {
            val results = linkedMapOf<String, Long>()
            // Ink as versions before #666 stored it, JSON text: its first
            // read parses it, and it is packed in the background afterwards.
            seedAsText(store, strokeCount!!, pointCount)
            val textBytes = storedBytes(store)
            results["first_open_of_text_ink"] = once { store.ink.load(PAGE_ID) }
            results["packing_in_background"] = once { while (textRows(store) > 0) Thread.sleep(PACKING_POLL_MS) }

            // Where the time goes in reading a page's ink back from then on.
            val rows = mutableListOf<ByteArray>()
            results["sql_read"] = median { rows.clear().also { rows += readRows(store) } }
            val strokes = mutableListOf<Stroke>()
            results["unpack"] = median { strokes.clear().also { rows.forEach { strokes += unpackStrokes(it) } } }
            results["ink_load"] = median { store.ink.load(PAGE_ID) }
            results["geometry"] = median { strokes.forEach { renderedInk(it) } }

            // What the main thread is held for: opening the page, and the
            // background session the sync engine starts for it on close.
            val tokenStore = TokenStore(context)
            val apiClient =
                OkHttpApiClient(UNREACHABLE, tokenStore, AuthRepository(context, AuthConfig.fromBuildConfig(), tokenStore))
            results["open_main_thread"] = median { connectOnMain(apiClient, store, headless = false) }
            results["close_main_thread"] = median { connectOnMain(apiClient, store, headless = true) }
            apiClient.shutdown()

            val status = Bundle()
            results.forEach { (name, ms) ->
                Log.i(TAG, "strokes=$strokeCount points=$pointCount $name=${ms}ms")
                status.putString("${name}_ms", ms.toString())
            }
            status.putString("page", "strokes=$strokeCount points=$pointCount text_bytes=$textBytes packed_bytes=${storedBytes(store)}")
            InstrumentationRegistry.getInstrumentation().sendStatus(0, status)
        } finally {
            store.db.close()
            context.deleteDatabase(DB_NAME)
        }
    }

    private fun connectOnMain(
        apiClient: OkHttpApiClient,
        store: LocalStore,
        headless: Boolean,
    ) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val session =
                PageInkSession(apiClient, PAGE_ID, CoroutineScope(Dispatchers.Main), sync = SessionSync(store, headless = headless))
            session.connect()
            session.disconnect()
        }
    }

    private fun readRows(store: LocalStore): List<ByteArray> =
        store.db.rawQuery("SELECT strokes FROM $BATCHES WHERE page_id = ? ORDER BY seq", arrayOf(PAGE_ID)).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getBlob(0)) }
        }

    private fun storedBytes(store: LocalStore): Long =
        store.db.rawQuery("SELECT SUM(LENGTH(strokes)) FROM $BATCHES WHERE page_id = ?", arrayOf(PAGE_ID)).use { cursor ->
            cursor.moveToFirst()
            cursor.getLong(0)
        }

    private fun textRows(store: LocalStore): Long =
        store.db.rawQuery("SELECT COUNT(*) FROM $BATCHES WHERE typeof(strokes) <> 'blob'", null).use { cursor ->
            cursor.moveToFirst()
            cursor.getLong(0)
        }

    private fun once(block: () -> Unit): Long {
        val startedAt = SystemClock.elapsedRealtimeNanos()
        block()
        return (SystemClock.elapsedRealtimeNanos() - startedAt) / NANOS_PER_MS
    }

    private fun median(block: () -> Unit): Long {
        block()
        return List(RUNS) { once(block) }.sorted()[RUNS / 2]
    }

    // One stroke per batch, as the app commits them.
    private fun seedAsText(
        store: LocalStore,
        strokes: Int,
        points: Int,
    ) {
        val random = Random(SEED)
        store.transaction { db ->
            repeat(strokes) { index ->
                db.execSQL(
                    "INSERT INTO $BATCHES (page_id, client_batch_id, seq, strokes) VALUES (?, ?, ?, ?)",
                    arrayOf<Any>(PAGE_ID, "seed_$index", index + 1L, listOf(scribble(index, points, random)).toJson().toString()),
                )
            }
        }
    }

    // Coordinates and pressure with a stylus's precision, not round numbers:
    // the stored text, and so the parse, is as long as real ink's.
    private fun scribble(
        index: Int,
        points: Int,
        random: Random,
    ): Stroke {
        val originX = (index % COLUMNS) * CELL + random.nextDouble(-6.0, 6.0)
        val originY = (index / COLUMNS) * CELL + random.nextDouble(-6.0, 6.0)
        val phase = random.nextDouble(0.0, 6.28)
        return Stroke(
            points =
                (0 until points).map { step ->
                    val t = step.toDouble() / (points - 1)
                    StrokePoint(
                        x = originX + t * CELL * 0.9,
                        y = originY + sin(phase + t * 9.0) * CELL * 0.3 + cos(t * 4.0) * 3.0,
                        t = (step * 6).toLong(),
                        pressure = 0.25 + 0.7 * (0.5 + 0.5 * sin(phase + t * 5.0)),
                    )
                },
            style =
                StrokeStyle(
                    styleVersion = SOLID_ROUND_PRESSURE_STYLE_VERSION,
                    parameters = SolidRoundParameters(color = "#1565C0", width = 2.0 + (index % 5)),
                ),
        )
    }

    private companion object {
        const val TAG = "ManyStrokes"
        const val DB_NAME = "many-strokes-measurement.db"
        const val PAGE_ID = "page_measured"
        const val UNREACHABLE = "http://127.0.0.1:1"
        const val DEFAULT_POINTS = 40
        const val RUNS = 5
        const val PACKING_POLL_MS = 10L
        const val NANOS_PER_MS = 1_000_000L
        const val COLUMNS = 24
        const val CELL = 90.0
        const val SEED = 666L
    }
}
