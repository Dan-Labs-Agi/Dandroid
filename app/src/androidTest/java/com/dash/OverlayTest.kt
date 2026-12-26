package com.dash.control

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.dash.MainActivity
import com.dash.R
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class OverlayTest {
    @Test fun connectionBubblePrecedesTheFirstTargetAndChangesInPlace() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val shown = CountDownLatch(1)
            lateinit var pointer: DashPointer
            lateinit var bubble: DashAnnouncement
            scenario.onActivity { activity ->
                pointer = DashPointer(activity, 6500)
                pointer.connecting()
                bubble = pointer.getChildAt(2) as DashAnnouncement
                bubble.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    if (bubble.isShown && bubble.width > bubble.paddingLeft + bubble.paddingRight)
                        shown.countDown()
                }
                activity.addContentView(pointer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            assertTrue(shown.await(3, TimeUnit.SECONDS))
            val frames = mutableListOf<Bitmap>()
            val positions = mutableSetOf<List<Float>>()
            repeat(8) {
                scenario.onActivity {
                    val words = bubble.getChildAt(0) as TextView
                    val mascot = pointer.getChildAt(1)
                    assertTrue(bubble.x > mascot.x + mascot.width && bubble.x + bubble.width <= pointer.width)
                    assertEquals(pointer.height / 3f, bubble.y + bubble.height / 2f, 1f)
                    positions.add(listOf(bubble.x, bubble.y, words.x, words.y, mascot.x, mascot.y,
                        bubble.width.toFloat(), bubble.height.toFloat(), words.baseline.toFloat()))
                    val frame = Bitmap.createBitmap(words.width, words.height, Bitmap.Config.ARGB_8888)
                    words.draw(Canvas(frame))
                    frames.add(frame)
                }
                Thread.sleep(145)
            }
            assertEquals(1, positions.size)
            if (ValueAnimator.areAnimatorsEnabled()) assertTrue(frames.any { !it.sameAs(frames.first()) })
            scenario.onActivity {
                val words = bubble.getChildAt(0) as TextView
                val prefix = words.layout.getPrimaryHorizontal("Connecting".length).toInt() - 1
                val fixed = frames.map { Bitmap.createBitmap(it, 0, 0, prefix, it.height) }
                assertTrue(fixed.all { it.sameAs(fixed.first()) })
                assertEquals("Connecting...", words.text.toString())
                pointer.targetChanged(false)
                assertTrue(bubble.isShown)
                pointer.targetChanged(true)
                pointer.connected(voice = true)
                assertTrue(bubble.isShown)
                assertEquals(pointer.context.getString(R.string.voice_greeting), words.text.toString())
            }
            // The reading interval starts after the persistent connection message.
            Thread.sleep(2700)
            scenario.onActivity { assertTrue(bubble.isShown) }
            Thread.sleep(1000)
            scenario.onActivity { assertFalse(bubble.isShown) }
        }
    }

    @Test fun bubblePaddingGrowsWithLargeTextAndKeepsTheOriginalMinimum() {
        val text = Paint().apply { typeface = DashBubble.typeface }
        for ((size, side, height) in listOf(Triple(15, 12, 33), Triple(17, 12, 35), Triple(32, 23, 66))) {
            text.textSize = size.toFloat()
            val bubble = DashBubble(1f, text)
            assertEquals(side, bubble.side)
            assertEquals(height, text.getFontMetricsInt(null) + bubble.top + bubble.bottom)
            bubble.fit(1, height)
            assertEquals(height / 2f, bubble.cornerRadius, .01f)
            bubble.fit(2, height + 36)
            assertTrue(bubble.cornerRadius < (height + 36) / 2f)
        }
    }

    @Test fun bubbleDrawsItsOutlineAndShadowOutsideTheTextBox() {
        val text = Paint().apply {
            typeface = DashBubble.typeface
            textSize = 17f
        }
        val bubble = DashBubble(1f, text)
        val height = text.getFontMetricsInt(null) + bubble.top + bubble.bottom
        assertEquals(35, height)
        assertEquals(12, bubble.side)
        assertEquals(0xf5111111.toInt(), bubble.paint.color)
        bubble.fit(1, height)
        bubble.setBounds(20, 20, 97, 20 + height)
        val bitmap = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
        bubble.draw(Canvas(bitmap))
        // The outer edge is lighter than the fill, with a soft shadow offset below it.
        assertTrue(Color.red(bitmap.getPixel(19, 37)) > Color.red(bitmap.getPixel(20, 37)))
        val below = Color.alpha(bitmap.getPixel(58, 60))
        assertTrue(below in 1..64)
        assertTrue(below > Color.alpha(bitmap.getPixel(58, 14)))
        bitmap.recycle()
    }

    @Test fun voiceGreetingShowsWithoutAWindowAndFadesOnTheFirstMove() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val driver = InstrumentationRegistry.getInstrumentation()
            val parked = CountDownLatch(1)
            val hidden = CountDownLatch(1)
            lateinit var pointer: DashPointer
            lateinit var greeting: DashAnnouncement
            scenario.onActivity { activity ->
                pointer = DashPointer(activity, 6500)
                activity.addContentView(pointer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                greeting = pointer.getChildAt(2) as DashAnnouncement
                greeting.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    if (greeting.isShown && greeting.width > greeting.paddingLeft + greeting.paddingRight)
                        parked.countDown()
                }
                assertFalse(greeting.isShown)
                pointer.connected(voice = true)
            }
            assertTrue(parked.await(3, TimeUnit.SECONDS))
            // The mascot keeps animating, so don't wait for ActivityScenario's idle check.
            driver.runOnMainSync {
                val cursor = pointer.getChildAt(1)
                val text = greeting.getChildAt(0) as TextView
                assertEquals(pointer.context.getString(R.string.voice_greeting), text.text.toString())
                assertEquals(1f, cursor.alpha, 0f)
                assertEquals(Color.WHITE, text.currentTextColor)
                assertFalse(greeting.isClickable)
                assertEquals(pointer.width * .38f, cursor.x + cursor.width / 2f, 1f)
                assertEquals(pointer.height / 3f, greeting.y + greeting.height / 2f, 1f)
                assertTrue(greeting.x > cursor.x + cursor.width && greeting.x + greeting.width <= pointer.width)
                assertTrue(greeting.y < cursor.y + cursor.height / 2 && greeting.y + greeting.height > cursor.y)
                val radius = (greeting.background as DashBubble).cornerRadius
                if (text.lineCount == 1) assertEquals(greeting.height / 2f, radius, .01f)
                else assertTrue(radius < greeting.height / 2f)
                pointer.targetChanged(true)
                pointer.point(100f, 200f)
                pointer.point(100f, 200f, press = true)
                if (ValueAnimator.areAnimatorsEnabled()) assertTrue(greeting.isShown)
                greeting.postOnAnimation(object : Runnable {
                    override fun run() {
                        if (!greeting.isShown) hidden.countDown()
                        else if (greeting.isAttachedToWindow) greeting.postOnAnimation(this)
                    }
                })
            }
            assertTrue(hidden.await(3, TimeUnit.SECONDS))
            driver.runOnMainSync {
                assertFalse(greeting.isShown)
                pointer.targetChanged(false)
                assertEquals(0f, pointer.getChildAt(1).rotation, 0f)
                pointer.targetChanged(true)
                pointer.connected(voice = true)
                assertFalse(greeting.isShown)
                assertEquals(3, pointer.childCount)
                pointer.targetChanged(false)
            }
        }
    }

    @Test fun cursorCentresOnTheTouchWithoutFlipping() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val size = View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY)
                for (x in listOf(10f, 790f)) for (y in listOf(10f, 790f)) {
                    val pointer = DashPointer(activity, 6500)
                    val cursor = pointer.getChildAt(1)
                    // A first move can arrive before WindowManager has laid out the overlay.
                    pointer.targetChanged(true)
                    pointer.point(x, y)
                    pointer.measure(size, size)
                    pointer.layout(0, 0, 800, 800)
                    assertEquals(x, cursor.x + cursor.pivotX, .001f)
                    assertEquals(y, cursor.y + cursor.pivotY, .001f)
                    assertTrue(cursor.scaleX > 0 && cursor.scaleY > 0)
                    assertEquals(1f, cursor.alpha, 0f)
                    pointer.targetChanged(false)
                    assertEquals(0f, cursor.alpha, 0f)
                }
            }
        }
    }

    @Test fun cursorGlidesThroughAnImmediateTapAndOnlyShowsOnEligibleWindows() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val laidOut = CountDownLatch(1)
            val arrived = CountDownLatch(1)
            lateinit var pointer: DashPointer
            scenario.onActivity { activity ->
                pointer = DashPointer(activity, 6500)
                assertEquals(0f, pointer.getChildAt(1).alpha, 0f)
                pointer.targetChanged(true)
                pointer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> laidOut.countDown() }
                activity.addContentView(pointer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            assertTrue(laidOut.await(3, TimeUnit.SECONDS))
            val x = 80f
            val y = 210f
            scenario.onActivity {
                val cursor = pointer.getChildAt(1)
                assertEquals(1f, cursor.alpha, 0f)
                pointer.point(x, y)
                pointer.point(x, y, press = true)
                if (ValueAnimator.areAnimatorsEnabled()) assertTrue(cursor.x + cursor.pivotX > x)
                cursor.postOnAnimation(object : Runnable {
                    override fun run() {
                        if (abs(cursor.x + cursor.pivotX - x) < .001f &&
                            abs(cursor.y + cursor.pivotY - y) < .001f) arrived.countDown()
                        else if (cursor.isAttachedToWindow) cursor.postOnAnimation(this)
                    }
                })
            }
            assertTrue(arrived.await(3, TimeUnit.SECONDS))
            scenario.onActivity {
                val cursor = pointer.getChildAt(1)
                pointer.targetChanged(true)
                assertEquals(1f, cursor.alpha, 0f)
                pointer.targetChanged(false)
                pointer.point(25f, 30f)
                assertEquals(0f, cursor.alpha, 0f)
                pointer.targetChanged(true)
                assertEquals(1f, cursor.alpha, 0f)
                assertEquals(x, cursor.x + cursor.pivotX, .001f)
                assertEquals(y, cursor.y + cursor.pivotY, .001f)
            }
        }
    }

    @Test fun inkUsesTheEntireCapturedFrameIncludingSystemBars() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val bounds = activity.windowManager.maximumWindowMetrics.bounds
                val w = bounds.width()
                val h = bounds.height()
                val pictureHeight = (540.0 * h / w / 2).toInt() * 2
                val ink = DashInk(activity)
                ink.layout(0, 0, w, h)
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                val points = listOf(25 to pictureHeight/4, 270 to pictureHeight/2, 514 to pictureHeight-16)
                for ((x, y) in points) {
                    assertTrue(ink.add(JSONObject("""{"xy":[$x,$y],"size":4,"color":"blue"}"""), 540, pictureHeight))
                }
                ink.draw(canvas)
                for ((x, y) in points) {
                    assertEquals(0xff347aff.toInt(), bitmap.getPixel(x * w / 540, y * h / pictureHeight))
                }
                ink.clear()
                bitmap.recycle()
            }
        }
    }

    @Test fun inkCaptionsPersistAloneAndExpireOlderBubbleWhenSuperseded() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var now = 1_000L
                val ink = DashInk(activity, supersededMs = 2_500L) { now }
                ink.layout(0, 0, 540, 1200)
                val bitmap = Bitmap.createBitmap(540, 1200, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                fun caption(text: String, y: Int) = JSONObject(
                    """{"xy":[120,$y],"size":24,"color":"white","text":"$text"}"""
                )
                assertTrue(ink.add(caption("First", 250), 540, 1200))
                // A sole caption stays visible until cleared or superseded.
                now = 60_000L
                ink.prune()
                bitmap.eraseColor(Color.TRANSPARENT)
                ink.draw(canvas)
                assertTrue(Color.alpha(bitmap.getPixel(120, 250)) > 0)

                // A second caption starts the first bubble's expiry timer while the second persists.
                assertTrue(ink.add(caption("Second", 600), 540, 1200))
                now = 62_500L
                ink.prune()
                bitmap.eraseColor(Color.TRANSPARENT)
                ink.draw(canvas)
                assertEquals(0, Color.alpha(bitmap.getPixel(120, 250)))
                assertTrue(Color.alpha(bitmap.getPixel(120, 600)) > 0)

                // The remaining second bubble stays visible until explicitly cleared.
                now = 120_000L
                ink.prune()
                bitmap.eraseColor(Color.TRANSPARENT)
                ink.draw(canvas)
                assertTrue(Color.alpha(bitmap.getPixel(120, 600)) > 0)

                ink.clear()
                bitmap.eraseColor(Color.TRANSPARENT)
                ink.draw(canvas)
                assertEquals(0, Color.alpha(bitmap.getPixel(120, 600)))
                bitmap.recycle()
            }
        }
    }

    @Test fun announcementWrapsBesideTheMascotThenTheStatusReturns() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val driver = InstrumentationRegistry.getInstrumentation()
            val laidOut = CountDownLatch(1)
            val moved = CountDownLatch(1)
            lateinit var pointer: DashPointer
            lateinit var bubble: DashAnnouncement
            scenario.onActivity { activity ->
                pointer = DashPointer(activity, 1500)
                bubble = pointer.getChildAt(2) as DashAnnouncement
                activity.addContentView(pointer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                pointer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> laidOut.countDown() }
                // No window is available for input, and the bubble shows all the same.
                pointer.status("Listening")
                assertFalse(pointer.announce(" "))
                assertTrue(pointer.announce("Stopwatch ready"))
            }
            assertTrue(laidOut.await(3, TimeUnit.SECONDS))
            driver.runOnMainSync {
                pointer.targetChanged(true)
                // The bottom right corner leaves no room on the right or below.
                pointer.point(pointer.width - 10f, pointer.height - 10f, travelMs = 0)
                pointer.targetChanged(false)
                assertTrue(pointer.announce("Tap Start to begin. ".repeat(25)))
                bubble.postDelayed({ moved.countDown() }, 300)
            }
            assertTrue(moved.await(3, TimeUnit.SECONDS))
            driver.runOnMainSync {
                val words = bubble.getChildAt(0) as TextView
                val mascot = pointer.getChildAt(1)
                assertTrue(bubble.isShown)
                assertTrue(bubble.width <= 260 * pointer.resources.displayMetrics.density + 1)
                assertTrue(words.lineCount in 2..4)
                assertTrue(words.text.startsWith("Tap Start"))
                assertTrue((bubble.background as DashBubble).cornerRadius < bubble.height / 2f)
                assertTrue(bubble.x > 0 && bubble.x + bubble.width < mascot.x)
                assertTrue(bubble.y > 0 && bubble.y + bubble.height < pointer.height)
                assertFalse(bubble.isFocusable)
                assertFalse(bubble.isClickable)
            }
            Thread.sleep(1700)
            driver.runOnMainSync {
                assertTrue(bubble.isShown)
                assertEquals("Listening", (bubble.getChildAt(0) as TextView).text.toString())
                assertEquals(1f, pointer.getChildAt(1).alpha, 0f)
            }
        }
    }

    private val density get() = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density

    private fun picture(vararg d: String) = JSONObject().put("paths", org.json.JSONArray(d.map {
        JSONObject().put("d", it).put("color", "#FF4451").put("width", 3)
    }))

    /** [view] drawn by Android's own renderer; also left in the app's files, so a person can look at it. */
    private fun rendered(view: View, name: String): Bitmap =
        Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { bitmap ->
            view.draw(Canvas(bitmap))
            java.io.File(view.context.filesDir, "drawing-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }

    /** The box around every pixel that is not transparent, or null when there is none. */
    private fun inked(bitmap: Bitmap): Rect? {
        val row = IntArray(bitmap.width)
        val box = Rect(bitmap.width, bitmap.height, -1, -1)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            val first = row.indexOfFirst { it != 0 }
            if (first >= 0) box.set(minOf(box.left, first), minOf(box.top, y), maxOf(box.right, row.indexOfLast { it != 0 } + 1), y + 1)
        }
        return box.takeIf { it.right > 0 }
    }

    /** Shows a [DashDrawing] in a window of its own whose top left corner is [x], [y] on the display. */
    private fun drawingAt(scenario: ActivityScenario<MainActivity>, x: Int, y: Int, test: (DashDrawing) -> Unit) {
        val ready = CountDownLatch(1)
        lateinit var drawing: DashDrawing
        scenario.onActivity { activity ->
            drawing = DashDrawing(activity)
            drawing.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> drawing.post { ready.countDown() } }
            activity.windowManager.addView(drawing, WindowManager.LayoutParams(700, 900, x, y,
                WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                android.graphics.PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START
                token = activity.window.decorView.windowToken
                setFitInsetsTypes(0)
            })
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        try { InstrumentationRegistry.getInstrumentation().runOnMainSync { test(drawing) } }
        finally { scenario.onActivity { it.windowManager.removeViewImmediate(drawing) } }
    }

    /** Skips the reveal: what is tested is the whole picture. */
    private fun DashDrawing.finish() = DashDrawing::class.java.getDeclaredField("reveal").apply { isAccessible = true }
        .get(this).let { (it as? ValueAnimator)?.end() }

    @Test fun aMarkLiesInItsPlaceOnTheDisplayWhereverItsWindowIs() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for ((x, y) in listOf(0 to 0, 60 to 300)) drawingAt(scenario, x, y) { drawing ->
                val at = IntArray(2).also(drawing::getLocationOnScreen)
                assertEquals("window $x $y", listOf(x, y), at.toList())
                // In pixels of the display, as DashForeground works them out.
                val place = RectF(260f, 500f, 460f, 700f)
                val inView = RectF(place).apply { offset(-x.toFloat(), -y.toFloat()) }
                assertTrue(drawing.show(picture("M0 0 L100 100", "M0 100 L100 0", "M50 50 L400 50"), place))
                drawing.finish()
                val bitmap = rendered(drawing, "mark-$x-$y")
                val ink = inked(bitmap)!!
                val edge = 6 * maxOf(2f, density) + 1
                assertTrue("$ink outside $inView", ink.left >= inView.left - edge && ink.top >= inView.top - edge &&
                    ink.right <= inView.right + edge && ink.bottom <= inView.bottom + edge)
                assertTrue("$ink does not fill $inView", ink.left <= inView.left + 2 && ink.top <= inView.top + 2 &&
                    ink.right >= inView.right - 2 && ink.bottom >= inView.bottom - 2)
                assertEquals(0xffff4451.toInt(), bitmap.getPixel(inView.centerX().toInt(), inView.centerY().toInt()))
                bitmap.recycle()

                // The screen under it moved: a mark goes at once.
                drawing.screenMoved()
                assertNull(inked(rendered(drawing, "moved")))
            }
        }
    }

    @Test fun aCardDrawsAndOutlastsTheScreenUnderIt() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            drawingAt(scenario, 0, 0) { drawing ->
                assertTrue(drawing.show(picture("M10 50 L90 50")))
                drawing.finish()
                drawing.screenMoved()
                val bitmap = rendered(drawing, "card")
                assertEquals(0xffff4451.toInt(), bitmap.getPixel(350, 450))
                // The dark card, not the app, is behind the line.
                assertTrue(Color.alpha(bitmap.getPixel(350, 300)) in 200..254)
                assertEquals(0, bitmap.getPixel(350, 20))
                bitmap.recycle()
            }
        }
    }

    @Test fun nothingIsDrawnAndNothingIsLostWhenAPictureCannotBeSeen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            drawingAt(scenario, 0, 0) { drawing ->
                val place = RectF(200f, 200f, 400f, 400f)
                val bad = listOf(picture("M200 200 L300 300"), picture("M-50 -50 L-10 -10"), picture("<script>alert(1)</script>"),
                    picture("url(https://example.com/a.svg#p)"), picture("M0 0 L10 10 javascript:alert(1)"),
                    picture("M0 0 L" + "5 5 ".repeat(5_000)), picture("M0 0 L1e30 5"), picture(""), JSONObject(),
                    JSONObject("""{"paths":[{"href":"https://example.com/a.svg"},{"image":"file:///sdcard/a.png"}]}"""))
                for (value in bad) for (spot in listOf(null, place)) assertFalse("$value".take(80), drawing.show(value, spot))
                // A place that is not on this display.
                assertFalse(drawing.show(picture("M0 0 L100 100"), RectF(5_000f, 5_000f, 5_200f, 5_200f)))
                assertNull(inked(rendered(drawing, "refused")))
                // What is on screen stays when the next picture is no good.
                assertTrue(drawing.show(picture("M0 0 L100 100"), place))
                assertFalse(drawing.show(bad.first(), place))
                drawing.finish()
                assertNotNull(inked(rendered(drawing, "kept")))
            }
        }
    }

    /** The layer Dash itself puts over every app, read back from what the display shows. Needs Dash Controls on. */
    @Test fun theLayerOverEveryAppShowsAMarkWhereItWasPlacedAndACard() {
        val driver = InstrumentationRegistry.getInstrumentation()
        val ui = driver.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        for (wait in 1..100) if (DashWindows.instance == null) Thread.sleep(200)
        val controls = DashWindows.instance
        org.junit.Assume.assumeTrue("Dash Controls is off", controls != null)
        ActivityScenario.launch(MainActivity::class.java).use {
            lateinit var overlays: DashOverlays
            driver.runOnMainSync { overlays = DashOverlays(controls!!, 6500) }
            try {
                val place = RectF(300f, 1100f, 600f, 1400f)
                val red = 0xffff4451.toInt()
                fun shown(name: String): Bitmap = ui.takeScreenshot().copy(Bitmap.Config.ARGB_8888, false).also { bitmap ->
                    java.io.File(controls!!.filesDir, "drawing-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
                /** Looks until [seen] holds, for as long as a slow emulator may take. */
                fun until(name: String, seen: (Bitmap) -> Boolean): Bitmap {
                    lateinit var last: Bitmap
                    repeat(30) {
                        last = shown(name)
                        if (seen(last)) return last
                        Thread.sleep(300)
                    }
                    throw AssertionError("$name never showed")
                }
                var drawn = false
                for (wait in 1..50) if (!drawn) {
                    driver.runOnMainSync { drawn = overlays.mark(picture("M0 0 L100 100", "M0 100 L100 0"), place) }
                    if (!drawn) Thread.sleep(100)
                }
                assertTrue(drawn)
                // The last stroke ends in the top right corner.
                val marked = until("layer-mark") { it.getPixel(450, 1250) == red && it.getPixel(597, 1103) == red }
                for (y in 0 until marked.height step 2) for (x in 0 until marked.width step 2) if (marked.getPixel(x, y) == red)
                    assertTrue("$x $y", x in 280..620 && y in 1080..1420)
                driver.runOnMainSync { overlays.scrolled() }
                until("layer-scrolled") { it.getPixel(450, 1250) != red }
                driver.runOnMainSync {
                    assertTrue(overlays.picture(picture("M10 50 L90 50")))
                    overlays.targetChanged(true)
                }
                until("layer-card") { it.getPixel(it.width / 2, it.height / 2) == red }
            } finally { driver.runOnMainSync { overlays.close() } }
        }
    }

    /** Draws what the real model answered, put in the app's files as pictures/NAME.json, over NAME.png if there is one. */
    @Test fun realAnswersAreDrawnForAPersonToLookAt() {
        val folder = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "pictures")
        val answers = folder.listFiles { file -> file.extension == "json" }.orEmpty().sorted()
        org.junit.Assume.assumeTrue(answers.isNotEmpty())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            drawingAt(scenario, 0, 0) { drawing ->
                for (file in answers) {
                    val answer = JSONObject(file.readText())
                    val under = android.graphics.BitmapFactory.decodeFile(java.io.File(folder, file.nameWithoutExtension + ".png").path)
                    val shown = under?.let { RectF(0f, 0f, minOf(700f, 900f * it.width / it.height), minOf(900f, 700f * it.height / it.width)) }
                    val place = shown?.let { all ->
                        val at = DrawingShapes.place(answer)!!
                        RectF(at[0] * all.width(), at[1] * all.height(), at[2] * all.width(), at[3] * all.height())
                    }
                    assertTrue(file.name, drawing.show(answer, place))
                    drawing.finish()
                    val bitmap = Bitmap.createBitmap(drawing.width, drawing.height, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bitmap)
                    if (under != null) canvas.drawBitmap(under, null, shown!!, null)
                    drawing.draw(canvas)
                    java.io.File(folder, file.nameWithoutExtension + "-drawn.png").outputStream()
                        .use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
        }
    }
}
