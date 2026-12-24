package com.dash

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.CharacterStyle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.VideoView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.dash.agent.voice.OpenAiVoice
import com.dash.art.HomeView
import com.dash.art.SetupView
import com.dash.control.LiveProvider
import com.dash.art.WelcomeView
import com.dash.art.dp
import com.dash.glasses.GlassesActivity
import com.dash.glasses.GlassesService
import com.dash.glasses.PhoneTask
import com.dash.glasses.VoiceSettings
import com.dash.control.DashWindows
import java.util.Locale
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test

class SetupTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val setup = context.getSharedPreferences("setup", Context.MODE_PRIVATE)
    private val account = context.getSharedPreferences("account", Context.MODE_PRIVATE)

    // Simulate only the presence of an account. No browser, network, access grant or projection.
    private fun withSetup(welcomed: Boolean, signedIn: Boolean, finished: Boolean = false, body: () -> Unit) {
        assumeFalse(account.contains("session"))
        assumeFalse(GlassesService.current != null)
        val saved = setup.all
        val live = context.getSharedPreferences("live", Context.MODE_PRIVATE)
        val provider = live.getString("provider", null)
        try {
            // With a key in .env the default is Gemini, which needs a Google account.
            LiveProvider.choose(context, LiveProvider.OPENAI)
            setup.edit().putBoolean("welcomed", welcomed).putBoolean("finished", finished).commit()
            if (signedIn) account.edit().putString("session", "test-only").commit()
            body()
        } finally {
            if (account.getString("session", null) == "test-only") account.edit().remove("session").commit()
            live.edit().putString("provider", provider).commit()
            val editor = setup.edit()
            for (key in listOf("welcomed", "finished", "widget_offer")) {
                editor.remove(key)
                (saved[key] as? Boolean)?.let { editor.putBoolean(key, it) }
            }
            editor.commit()
        }
    }

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (i in 0 until childCount) yieldAll(getChildAt(i).descendants())
        }
    }

    private fun Activity.controls() = window.decorView.descendants().filter { it.isShown }
    private fun Activity.button(name: String) = controls().filterIsInstance<Button>().single { it.text == name }
    private fun <A : Activity> ActivityScenario<A>.awaitText(text: String) {
        val deadline = SystemClock.uptimeMillis() + 4000
        while (SystemClock.uptimeMillis() < deadline) {
            var found = false
            onActivity { a -> found = a.controls().filterIsInstance<TextView>().any { it.text.toString() == text } }
            if (found) return
            SystemClock.sleep(40)
        }
        fail("Never saw $text")
    }

    @Test fun bottomButtonsAndCaptionBaselinesMatchAcrossPages() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val width = context.dp(412)
            val height = context.dp(860)
            fun ViewGroup.footer(label: String): Rect {
                measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                layout(0, 0, width, height)
                val view = descendants().filterIsInstance<TextView>().single { it.text.toString() == label }
                val lastBaseline = view.baseline + view.layout.getLineBaseline(view.lineCount - 1) -
                    view.layout.getLineBaseline(0)
                return Rect(0, lastBaseline, view.width, view.height).also { offsetDescendantRectToMyCoords(view, it) }
            }
            val welcome = WelcomeView(context) {}
            val signIn = SetupView(context, false, {}, {}, {}).apply { show("", "", "Sign in", canSkip = true) }
            val access = SetupView(context, true, {}, {}, {}).apply { show("Apps", "", "Enable app access", true) }
            val next = welcome.footer("Next")
            assertEquals(height - context.dp(24), next.bottom)
            assertEquals(next, signIn.footer(context.getString(R.string.glasses_testing)))
            assertEquals(signIn.footer("Sign in"), access.footer("Enable app access"))
            assertEquals(next, access.footer("Skip for now"))
        }
    }

    @Test fun galaxyGuideKeepsSettingsAndRetryActionsDistinct() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for (profile in AccessGuide.entries.filter { it != AccessGuide.ANDROID }) {
                val config = Configuration(context.resources.configuration).apply { setLocale(Locale.KOREA) }
                val korean = context.createConfigurationContext(config)
                val taps = mutableListOf<String>()
                val view = SetupView(korean, true, {}, { taps.add("access") }, { taps.add("skip") })
                fun press(label: String) {
                    val button = view.descendants().filterIsInstance<Button>().single { it.text == label }
                    assertEquals(View.VISIBLE, button.visibility)
                    assertTrue(button.performClick())
                }
                fun help(retry: Boolean) = view.showAccessHelp(retry, { taps.add("info") }, { taps.add("guide") }, profile)
                view.show("I can use any app you ask me to", "", "Enable app access", canSkip = true)
                assertTrue(view.descendants().none { it is VideoView })
                press("Skip for now")
                press("Enable app access")
                help(false)
                help(false)
                press("Open Accessibility")
                press("Open App info")
                help(true)
                assertTrue(view.descendants().none { it is VideoView })
                assertTrue(view.descendants().filterIsInstance<TextView>().any { "Scroll to Installed apps" in it.text })
                press("Open Accessibility")
                press("Still blocked?")
                help(false)
                press("Open App info")
                assertEquals(listOf("skip", "access", "access", "info", "access", "guide", "info"), taps)
            }
        }
    }

    @Test fun welcomeSurvivesRecreationAndRequiresSignIn() = withSetup(false, false) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.recreate()
            scenario.awaitText("Hi, I'm Dash.")
            scenario.awaitText(context.getString(R.string.welcome_detail))
            scenario.onActivity { a ->
                assertTrue(a.button("Join the iOS waitlist").isEnabled)
                a.button("Next").performClick()
            }
            scenario.awaitText("Sign in with OpenAI")
            scenario.onActivity { a ->
                assertTrue(a.button("Sign in with OpenAI").isEnabled)
                assertTrue(a.button("Sign in").isEnabled)
                assertFalse(a.button("Connect Dan glasses (in testing)").isEnabled)
                assertTrue(a.controls().none { it is Button && it.text == "Skip for now" })
                a.controls().single { it.contentDescription == "Back" }.performClick()
                assertTrue(a.button("Next").isShown)
            }
        }
    }

    @Test fun signedOutGlassesOfferScanningAndLocalWakeButNotRealtime() = withSetup(true, false) {
        ActivityScenario.launch(GlassesActivity::class.java).use { scenario ->
            scenario.awaitText("Scan nearby")
            scenario.onActivity { a ->
                assertFalse(a.button("Enable OpenAI Realtime").isEnabled)
                assertTrue(a.controls().filterIsInstance<TextView>().any {
                    "Sign in to Dash" in it.text && "local “Hey Dani”" in it.text
                })
                assertTrue(a.controls().none { it is EditText })
            }
        }
    }

    @Test fun chatGptSignInAloneDirectsGlassesUsersToTheApiKeyMenu() = withSetup(true, true, true) {
        assumeFalse(OpenAiVoice.hasKey(context))
        ActivityScenario.launch(GlassesActivity::class.java).use { scenario ->
            scenario.onActivity { a ->
                assertFalse(a.button("Enable OpenAI Realtime").isEnabled)
                assertTrue(a.controls().filterIsInstance<TextView>().any { "More options → OpenAI API key" in it.text })
                assertTrue(a.controls().none { it is EditText })
            }
        }
    }

    @Test fun glassesRequirePaidVoiceConsentAndDisablingKeepsThePhoneKey() {
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences("test-glasses-$name", mode)
        }
        val login = isolated.getSharedPreferences("account", Context.MODE_PRIVATE)
        val openai = isolated.getSharedPreferences("openai", Context.MODE_PRIVATE)
        try {
            login.edit().clear().commit()
            OpenAiVoice.setKey(isolated, "sk-" + "x".repeat(48))
            val encrypted = checkNotNull(openai.getString("key", null))
            val settings = VoiceSettings(isolated)
            assertTrue(settings.keyAvailable)
            assertFalse(settings.hasKey)
            login.edit().putString("session", "test-only").commit()
            assertFalse(settings.hasKey)
            settings.enable()
            assertTrue(settings.hasKey)
            assertEquals(encrypted, openai.getString("key", null))
            settings.clear()
            assertFalse(settings.hasKey)
            assertFalse(login.contains("glassesVoice"))
            assertEquals(encrypted, openai.getString("key", null))
        } finally {
            context.deleteSharedPreferences("test-glasses-account")
            context.deleteSharedPreferences("test-glasses-openai")
        }
    }

    @Test fun failedGlassesConsentSaveRestoresThePreviousChoice() {
        val name = "test-failed-glasses-consent"
        val stored = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        // A failed commit still updates Android’s in-memory map.
        val failing = object : SharedPreferences by stored {
            override fun edit(): SharedPreferences.Editor {
                val editor = stored.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                        editor.putBoolean(key, value)
                        return this
                    }
                    override fun remove(key: String): SharedPreferences.Editor {
                        editor.remove(key)
                        return this
                    }
                    override fun commit(): Boolean {
                        editor.apply()
                        return false
                    }
                }
            }
        }
        try {
            for (enable in listOf(true, false)) {
                if (enable) stored.edit().remove("glassesVoice").commit()
                else stored.edit().putBoolean("glassesVoice", true).commit()
                try {
                    VoiceSettings.saveConsent(failing, enable)
                    fail("Saving consent must report the disk failure")
                } catch (_: IllegalStateException) {
                    if (enable) assertFalse(stored.contains("glassesVoice"))
                    else assertTrue(stored.getBoolean("glassesVoice", false))
                }
            }
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun phoneReviewCannotExtendTheOriginalDeadline() {
        var now = 100L
        val task = PhoneTask("Open Maps") { now }
        assertNull(task.takeReview())
        assertFalse(task.approve())
        now += 89_999
        assertTrue(task.requestReview())
        assertFalse(task.approve())
        val displayed = checkNotNull(task.takeReview())
        assertNull(task.pendingText)
        assertNull(task.takeReview())
        assertNull(displayed.approvedText)
        now++
        assertFalse(displayed.approve())
        assertNull(displayed.approvedText)
    }

    @Test fun phoneReviewIsRevocableThroughProjectionConsent() {
        var now = 0L
        fun displayed(): PhoneTask {
            val task = PhoneTask("Open Maps") { now }
            assertTrue(task.requestReview())
            return checkNotNull(task.takeReview())
        }
        val cancelled = displayed()
        cancelled.cancellation.cancel()
        assertFalse(cancelled.approve())
        val disconnected = displayed()
        assertTrue(disconnected.approve())
        assertFalse(disconnected.approve())
        assertEquals("Open Maps", disconnected.approvedText)
        disconnected.cancellation.cancel()
        assertNull(disconnected.approvedText)
        val waitingForAndroid = displayed()
        now = 89_999
        assertTrue(waitingForAndroid.approve())
        now++
        assertNull(waitingForAndroid.approvedText)
    }

    @Test fun deniedSessionReplacesStartOnHomeAcrossRotation() = withSetup(true, true, true) {
        // Session startup has already sent the activity to the background.
        InstrumentationRegistry.getInstrumentation().runOnMainSync { MainActivity.dashDenied() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun checkHome() = scenario.onActivity { activity ->
                val home = activity.window.decorView.descendants().filterIsInstance<HomeView>().single()
                val texts = home.descendants().filterIsInstance<TextView>().map { it.text.toString() }.toList()
                assertTrue(context.getString(R.string.dash_access_title) in texts)
                val eligibility = home.descendants().filterIsInstance<TextView>().single {
                    it.text.toString() == context.getString(R.string.dash_access_detail)
                }
                assertTrue(eligibility.isShown)
                assertTrue(eligibility.movementMethod is LinkMovementMethod)
                assertEquals("https://openai.com/index/meet-skydive/", eligibility.urls.single().url)
                assertTrue(context.getString(R.string.switch_account) in texts)
                assertFalse("Back to home" in texts)
                assertTrue(home.descendants().none { it is Button && it.text == "Start" && it.parent is View &&
                    (it.parent as View).visibility == View.VISIBLE })
            }
            checkHome()
            scenario.recreate()
            checkHome()
            assertEquals("test-only", account.getString("session", null))
        }
    }

    @Test fun skipPersistsAndStartCanRecoverAccess() = withSetup(true, true) {
        assumeFalse(DashWindows.instance != null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.awaitText("I can use any app you ask me to")
            scenario.awaitText(context.getString(R.string.enable_controls, context.getString(R.string.controls_name)))
            scenario.onActivity { a ->
                assertTrue(a.controls().none { it is VideoView })
                assertTrue(a.button("Enable app access").isEnabled)
                a.button("Skip for now").performClick()
            }
            scenario.awaitText("Start")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { a ->
                assertTrue(setup.getBoolean("finished", false))
                assertEquals(1, a.controls().filterIsInstance<Button>().count())
                assertTrue(a.controls().none { it is EditText })
                val start = a.button("Start")
                assertEquals("Start Dash with voice", start.contentDescription)
                assertTrue(start.isLongClickable)
                start.performClick()
                assertTrue(a.button("Enable app access").isEnabled)
                a.button("Skip for now").performClick()
                assertTrue(a.button("Start").isEnabled)
            }
        }
    }

    @Test fun bothShortcutsOpenTheSameMenuBelowMoreOptions() = withSetup(true, true, true) {
        for (longPress in listOf(false, true)) {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { a ->
                    val anchor = a.controls().single { it.contentDescription == "More options" }
                    if (longPress) assertTrue(a.button("Start").performLongClick())
                    else assertTrue(anchor.performClick())
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { a ->
                    val list = WindowInspector.getGlobalWindowViews().asSequence()
                        .flatMap { it.descendants() }.filterIsInstance<ListView>().single { it.isShown }
                    val labels = (0 until list.count).map { (list.getItemAtPosition(it) as MenuItem).title }
                    assertEquals(listOf("Connect Dan glasses", "Add Widget to Home", "Add to Quick Settings",
                        "Vault", "OpenAI API key", "Replay setup", "Switch account or workspace", "Sign out"), labels)
                    val anchor = a.controls().single { it.contentDescription == "More options" }
                    val buttonPosition = IntArray(2).also(anchor::getLocationOnScreen)
                    val menuPosition = IntArray(2).also(list::getLocationOnScreen)
                    val gap = menuPosition[1] - buttonPosition[1] - anchor.height
                    assertTrue("Gap below the options button was $gap px", gap in 0..a.dp(16))
                    val replay = labels.indexOf("Replay setup")
                    assertTrue(list.performItemClick(list.getChildAt(replay), replay, list.getItemIdAtPosition(replay)))
                    assertFalse("The popup should close immediately", list.isAttachedToWindow)
                }
                scenario.onActivity { a -> assertTrue(a.controls().any { it is WelcomeView }) }
            }
        }
    }

    @Test fun widgetOfferAppearsAtMostOnceAndSkipsExistingWidgets() = withSetup(true, true, true) {
        setup.edit().remove("widget_offer").commit()
        val manager = AppWidgetManager.getInstance(context)
        val provider = android.content.ComponentName(context, StartWidget::class.java)
        assertFalse(StartWidget.takeOffer(context, setup))
        StartWidget.sessionCompleted(context)
        assertEquals(manager.isRequestPinAppWidgetSupported && manager.getAppWidgetIds(provider).isEmpty(),
            StartWidget.takeOffer(context, setup))
        StartWidget.sessionCompleted(context)
        assertFalse(StartWidget.takeOffer(context, setup))
    }

    @Test fun quickSettingsTileIsDiscoverableAndSystemProtected() {
        val query = Intent(TileService.ACTION_QS_TILE).setPackage(context.packageName)
        val service = context.packageManager.queryIntentServices(query, PackageManager.GET_META_DATA).single().serviceInfo
        assertTrue(service.metaData.getBoolean(TileService.META_DATA_TOGGLEABLE_TILE))
        assertEquals(StartTile::class.java.name, service.name)
        assertTrue(service.exported)
        assertEquals(android.Manifest.permission.BIND_QUICK_SETTINGS_TILE, service.permission)
        val start = StartWidget.startIntent(context)
        assertTrue(start.isActivity)
        assertTrue(start.isImmutable)
    }

    @Test fun liveWidgetIsInvisibleAndInertUntilJoyReturns() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val idle = StartWidget.views(context, live = false)
            val live = StartWidget.views(context, live = true)
            val widget = idle.apply(context, FrameLayout(context))
            fun checkIdle() {
                assertEquals(View.VISIBLE, widget.visibility)
                assertEquals("Start Dash", widget.contentDescription)
                assertTrue(widget.hasOnClickListeners())
            }
            checkIdle()
            live.reapply(context, widget)
            assertEquals(View.INVISIBLE, widget.visibility)
            assertNull(widget.contentDescription)
            assertFalse(widget.hasOnClickListeners())
            assertFalse(widget.performClick())
            idle.reapply(context, widget)
            checkIdle()
        }
    }

    @Test fun widgetRequestsOneCellAndUsesTheSameAccessGate() = withSetup(true, true, true) {
        assumeFalse(DashWindows.instance != null)
        val provider = AppWidgetManager.getInstance(context).installedProviders
            .single { it.provider.packageName == context.packageName }
        assertEquals(context.getString(R.string.app_name), context.applicationInfo.loadLabel(context.packageManager).toString())
        assertEquals("Start Dash", provider.loadLabel(context.packageManager))
        assertEquals("Start a Dash session.", provider.loadDescription(context).toString())
        assertEquals(1, provider.targetCellWidth)
        assertEquals(1, provider.targetCellHeight)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { a ->
                val widget = StartWidget.views(a, live = true).apply(a, FrameLayout(a))
                assertFalse(widget.performClick())
                StartWidget.views(a).reapply(a, widget)
                assertTrue(widget.performClick())
            }
            scenario.awaitText("Enable app access")
            scenario.onActivity { it.button("Skip for now").performClick() }
            scenario.recreate()
            scenario.onActivity { assertTrue(it.button("Start").isEnabled) }
        }
    }
}
