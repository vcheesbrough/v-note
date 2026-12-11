package link.desync.vnote

import android.content.res.Configuration
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.vnote.api.ApiClient
import link.desync.vnote.api.OkHttpApiClient
import link.desync.vnote.auth.TokenStore
import link.desync.vnote.ink.DrawingToolPreferences
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * #687: turning the device keeps the user where they were. The activity
 * handles the rotation in place, so the open page, its view (zoom and pan,
 * anchored at the canvas's top-left), the selected tool and the page channel
 * all carry on, and the library and bin screens stay put. A gesture the
 * rotation interrupts is dropped whole, leaving nothing on screen.
 *
 * Every test turns the real device ([DeviceRotation]): a recreated activity
 * would pass none of them.
 */
@RunWith(AndroidJUnit4::class)
class RotateOpenPageInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private lateinit var apiClient: ApiClient
    private val seedDelivered = CountDownLatch(1)
    private val pageChannelOpens = AtomicInteger()
    private val mutations = LinkedBlockingQueue<JSONObject>()

    // When set, the server reports the page as binned on another device.
    private val pageBinned = AtomicBoolean(false)

    private val rotation = DeviceRotation()

    private val environmentRule =
        object : ExternalResource() {
            override fun before() {
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                DrawingToolPreferences.clear(context)
                server = MockWebServer()
                server.dispatcher = dispatcher()
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                val baseUrl = server.url("/").toString().removeSuffix("/")
                tokenStore = TokenStore(context)
                tokenStore.clear()
                tokenStore.saveTokens(
                    accessToken = "access-token",
                    refreshToken = "refresh-token",
                    accessTokenExpiryEpochSeconds = System.currentTimeMillis() / 1000 + 3600,
                )
                MainActivity.apiClientFactory = { store, authRepository ->
                    OkHttpApiClient(baseUrl, store, authRepository).also { apiClient = it }
                }
            }

            override fun after() {
                MainActivity.apiClientFactory = null
                if (::apiClient.isInitialized) apiClient.shutdown()
                if (::tokenStore.isInitialized) tokenStore.clear()
                DrawingToolPreferences.clear(InstrumentationRegistry.getInstrumentation().targetContext)
                if (::server.isInitialized) server.close()
            }
        }

    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule =
        RuleChain
            .outerRule(SnapshotThreadGuard())
            .around(rotation)
            .around(environmentRule)
            .around(composeRule)

    // While the activity is still here to say when it has turned: see [DeviceRotation].
    @After
    fun turnBackToPortrait() {
        if (composeRule.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            turn(landscape = false)
        }
    }

    @Test
    fun rotatingAnOpenPageKeepsThePageItsViewAndItsTool() {
        openPage()
        pinchZoom()
        composeRule.onNodeWithTag("eraser-tool").performClick().assertIsSelected()
        val portrait = viewOf(captureInk())
        assertTrue("the pinch zoomed in: $portrait", portrait.strokeGap > SEED_GAP * 1.3f)
        // The sync engine's background session opened one too, at start.
        val channelOpens = pageChannelOpens.get()
        val activity = composeRule.activity

        turn(landscape = true)

        assertSame("the activity was not recreated", activity, composeRule.activity)
        composeRule.onNodeWithTag("page-title").assertIsDisplayed()
        composeRule.onNodeWithTag("eraser-tool").assertIsSelected()
        assertEquals("the page channel was not reopened", channelOpens, pageChannelOpens.get())
        assertCanvasFillsTheWindow()
        assertSameView("landscape", portrait, viewOf(captureInk()))

        // Past the portrait canvas's right edge: only a canvas that grew can take it.
        composeRule.onNodeWithTag("drawing-tool").performClick().assertIsSelected()
        val downTime = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_DOWN, listOf(pen(LANDSCAPE_STROKE_X)), downTime, InputDevice.SOURCE_STYLUS)
        for (x in LANDSCAPE_STROKE_X.toInt()..(LANDSCAPE_STROKE_X + STROKE_LENGTH).toInt() step 30) {
            inject(MotionEvent.ACTION_MOVE, listOf(pen(x.toFloat())), downTime, InputDevice.SOURCE_STYLUS)
        }
        inject(MotionEvent.ACTION_UP, listOf(pen(LANDSCAPE_STROKE_X + STROKE_LENGTH)), downTime, InputDevice.SOURCE_STYLUS)
        assertNotNull("the stroke made after rotating is saved", awaitMutation("commit-batch"))
        val drawn = composeRule.awaitInkPixels { hasInkAt(it, (LANDSCAPE_STROKE_X + STROKE_LENGTH / 2).toInt(), LIVE_Y.toInt()) }
        assertTrue("and shown", hasInkAt(drawn, (LANDSCAPE_STROKE_X + STROKE_LENGTH / 2).toInt(), LIVE_Y.toInt()))

        turn(landscape = false)

        assertSame("the activity was not recreated", activity, composeRule.activity)
        composeRule.onNodeWithTag("page-title").assertIsDisplayed()
        assertEquals("the page channel was not reopened", channelOpens, pageChannelOpens.get())
        assertCanvasFillsTheWindow()
        assertSameView("back in portrait", portrait, viewOf(captureInk()))
    }

    // The open page's furniture in landscape: the top bar's controls, both
    // palettes, the binned-page notice and the version watermark.
    @Test
    fun theOpenPagesControlsFitInLandscape() {
        pageBinned.set(true)
        openPage()
        awaitTag("page-binned-notice")

        turn(landscape = true)

        composeRule.onNodeWithContentDescription("Back to library").assertIsDisplayed()
        for (tag in listOf("page-title", "paper-tool", "drawing-tool", "eraser-tool", "page-binned-notice", "version-watermark")) {
            composeRule.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed()
        }
        composeRule.onNodeWithTag("drawing-tool").performClick()
        composeRule.onNodeWithTag("tool-palette").assertIsDisplayed()
        composeRule.onNodeWithTag("paper-tool").performClick()
        composeRule.onNodeWithTag("paper-palette").assertIsDisplayed()
    }

    @Test
    fun aRotationMidStrokeDropsTheStrokeAndTheNextOneIsSaved() {
        openPage()
        val downTime = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_DOWN, listOf(pen(240f)), downTime, InputDevice.SOURCE_STYLUS)
        for (x in 260..340 step 20) inject(MotionEvent.ACTION_MOVE, listOf(pen(x.toFloat())), downTime, InputDevice.SOURCE_STYLUS)
        composeRule.awaitInkPixels { hasInkAt(it, 300, LIVE_Y.toInt()) }

        turn(landscape = true)

        val cleared = composeRule.awaitInkPixels { !hasInkAt(it, 300, LIVE_Y.toInt()) }
        assertTrue("no live stroke is left on screen", !hasInkAt(cleared, 300, LIVE_Y.toInt()))
        // The rest of the interrupted stream, wherever it lands, draws nothing.
        inject(MotionEvent.ACTION_MOVE, listOf(pen(440f)), downTime, InputDevice.SOURCE_STYLUS)
        inject(MotionEvent.ACTION_UP, listOf(pen(440f)), downTime, InputDevice.SOURCE_STYLUS)
        assertNull("the interrupted stroke is not saved", awaitMutation("commit-batch", SETTLE_MILLIS))

        assertNextStrokeIsSaved()
    }

    @Test
    fun aRotationMidEraseLeavesNoEraserCursor() {
        openPage()
        composeRule.onNodeWithTag("eraser-tool").performClick().assertIsSelected()
        val downTime = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_DOWN, listOf(pen(240f)), downTime, InputDevice.SOURCE_STYLUS)
        inject(MotionEvent.ACTION_MOVE, listOf(pen(250f)), downTime, InputDevice.SOURCE_STYLUS)
        composeRule.awaitInkPixels { hasEraserCursorAt(it, 250f) }

        turn(landscape = true)

        val cleared = composeRule.awaitInkPixels { !hasEraserCursorAt(it, 250f) }
        assertTrue("no eraser cursor is left on screen", !hasEraserCursorAt(cleared, 250f))
        inject(MotionEvent.ACTION_UP, listOf(pen(250f)), downTime, InputDevice.SOURCE_STYLUS)

        // The next sweep erases: across the first seed stroke.
        val next = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_DOWN, listOf(pen(300f, FIRST_STROKE_Y - 40f)), next, InputDevice.SOURCE_STYLUS)
        for (y in -30..30 step 10) inject(MotionEvent.ACTION_MOVE, listOf(pen(300f, FIRST_STROKE_Y + y)), next, InputDevice.SOURCE_STYLUS)
        inject(MotionEvent.ACTION_UP, listOf(pen(300f, FIRST_STROKE_Y + 40f)), next, InputDevice.SOURCE_STYLUS)
        val tombstones = awaitMutation("commit-tombstones")
        assertNotNull("the next sweep erases", tombstones)
        assertEquals("seed-first", tombstones!!.getJSONArray("stroke_ids").getString(0))
    }

    @Test
    fun aRotationWhileTheEraserHoversLeavesNoCursor() {
        openPage()
        composeRule.onNodeWithTag("eraser-tool").performClick().assertIsSelected()
        val downTime = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_HOVER_ENTER, listOf(pen(250f)), downTime, InputDevice.SOURCE_STYLUS)
        inject(MotionEvent.ACTION_HOVER_MOVE, listOf(pen(250f)), downTime, InputDevice.SOURCE_STYLUS)
        composeRule.awaitInkPixels { hasEraserCursorAt(it, 250f) }

        turn(landscape = true)

        val cleared = composeRule.awaitInkPixels { !hasEraserCursorAt(it, 250f) }
        assertTrue("no eraser cursor is left on screen", !hasEraserCursorAt(cleared, 250f))
        inject(MotionEvent.ACTION_HOVER_EXIT, listOf(pen(250f)), downTime, InputDevice.SOURCE_STYLUS)
    }

    // Sent straight into the window, like the setup pinch: two fingers
    // injected through the system did not pinch on the emulator. The system
    // does not cancel a stream there when the device turns (without
    // `CanvasInputController.cancelGesture` the stroke tests above leave the
    // stroke on screen), so the canvas sees the same stream either way.
    @Test
    fun aRotationMidPinchLeavesTheViewWhereItWasAndTheNextGestureWorks() {
        openPage()
        val downTime = SystemClock.uptimeMillis()
        dispatch(MotionEvent.ACTION_DOWN, listOf(finger(0, 300f)), downTime)
        dispatch(MotionEvent.ACTION_POINTER_DOWN, listOf(finger(0, 300f), finger(1, 500f)), downTime, actionIndex = 1)
        dispatch(MotionEvent.ACTION_MOVE, listOf(finger(0, 280f), finger(1, 520f)), downTime)
        val beforeTurn = viewOf(captureInk())
        assertTrue("the pinch is under way: $beforeTurn", beforeTurn.strokeGap > SEED_GAP * 1.1f)

        turn(landscape = true)

        // The rest of the interrupted pinch moves nothing.
        dispatch(MotionEvent.ACTION_MOVE, listOf(finger(0, 200f), finger(1, 600f)), downTime)
        dispatch(MotionEvent.ACTION_POINTER_UP, listOf(finger(0, 200f), finger(1, 600f)), downTime, actionIndex = 1)
        dispatch(MotionEvent.ACTION_UP, listOf(finger(0, 200f)), downTime)
        composeRule.waitForIdle()
        assertSameView("after the interrupted pinch", beforeTurn, viewOf(captureInk()))

        // The next drag pans, held still at the end so it does not fling.
        val drag = SystemClock.uptimeMillis()
        val touch = InputDevice.SOURCE_TOUCHSCREEN
        inject(MotionEvent.ACTION_DOWN, listOf(finger(0, 600f, 600f)), drag, touch)
        for (step in 1..5) inject(MotionEvent.ACTION_MOVE, listOf(finger(0, 600f, 600f + step * 10f)), drag, touch)
        repeat(3) { inject(MotionEvent.ACTION_MOVE, listOf(finger(0, 600f, 650f)), drag, touch) }
        inject(MotionEvent.ACTION_UP, listOf(finger(0, 600f, 650f)), drag, touch)
        val panned = viewOf(captureInk())
        // Injected touch is resampled, so the page lands near the drag, not on it.
        val moved = panned.strokeRows.first() - beforeTurn.strokeRows.first()
        assertTrue("the next drag pans the page down: moved $moved px for a 50 px drag", moved in 25f..80f)

        assertNextStrokeIsSaved(y = SECOND_STROKE_Y + 150f)
    }

    @Test
    fun rotatingOnTheLibraryStaysOnTheLibrary() {
        awaitTag("page-tile-$PAGE_ID")
        val activity = composeRule.activity

        turn(landscape = true)

        assertSame("the activity was not recreated", activity, composeRule.activity)
        composeRule.onNodeWithTag("page-tile-$PAGE_ID").assertIsDisplayed()
        composeRule.onNodeWithTag("create-page-button").assertIsDisplayed()
    }

    @Test
    fun rotatingOnTheBinStaysOnTheBin() {
        awaitTag("page-tile-$PAGE_ID")
        composeRule.onNodeWithTag("main-menu-button").performClick()
        composeRule.onNodeWithTag("open-bin").performClick()
        awaitTag("bin-screen")
        val activity = composeRule.activity

        turn(landscape = true)

        assertSame("the activity was not recreated", activity, composeRule.activity)
        composeRule.onNodeWithTag("bin-screen").assertIsDisplayed()

        turn(landscape = false)

        assertSame("the activity was not recreated", activity, composeRule.activity)
        composeRule.onNodeWithTag("bin-screen").assertIsDisplayed()
    }

    // Where the seed strokes sit on screen: their rows down one column, and
    // where the first one starts. Pan moves them; zoom moves them apart.
    private data class Placement(
        val strokeRows: List<Float>,
        val firstStrokeStart: Int,
    ) {
        val strokeGap: Float get() = strokeRows.last() - strokeRows.first()
    }

    private fun viewOf(pixels: PixelMap): Placement {
        val rows = inkRows(pixels, VIEW_COLUMN)
        val start = rows.firstOrNull()?.let { row -> (0 until pixels.width).firstOrNull { hasInkAt(pixels, it, row.toInt()) } } ?: -1
        return Placement(rows, start)
    }

    private fun assertSameView(
        what: String,
        expected: Placement,
        actual: Placement,
    ) {
        assertEquals("$what: both seed strokes are drawn: $actual", 2, actual.strokeRows.size)
        expected.strokeRows.zip(actual.strokeRows).forEach { (want, got) ->
            assertEquals("$what: same pan and zoom (rows $expected vs $actual)", want, got, 1f)
        }
        assertEquals(
            "$what: same horizontal pan ($expected vs $actual)",
            expected.firstStrokeStart.toFloat(),
            actual.firstStrokeStart.toFloat(),
            1f,
        )
    }

    // The centre of every run of inked rows down column [x].
    private fun inkRows(
        pixels: PixelMap,
        x: Int,
    ): List<Float> {
        val rows = mutableListOf<Float>()
        var runStart = -1
        for (y in 0..pixels.height) {
            val inked = y < pixels.height && hasInkAt(pixels, x, y)
            if (inked && runStart < 0) runStart = y
            if (!inked && runStart >= 0) {
                rows += (runStart + y - 1) / 2f
                runStart = -1
            }
        }
        return rows
    }

    private fun captureInk(): PixelMap = composeRule.awaitInkPixels { inkRows(it, VIEW_COLUMN).size == 2 }

    private fun hasInkAt(
        pixels: PixelMap,
        x: Int,
        y: Int,
    ): Boolean = x in 0 until pixels.width && y in 0 until pixels.height && pixels[x, y] != Color.White

    // The eraser's ring is drawn around the nib, one eraser radius out.
    private fun hasEraserCursorAt(
        pixels: PixelMap,
        x: Float,
    ): Boolean {
        val radius = ERASER_RADIUS_DP * density
        val ringX = (x + radius).toInt()
        return (ringX - 2..ringX + 2).any { hasInkAt(pixels, it, LIVE_Y.toInt()) }
    }

    private val density: Float by lazy {
        InstrumentationRegistry
            .getInstrumentation()
            .targetContext.resources.displayMetrics.density
    }

    private fun assertNextStrokeIsSaved(y: Float = LIVE_Y) {
        val downTime = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_DOWN, listOf(pen(240f, y)), downTime, InputDevice.SOURCE_STYLUS)
        for (x in 260..440 step 30) inject(MotionEvent.ACTION_MOVE, listOf(pen(x.toFloat(), y)), downTime, InputDevice.SOURCE_STYLUS)
        inject(MotionEvent.ACTION_UP, listOf(pen(440f, y)), downTime, InputDevice.SOURCE_STYLUS)
        val commit = awaitMutation("commit-batch")
        assertNotNull("the next stroke is saved", commit)
        val strokes = commit!!.getJSONArray("strokes")
        assertEquals("one stroke", 1, strokes.length())
        val points = strokes.getJSONObject(0).getJSONArray("points")
        val xs = (0 until points.length()).map { points.getJSONObject(it).getDouble("x") }
        val ys = (0 until points.length()).map { points.getJSONObject(it).getDouble("y") }
        assertTrue("from its own first sample: $xs", xs.first() < xs.last())
        assertTrue("on one line: $ys", ys.all { abs(it - ys.first()) < 1.0 })
        val shown = composeRule.awaitInkPixels { hasInkAt(it, 340, y.toInt()) }
        assertTrue("and shown", hasInkAt(shown, 340, y.toInt()))
    }

    private fun turn(landscape: Boolean) {
        val orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        // A turn to where the device already is would prove nothing.
        assertTrue("the device is not already turned", composeRule.activity.resources.configuration.orientation != orientation)
        rotation.turn(landscape)
        composeRule.waitUntil(timeoutMillis = TURN_MILLIS) {
            runCatching {
                composeRule.activity.resources.configuration.orientation == orientation &&
                    composeRule.activity.window.decorView
                        .let { (it.width > it.height) == landscape }
            }.getOrDefault(false)
        }
        composeRule.waitUntil(timeoutMillis = TURN_MILLIS) { !rotation.windowsTurning() }
    }

    // The window less the system bars (#395): in landscape the navigation
    // bar takes a side, and no screen reaches under it.
    private fun assertCanvasFillsTheWindow() {
        val screen = composeRule.onNodeWithTag("app-content").getUnclippedBoundsInRoot()
        val canvas = composeRule.onNodeWithTag("ink-canvas").getUnclippedBoundsInRoot()
        assertEquals("the canvas spans the window", screen.right.value - screen.left.value, canvas.right.value - canvas.left.value, 1f)
        assertEquals("and reaches its bottom", screen.bottom.value, canvas.bottom.value, 1f)
    }

    private fun openPage() {
        awaitTag("page-tile-$PAGE_ID")
        composeRule.onNodeWithTag("page-tile-$PAGE_ID").performClick()
        composeRule.onNodeWithTag("drawing-tool").assertIsSelected()
        assertTrue("seed strokes delivered", composeRule.awaitLatch(seedDelivered, 5_000))
        captureInk()
    }

    // Two fingers spread apart near the left edge: zooms in to 1.5x without a fling.
    private fun pinchZoom() {
        val downTime = SystemClock.uptimeMillis()
        dispatch(MotionEvent.ACTION_DOWN, listOf(finger(0, 50f)), downTime)
        dispatch(MotionEvent.ACTION_POINTER_DOWN, listOf(finger(0, 50f), finger(1, 150f)), downTime, actionIndex = 1)
        for (step in 1..5) {
            val spread = step * 5f
            dispatch(
                MotionEvent.ACTION_MOVE,
                listOf(
                    finger(0, 50f - spread, LIVE_Y - step * 2f),
                    finger(
                        1,
                        150f + spread,
                        LIVE_Y - step * 2f,
                    ),
                ),
                downTime,
            )
        }
        dispatch(
            MotionEvent.ACTION_POINTER_UP,
            listOf(finger(0, 25f, LIVE_Y - 10f), finger(1, 175f, LIVE_Y - 10f)),
            downTime,
            actionIndex = 1,
        )
        dispatch(MotionEvent.ACTION_UP, listOf(finger(0, 25f, LIVE_Y - 10f)), downTime)
        composeRule.waitForIdle()
    }

    private data class Pointer(
        val id: Int,
        val toolType: Int,
        val x: Float,
        val y: Float,
    )

    private fun pen(
        x: Float,
        y: Float = LIVE_Y,
    ) = Pointer(0, MotionEvent.TOOL_TYPE_STYLUS, x, y)

    private fun finger(
        id: Int,
        x: Float,
        y: Float = LIVE_Y,
    ) = Pointer(id, MotionEvent.TOOL_TYPE_FINGER, x, y)

    // Canvas-local px to screen px.
    private fun canvasToScreen(
        localX: Float,
        localY: Float,
    ): Offset {
        val canvas = composeRule.onNodeWithTag("ink-canvas").getUnclippedBoundsInRoot()
        val density = composeRule.activity.resources.displayMetrics.density
        val content = IntArray(2)
        composeRule.activity
            .findViewById<View>(android.R.id.content)
            .getLocationOnScreen(content)
        return Offset(content[0] + canvas.left.value * density + localX, content[1] + canvas.top.value * density + localY)
    }

    private fun motionEvent(
        action: Int,
        pointers: List<Pointer>,
        downTime: Long,
        source: Int,
        actionIndex: Int,
    ): MotionEvent {
        val properties =
            pointers
                .map { pointer ->
                    MotionEvent.PointerProperties().apply {
                        id = pointer.id
                        toolType = pointer.toolType
                    }
                }.toTypedArray()
        val coordinates =
            pointers
                .map { pointer ->
                    val screen = canvasToScreen(pointer.x, pointer.y)
                    MotionEvent.PointerCoords().apply {
                        x = screen.x
                        y = screen.y
                        pressure = 1f
                        size = 0.1f
                    }
                }.toTypedArray()
        return MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            action or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            pointers.size,
            properties,
            coordinates,
            0,
            0,
            1f,
            1f,
            0,
            0,
            source,
            0,
        )
    }

    // Straight into the window: exact, for setting up a view. Only for a
    // stream that starts before the device turns: after a turn, the window
    // took the first event of a new stream sent this way and refused the
    // rest, though injected (real) input was handled, so gestures that start
    // after a turn are injected.
    private fun dispatch(
        action: Int,
        pointers: List<Pointer>,
        downTime: Long,
        actionIndex: Int = 0,
    ) {
        val event = motionEvent(action, pointers, downTime, InputDevice.SOURCE_TOUCHSCREEN or InputDevice.SOURCE_STYLUS, actionIndex)
        val decor = composeRule.activity.window.decorView
        val decorLocation = IntArray(2)
        decor.getLocationOnScreen(decorLocation)
        event.offsetLocation(-decorLocation[0].toFloat(), -decorLocation[1].toFloat())
        composeRule.runOnUiThread { assertTrue("the window took the event", decor.dispatchTouchEvent(event)) }
        event.recycle()
        SystemClock.sleep(EVENT_GAP_MILLIS)
    }

    // Through the system's input dispatch, as a real device's touch arrives,
    // so a rotation in the middle of the stream is seen exactly as a real one
    // would be. What the system does with the rest of an interrupted stream
    // is its business, so whether it delivers the event is not asserted.
    private fun inject(
        action: Int,
        pointers: List<Pointer>,
        downTime: Long,
        source: Int,
        actionIndex: Int = 0,
    ) {
        composeRule.waitForIdle()
        val event = motionEvent(action, pointers, downTime, source, actionIndex)
        InstrumentationRegistry.getInstrumentation().uiAutomation.injectInputEvent(event, true)
        event.recycle()
        SystemClock.sleep(EVENT_GAP_MILLIS)
    }

    private fun awaitTag(tag: String) {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitMutation(
        type: String,
        timeoutMillis: Long = 5_000,
    ): JSONObject? = composeRule.awaitQueued(mutations, timeoutMillis) { it.getString("type") == type }

    private fun dispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.url.encodedPath) {
                    "/api/v9/me" -> json("""{"sub":"rotate-test-user","email":"test@example.com"}""")
                    "/api/v9/pages" ->
                        json(
                            """{"pages":[{"id":"$PAGE_ID","title":"Rotate test","created_at":"2026-12-03T00:00:00Z","updated_at":"2026-12-03T00:00:00Z"}]}""",
                        )
                    "/api/v9/bin" -> json("""{"pages":[]}""")
                    "/api/v9/realtime" -> socket(object : WebSocketListener() {})
                    "/api/v9/pages/$PAGE_ID/realtime" -> socket(pageChannel())
                    else -> MockResponse(code = 404)
                }
        }

    private fun pageChannel(): WebSocketListener =
        object : WebSocketListener() {
            override fun onOpen(
                webSocket: WebSocket,
                response: okhttp3.Response,
            ) {
                pageChannelOpens.incrementAndGet()
                webSocket.send("""{"type":"welcome","session_id":"rotate-editor","last_seq":1}""")
                if (pageBinned.get()) webSocket.send("""{"type":"page-binned","binned_at":"2026-12-03T01:00:00Z"}""")
            }

            override fun onMessage(
                webSocket: WebSocket,
                text: String,
            ) {
                val message = JSONObject(text)
                when (message.getString("type")) {
                    "subscribe" -> {
                        webSocket.send(seedStrokeBatch)
                        webSocket.send("""{"type":"synced","last_seq":1}""")
                        seedDelivered.countDown()
                    }
                    "commit-batch", "commit-tombstones" -> mutations.offer(message)
                }
            }
        }

    private fun socket(listener: WebSocketListener): MockResponse =
        MockResponse
            .Builder()
            .webSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: okhttp3.Response,
                    ) = listener.onOpen(webSocket, response)

                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) = listener.onMessage(webSocket, text)

                    override fun onClosing(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        webSocket.close(code, reason)
                    }
                },
            ).build()

    private fun json(body: String): MockResponse =
        MockResponse
            .Builder()
            .code(200)
            .body(body)
            .addHeader("Content-Type", "application/json")
            .build()

    private val seedStrokeBatch =
        """{"type":"stroke-batch","seq":1,"client_batch_id":"seed","strokes":[${strokeJson("seed-first", FIRST_STROKE_Y)},${strokeJson(
            "seed-second",
            SECOND_STROKE_Y,
        )}]}"""

    private fun strokeJson(
        id: String,
        y: Float,
    ): String =
        """{"id":"$id","style":{"tool_kind":"solid_round","style_version":2,"parameters":{"color":"#006400","width":4.0,"cap_style":"round","join_style":"round"}},"points":[{"x":50.0,"y":$y,"t":0},{"x":1000.0,"y":$y,"t":10}]}"""

    private companion object {
        const val PAGE_ID = "page_rotate"
        const val FIRST_STROKE_Y = 200f
        const val SECOND_STROKE_Y = 400f
        const val SEED_GAP = SECOND_STROKE_Y - FIRST_STROKE_Y

        // The clear band between the seed strokes.
        const val LIVE_Y = 300f

        // Crosses both seed strokes, before and after the pinch.
        const val VIEW_COLUMN = 500

        // Right of a portrait phone's 1080 px canvas.
        const val LANDSCAPE_STROKE_X = 1300f
        const val STROKE_LENGTH = 300f
        const val ERASER_RADIUS_DP = 12f
        const val EVENT_GAP_MILLIS = 16L
        const val SETTLE_MILLIS = 1_000L
        const val TURN_MILLIS = 15_000L
    }
}
