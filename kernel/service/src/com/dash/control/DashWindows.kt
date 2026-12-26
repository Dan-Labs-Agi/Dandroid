package com.dash.control

import com.dash.agent.safety.PayApps
import com.dash.agent.safety.SafetyLists
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.*
import android.view.inputmethod.EditorInfo
import com.dash.MainActivity
import com.dash.StartWidget

class DashWindows : AccessibilityService() {
    companion object {
        var instance: DashWindows? = null
            private set
        /** Until when a voice session that a payment app ended is started again on connecting. */
        internal var resumeBy = 0L
    }
    // A UPI app installed while Dash Controls is on counts from then, not from the next connect.
    private val installed = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = PayApps.refresh(context)
    }
    // Registered for the life of the service, not of a connection, so each unregister has its register.
    override fun onCreate() {
        super.onCreate()
        registerReceiver(installed, IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") },
            RECEIVER_NOT_EXPORTED)
    }
    override fun onDestroy() {
        unregisterReceiver(installed)
        super.onDestroy()
    }
    override fun onServiceConnected() {
        instance = this
        // Android remembers the request across a killed app, and no session survives one.
        watchContent(false)
        try {
            PayApps.refresh(this)
            PayWatch.finished(this)
            // Switched on over a payment app that is already open: no window event will come for it.
            windows.firstNotNullOfOrNull { it.root?.packageName?.toString()?.takeIf { app -> app in SafetyLists.paymentPackages } }
                ?.let { return stepAside(it) }
            // Restore the widget if Android killed the previous process before the session could end.
            StartWidget.refresh(this)
            MainActivity.update()
            // Android restarts this service after the app is killed: bring the glasses back too.
            com.dash.glasses.GlassesService.resume(this)
            if (SystemClock.elapsedRealtime() < resumeBy) {
                resumeBy = 0L
                try {
                    startForegroundService(Intent(this, DashForeground::class.java).setAction(DashForeground.CUSTOM_VOICE)
                        .putExtra(DashForeground.RESUMED, true))
                } catch (e: IllegalStateException) {
                    PayWatch.askTap(this)
                }
            }
        } catch (e: RuntimeException) {
            // A startup side effect must not crash this service. Android will not rebind it until toggled.
            android.util.Log.w("Dash", "Dash Controls connected, but startup refresh failed", e)
        }
    }
    override fun onUnbind(intent: Intent): Boolean {
        dismissEndAlert()
        binding = null
        instance = null
        DashForeground.active?.end()
        MainActivity.update()
        return super.onUnbind(intent)
    }
    override fun onInterrupt() { DashForeground.active?.end() }
    // The repeats and the release of a consumed press are consumed too, so no app sees half a key.
    private var stopKey = false
    /** Volume down stops a running request. At any other time the key is the phone's own. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
            stopKey = DashForeground.active?.stopRequest() == true
        return stopKey
    }
    /**
     * Android refreshes this service's cached copy of the screen only from the events it delivers here, so
     * without content events a reading after a tap can be the screen from before it. They are many, so
     * they are asked for only while a session reads the screen.
     */
    internal fun watchContent(on: Boolean) {
        val info = serviceInfo ?: return
        val type = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        info.eventTypes = if (on) info.eventTypes or type else info.eventTypes and type.inv()
        serviceInfo = info
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // Delivery alone has already refreshed the cached tree.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            DashForeground.active?.contentAt = SystemClock.elapsedRealtime()
            return
        }
        // Payment apps refuse to run while another app can read or capture the screen, open session or not.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.packageName?.toString() in SafetyLists.paymentPackages) return stepAside(event.packageName.toString())
        val active = DashForeground.active ?: return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) return active.scrolled(event.packageName?.toString())
        // A banner that comes and goes between two looks at the windows still sends this.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) active.windowsMoved()
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) active.interruptInput()
        active.observe()
    }

    /**
     * Ends any session and switches Dash Controls off, so the payment app finds nothing reading or capturing the
     * screen. [PayWatch] switches it back on if the owner has granted that; otherwise the notice leads to the switch.
     */
    private fun stepAside(app: String) {
        DashForeground.active?.endForPayment(app)
        com.dash.glasses.GlassesService.current?.stepAside()
        // Before disableSelf: Android lets a bound accessibility service start a foreground service.
        if (!PayWatch.start(this, app)) PayWatch.askOwner(this)
        disableSelf()
    }

    // The non-interactive pill outlives the foreground session.
    private var endAlert: View? = null

    internal fun dismissEndAlert() {
        val banner = endAlert ?: return
        endAlert = null
        if (banner.parent != null) getSystemService(WindowManager::class.java)?.removeViewImmediate(banner)
    }

    internal fun keepEndPill(pill: View, durationMs: Long) {
        dismissEndAlert()
        endAlert = pill
        pill.postDelayed({ if (endAlert === pill) dismissEndAlert() }, durationMs)
    }

    // Some editors offer an Android input connection without exposing a view tree.
    // A new input session retires old pictures, even for two fields in the same window.
    class Binding(val window: Int, val app: String) {
        fun matches(id: Int, pkg: String?, type: Int) =
            window == id && app.isNotBlank() && app == pkg &&
                type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT && !DashEditor.sensitive(type)
    }
    private var binding: Binding? = null

    internal fun clearBinding() { binding = null }

    override fun onCreateInputMethod() = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            val active = DashForeground.active ?: return
            val window = windows.firstOrNull { it.isFocused }
            binding = if (window != null && window.isActive && attribute.packageName != null)
                Binding(window.id, attribute.packageName) else null
            active.observe()
        }
        override fun onFinishInput() {
            super.onFinishInput()
            binding = null
            DashForeground.active?.observe()
        }
    }

    /**
     * A small JPEG of the focused app's own window, or null. Only that window: a notification, a call banner or
     * another app drawn over it is not in the picture. Android 13 can only photograph the whole display, so it
     * gets no picture; nor does a protected window.
     */
    /** Where the window that [jpeg] pictures is on the screen. */
    fun appBounds(): android.graphics.Rect? = windows.firstOrNull { it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        ?.let { window -> android.graphics.Rect().also(window::getBoundsInScreen) }

    suspend fun jpeg(): ByteArray? = kotlinx.coroutines.suspendCancellableCoroutine { done ->
        fun end(bytes: ByteArray?) { if (done.isActive) done.resumeWith(Result.success(bytes)) }
        try {
            val window = windows.firstOrNull { it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            if (android.os.Build.VERSION.SDK_INT < 34 || window == null) end(null)
            else takeScreenshotOfWindow(window.id, java.util.concurrent.Executor { kotlinx.coroutines.Dispatchers.Default.dispatch(kotlin.coroutines.EmptyCoroutineContext, it) }, object : TakeScreenshotCallback {
                override fun onSuccess(shot: ScreenshotResult) = end(runCatching {
                    val full = android.graphics.Bitmap.wrapHardwareBuffer(shot.hardwareBuffer, shot.colorSpace)!!
                    val copy = full.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    val small = android.graphics.Bitmap.createScaledBitmap(copy, 576, 576 * copy.height / copy.width, true)
                    java.io.ByteArrayOutputStream().also { small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 60, it) }
                        .toByteArray().also { full.recycle(); copy.recycle(); small.recycle() }
                }.also { shot.hardwareBuffer.close() }.getOrNull())
                override fun onFailure(error: Int) = end(null)
            })
        } catch (_: RuntimeException) {
            end(null)
        }
    }

    /**
     * The windows on the main display, each with whether its touchable area holds one of [spots] (screen pixels).
     * Empty when they cannot be read, which [Panes] takes as "do not touch".
     */
    internal fun panes(spots: List<Pair<Int, Int>>): List<Pane> = runCatching {
        windows.filter { it.displayId == 0 }.map { window ->
            val area = android.graphics.Region().also(window::getRegionInScreen)
            val box = area.bounds
            Pane(window.layer, window.type == AccessibilityWindowInfo.TYPE_SYSTEM, window.isFocused,
                listOf(box.left, box.top, box.right, box.bottom), spots.any { (x, y) -> area.contains(x, y) },
                window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD)
        }
    }.getOrDefault(emptyList())

    data class Target(val id: Int, val app: String, val keyboard: Int?, val editor: AccessibilityNodeInfo?,
                      val input: Binding? = null)
    fun target(): Target? {
        if (instance !== this || getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked ||
            !getSystemService(PowerManager::class.java)!!.isInteractive) return null
        val all = windows
        val focused = all.firstOrNull { it.isFocused } ?: return null
        if (focused.displayId != 0) return null
        if (binding?.window != focused.id) binding = null
        val root = focused.root
        // A system window must identify itself through its tree, never a stale editor binding.
        if (focused.type != AccessibilityWindowInfo.TYPE_APPLICATION && root == null) return null
        val input = if (root == null) {
            val bound = binding ?: return null
            val ime = inputMethod ?: return null
            val info = ime.currentInputEditorInfo ?: return null
            if (!focused.isActive || !ime.currentInputStarted || ime.currentInputConnection == null ||
                !bound.matches(focused.id, info.packageName, info.inputType)) return null
            bound
        } else null
        val pkg = root?.packageName?.toString() ?: input?.app ?: return null
        if (pkg == packageName || !navigationAllowed(focused.type, pkg, root)) return null
        val field = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (field != null && (field.isPassword || DashEditor.sensitive(field.inputType))) return null
        return Target(focused.id, pkg, all.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.id,
            field?.takeIf { it.isEditable }, input)
    }
}

// Match specific panel contents because System UI also owns confirmation dialogs.
private val systemPanelIds = listOf(
    "notification_stack_scroller", "qs_panel", "quick_settings_panel",
    "volume_panel_expand_view_contents"
)

private fun AccessibilityNodeInfo.isNavigationPanel(): Boolean {
    if (systemPanelIds.any { findAccessibilityNodeInfosByViewId("com.android.systemui:id/$it").isNotEmpty() })
        return true

    // Compose exposes VolumePanel on a virtual node that Android's ID search can miss.
    // Look only near the root so unrelated dialogs never require a full tree walk.
    val pending = ArrayDeque<AccessibilityNodeInfo>()
    pending.add(this)
    var remaining = 24
    while (pending.isNotEmpty()) {
        val node = pending.removeFirst()
        if (node.viewIdResourceName == "com.android.systemui:id/VolumePanel") return true
        for (i in 0 until minOf(node.childCount, remaining)) {
            remaining--
            node.getChild(i)?.let(pending::addLast)
        }
    }
    return false
}

internal fun navigationAllowed(type: Int, pkg: String, root: AccessibilityNodeInfo?): Boolean {
    if (type != AccessibilityWindowInfo.TYPE_APPLICATION && type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
    return when (pkg) {
        "com.android.systemui" -> root?.isNavigationPanel() == true
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller" -> false
        else -> type == AccessibilityWindowInfo.TYPE_APPLICATION
    }
}

/** One window on the screen, as much as a touch needs to know about it. [covers]: its touchable area holds a touched point. */
internal data class Pane(val layer: Int, val system: Boolean, val focused: Boolean, val bounds: List<Int>, val covers: Boolean,
                         val keyboard: Boolean = false)

/**
 * Whether a touch meant for the focused app would reach it. A notification banner, a call screen or another app's
 * bubble is a window of its own above the app: the app's own tree, which every other check reads, never shows it.
 */
internal object Panes {
    /** A window above the focused one holds a touched point, or there is no focused window to touch. */
    fun covered(panes: List<Pane>): Boolean {
        val own = panes.firstOrNull { it.focused } ?: return true
        // The keyboard is where it always is, and the reading already knows about it.
        return panes.any { !it.focused && !it.keyboard && it.layer > own.layer && it.covers }
    }

    /** Where the system's own windows are. A banner that comes, goes or grows changes this. */
    fun system(panes: List<Pane>): Set<List<Int>> = panes.filter { it.system }.map { it.bounds }.toSet()

    /** Before a touch. [moved]: the system's windows came, went or moved since the screen the touch was planned on was read. */
    fun clear(panes: List<Pane>, moved: Boolean) = !covered(panes) && !moved

    /**
     * After a touch, at the next reading: another app is in front and the system's windows came or went since
     * just before the touch. An app opened by the control that was touched changes no system window.
     */
    fun strayed(appAtTouch: String?, appNow: String, moved: Boolean) = appAtTouch != null && appNow != appAtTouch && moved

    /** After a touch: a system window now holds a touched point, so the touch may have landed on it. */
    fun taken(panes: List<Pane>) = panes.any { it.system && it.covers }
}
