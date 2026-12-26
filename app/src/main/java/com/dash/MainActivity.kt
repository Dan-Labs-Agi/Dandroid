package com.dash

import android.Manifest
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.*
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.inputmethod.EditorInfo
import com.dash.agent.vault.Vault
import com.dash.agent.vault.VaultActivity
import com.dash.agent.vault.VaultUnlock
import com.dash.agent.voice.GeminiVoice
import com.dash.agent.voice.LocalVoice
import com.dash.agent.voice.OpenAiVoice
import com.dash.art.*
import com.dash.glasses.GlassesActivity
import com.dash.glasses.GlassesService
import com.dash.glasses.PhoneTask
import com.dash.glasses.VoiceSettings
import com.dash.control.CustomConversation
import com.dash.control.CustomTask
import com.dash.control.DashForeground
import com.dash.control.DashWindows
import com.dash.control.LiveProvider
import com.dash.control.Routes
import com.dash.update.Updates
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.net.UnknownHostException

class MainActivity : ComponentActivity() {
    // Only the state-checked loopback request can authenticate the user.
    private val authTab = AuthTabIntent.registerActivityResultLauncher(this) { result ->
        if (result.resultCode == AuthTabIntent.RESULT_CANCELED) cancelCallback?.invoke()
    }
    private enum class Page { WELCOME, SIGN_IN, ACCESS, HOME }
    private val login by lazy { ChatLogin(applicationContext) }
    /** Signed in to whichever model runs sessions. [login] is only the ChatGPT account. */
    private val signedIn get() = LiveProvider.ready(this)
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = DashForeground.active != null
    // Offline mode: the user's choice, forced on whenever there is no usable network.
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java)!! }
    private var networkUp = true
    private val networkWatch = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { networkChanged() }
        override fun onLost(network: Network) { networkChanged() }
    }
    private val connected get() = DashWindows.instance != null
    private val controls by lazy { ComponentName(this, DashWindows::class.java) }
    private val accessGuide = AccessGuide.current()
    // A service can still be enabled while Android is rebinding it after an update.
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = OnBackInvokedCallback { goBack() }
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var awaitingLogin = false
    private enum class AccessStep { INTRO, GUIDE, RETRY }
    private var accessStep = AccessStep.INTRO
    private var accessDenied = false
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
        set(value) {
            if (field == value) return
            field = value
            phoneInputs += if (value) 1 else -1
        }
    private val canStart get() = page == Page.HOME && !accessDenied && !signing && !live && !pendingStart
    // A reviewed request never comes from an Intent or saved state.
    private var approvedTask: PhoneTask? = null
    private var customTask: String? = null
    private var customMicPermission: ((Boolean) -> Unit)? = null
    private val customSelected get() = LiveProvider.current(this) == LiveProvider.CUSTOM
    private val onlineRequest get() = if (approvedTask == null) SCREEN else GLASSES_SCREEN
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        CustomConversation.active.keptIn(this)
        if (CustomEndpointSettings.seedFromBuild(this)) LiveProvider.choose(this, LiveProvider.CUSTOM)
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2).coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        awaitingLogin = state?.getBoolean("awaitingLogin") ?: signing
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        accessDenied = state?.getBoolean("accessDenied") == true
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        val saved = state?.getString("page")?.let(Page::valueOf)
        show(when {
            live -> Page.HOME
            saved != null -> saved
            !setup.getBoolean("welcomed", false) -> Page.WELCOME
            !signedIn -> Page.SIGN_IN
            !customSelected && !setup.getBoolean("finished", false) -> Page.ACCESS
            else -> Page.HOME
        })
        if (state == null) {
            val app = applicationContext
            loginScope.launch {
                if (runCatching { GoogleAccount.expired(app) }.getOrDefault(false))
                    withContext(Dispatchers.Main) { visible.value?.refresh() }
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("awaitingLogin", awaitingLogin)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("accessDenied", accessDenied)
        out.putBoolean("widgetStart", widgetStart)
        val canRestoreStart = approvedTask == null && customTask == null
        out.putBoolean("pendingStart", pendingStart && canRestoreStart)
        out.putLong("controlsDeadline", if (canRestoreStart) controlsWait.deadline else 0L)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        pages.removeAllViews()
        val screen = when (next) {
            Page.WELCOME -> WelcomeView(this, ::joinIosWaitlist) {
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.SIGN_IN)
            }
            Page.SIGN_IN -> SetupView(this, false, ::goBack, ::signIn, ::editCustomEndpoint,
                getString(R.string.google_sign_in) to ::googleSignIn)
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(this, {
                when {
                    DashForeground.active != null -> DashForeground.active?.end()
                    else -> startVoice()
                }
            }, ::options)
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        container.scrollTo(0, 0)
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        if (next == Page.SIGN_IN || next == Page.ACCESS)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        refresh()
    }

    private fun goBack() {
        when (page) {
            Page.SIGN_IN -> show(Page.WELCOME)
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> if (pendingStart) skip() else show(Page.SIGN_IN)
                }
            }
            else -> Unit
        }
    }

    private fun clearStart() {
        pendingStart = false
        controlsWait.deadline = 0L
        approvedTask?.cancellation?.cancel()
        approvedTask = null
        customTask = null
    }

    private fun refresh() {
        approvedTask?.let {
            if (!it.valid || signing || live) clearStart()
        }
        if (page == Page.HOME && denialPending && !live) {
            denialPending = false
            accessDenied = true
            widgetStart = false
            clearStart()
            awaitingLogin = false
            signInError = null
            offerWidget = false
        }
        if (page == Page.SIGN_IN && awaitingLogin && signedIn) {
            awaitingLogin = false
            return show(Page.ACCESS)
        }
        if ((page == Page.ACCESS || page == Page.HOME) && !signedIn && !live) {
            clearStart()
            return show(Page.SIGN_IN)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return finishSetup()
        when (val view = current) {
            is SetupView -> if (page == Page.SIGN_IN) {
                if (finishingLogin) view.show("", "", "Finishing sign-in…", busy = true)
                else if (signing) view.show("", "Finish sign-in in your browser, then return here.",
                    if (browserUrl == null) "Opening sign-in…" else "Continue sign-in", busy = browserUrl == null)
                else view.show("", signInError.orEmpty(),
                    getString(if (login.signedIn) R.string.openai_continue else R.string.openai_sign_in), canSkip = true)
            } else {
                val title = "I can use any app you ask me to"
                val controls = getString(R.string.controls_name)
                if (controlsEnabled) view.show(title, "You can turn off $controls in Accessibility at any time.", "Continue")
                else if (accessStep != AccessStep.INTRO)
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide, accessGuide)
                else view.show(title, getString(R.string.enable_controls, controls),
                    "Enable app access", canSkip = true)
            }
            is HomeView -> {
                if ((accessDenied || awaitingLogin) && !live) {
                    if (signing || (accessDenied && (!awaitingLogin || signInError != null))) {
                        return view.showAccount(signing, finishingLogin, browserUrl != null, signInError, denialReason, ::signIn)
                    }
                    message = signInError.orEmpty()
                    awaitingLogin = false
                    accessDenied = false
                }
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    val answer = controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)
                    when (StartStep.next(answer, customSelected, customTask != null || approvedTask != null)) {
                        StartStep.SETUP -> return show(Page.ACCESS)
                        StartStep.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        StartStep.LISTEN -> startTalk()
                        StartStep.RUN_TASK -> runCustomTask()
                        StartStep.VOICE -> requestVoicePermissions()
                        StartStep.SHARE -> share()
                        StartStep.TIMEOUT -> {
                            clearStart()
                            message = getString(R.string.controls_timeout)
                            // A crashed accessibility service stays dead until the user toggles it. Start cannot revive it.
                            if (isServiceEnabled(contentResolver, controls)) openControlsToggle()
                        }
                        StartStep.NONE -> Unit
                    }
                }
                // The widget offer is made once, so it waits until this message is gone.
                val off = StartStep.controlsOff(customSelected, controlsEnabled,
                    live || pendingStart || controlsWait.deadline != 0L, message)
                if (!off && !widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val action: (() -> Unit)? = when {
                    live || pendingStart -> null
                    message.isNotEmpty() -> if (customSelected && message == typeOffer) ::promptConversation else null
                    off -> ::openControlsToggle
                    offerWidget -> ::addWidget
                    else -> null
                }
                val status = when {
                    controlsWait.deadline != 0L -> getString(R.string.controls_wait)
                    off -> getString(R.string.controls_off, getString(R.string.controls_name))
                    action != null && message.isEmpty() -> getString(R.string.add_widget)
                    else -> message
                }
                view.show(live, pendingStart, status, action, DashForeground.active?.listening == true,
                    getString(R.string.model_menu, LiveProvider.current(this).label))
                if (visible.value === this && canStart && dialog == null) GlassesService.current?.takeReview()?.let { review ->
                    // A spoken glasses task was already confirmed by voice: go straight to screen sharing.
                    if (!customSelected && review.auto && reviewOnline() && signedIn && review.approve()) startVoice(review)
                    else showTaskReview(review)
                }
            }
        }
    }

    private fun openSignIn(uri: Uri): Boolean {
        val browser = CustomTabsClient.getPackageName(this, null)
        if (browser != null && CustomTabsClient.isAuthTabSupported(this, browser)) {
            val tab = AuthTabIntent.Builder().build()
            tab.intent.setPackage(browser)
            try {
                tab.launch(authTab, uri, ChatLogin.RETURN_SCHEME)
                return true
            } catch (_: ActivityNotFoundException) {
                // The browser may have changed since the capability check.
            }
        }
        startActivity(Intent(Intent.ACTION_VIEW, uri))
        return false
    }

    private class ConsentCleanupFailed(cause: Exception) : Exception(cause)

    private fun signIn() {
        val switching = page == Page.HOME
        if (switching) GlassesService.current?.stopEverything()
        if (!switching) LiveProvider.choose(this, LiveProvider.OPENAI)
        if (!switching && login.signedIn) return show(Page.ACCESS)
        awaitingLogin = true
        if (signing) {
            try {
                browserUrl?.let { openSignIn(it) }
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
            }
            return
        }
        signing = true
        signInError = null
        refresh()
        val auth = login
        val app = applicationContext
        val service = Intent(app, SignInService::class.java)
        fun finishCallback() {
            if (cancelCallback == null) return
            cancelCallback = null
            browserUrl = null
            app.stopService(service)
        }
        loginScope.launch {
            val failure = runCatching {
                auth.login(switching = switching, openBrowser = { uri, cancel ->
                    withContext(Dispatchers.Main) {
                        val activity = awaitActivity()
                        activity.startForegroundService(service)
                        cancelCallback = cancel
                        browserUrl = uri
                        activity.openSignIn(uri)
                    }
                }, awaitReturn = {
                    withContext(Dispatchers.Main) {
                        finishCallback()
                        finishingLogin = true
                        visible.value?.refresh()
                        awaitActivity()
                        // A connection made while the browser was open still belongs to the old account.
                        if (switching) GlassesService.current?.stopEverything()
                    }
                    // Revoke before ChatLogin can commit another account or workspace.
                    try {
                        VoiceSettings(app).clear()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        throw ConsentCleanupFailed(e)
                    }
                })
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                finishCallback()
                signing = false
                if (failure == null) {
                    if (switching) GlassesService.current?.stopEverything()
                    else GlassesService.current?.credentialsChanged()
                }
                finishingLogin = false
                signInError = when (failure) {
                    null -> null
                    is ActivityNotFoundException -> "A web browser is required."
                    is ConsentCleanupFailed -> "Couldn’t turn off glasses voice. Check phone storage and try again."
                    is ChatLogin.Denied -> "Sign-in didn’t complete. Try again."
                    is UnknownHostException -> "Couldn’t reach OpenAI. Check your connection and try again."
                    is TimeoutCancellationException, is java.net.SocketTimeoutException -> "Sign-in timed out. Try again."
                    is ChatLogin.ExchangeFailed -> "OpenAI couldn’t complete sign-in (HTTP ${failure.status}). Try again."
                    else -> "Sign-in didn’t finish. Check your browser and try again."
                }
                if (failure != null) android.util.Log.w("Dash", "Sign-in failed: " + failure.javaClass.simpleName)
                visible.value?.refresh()
            }
        }
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Dash, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        openControlsToggle()
        accessStep = AccessStep.GUIDE
    }

    private fun openControlsToggle() {
        try {
            // Stock Settings scrolls to and highlights this preference. Other Settings apps can ignore it.
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", controls.flattenToString()))
            val hint = if (accessGuide == AccessGuide.ANDROID) R.string.controls_hint else R.string.galaxy_hint
            Toast.makeText(this, getString(hint, getString(R.string.controls_name)),
                Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        clearStart()
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        show(Page.HOME)
        if (pendingStart) {
            if (customSelected) {
                controlsWait.begin(SystemClock.uptimeMillis())
                refresh()
            } else {
                pendingStart = false
                startVoice(approvedTask)
            }
        }
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this).setTitle(R.string.add_widget).setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openGlasses() {
        startActivity(Intent(this, GlassesActivity::class.java))
    }

    private fun options(anchor: View) {
        if (live || pendingStart || signing || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        if (customSelected) options.menu.add(R.string.custom_task_type).setOnMenuItemClickListener {
            promptConversation()
            true
        }
        // Off until the owner ticks it: a picture of the screen may then go to the model when the controls are not enough.
        if (customSelected) getSharedPreferences(DashForeground.PICTURES, MODE_PRIVATE).let { pictures ->
            options.menu.add(R.string.custom_pictures).setCheckable(true).setChecked(pictures.getBoolean(DashForeground.LOOK, false))
                .setOnMenuItemClickListener { pictures.edit().putBoolean(DashForeground.LOOK, !it.isChecked).apply(); true }
        }
        // Still being tested, so nobody can open them from here yet.
        options.menu.add(R.string.glasses_testing).setEnabled(false).setOnMenuItemClickListener {
            openGlasses()
            true
        }
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
            addWidget()
            true
        }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
            addTile()
            true
        }
        options.menu.add(R.string.check_updates).setOnMenuItemClickListener {
            checkUpdates()
            true
        }
        options.menu.add(R.string.custom_task_model).setOnMenuItemClickListener {
            editCustomEndpoint()
            true
        }
        options.menu.add(R.string.vault_menu).setOnMenuItemClickListener {
            startActivity(Intent(this, VaultActivity::class.java))
            true
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                show(Page.WELCOME)
                true
            }
        }
        val models = options.menu.addSubMenu(getString(R.string.model_menu, LiveProvider.current(this).label))
        for (provider in LiveProvider.entries) if (provider.hasKey(this)) models.add(1, Menu.NONE, Menu.NONE, provider.label).apply {
            isChecked = provider == LiveProvider.current(this@MainActivity)
            setOnMenuItemClickListener { chooseModel(provider); true }
        }
        models.setGroupCheckable(1, true, true)
        if (LiveProvider.current(this) == LiveProvider.GEMINI && !GeminiVoice.isBundled) options.menu.add(R.string.gemini_key_menu).setOnMenuItemClickListener {
            askApiKey(gemini = true)
            true
        }
        else if (LiveProvider.current(this) == LiveProvider.OPENAI && !accessDenied) options.menu.add(R.string.switch_account).setOnMenuItemClickListener {
            signIn()
            true
        }
        options.menu.add(R.string.clear_learned).setOnMenuItemClickListener {
            val forgotten = CustomConversation.active.clear()
            Toast.makeText(this, if (Routes(this).clear() && forgotten) R.string.clear_learned_done else R.string.clear_learned_failed,
                Toast.LENGTH_SHORT).show()
            true
        }
        options.menu.add(R.string.sign_out).setOnMenuItemClickListener {
            accessDenied = false
            awaitingLogin = false
            GlassesService.current?.stopEverything()
            runCatching { VoiceSettings(this).clear() }.onFailure {
                Toast.makeText(this, "Couldn’t save glasses voice settings. Check phone storage.", Toast.LENGTH_LONG).show()
            }
            val provider = LiveProvider.current(this)
            val signedOut = runCatching { provider.signOut(this) }.isSuccess
            if (provider != LiveProvider.CUSTOM) {
                val app = applicationContext
                loginScope.launch { runCatching { GoogleAccount.endSession(app) } }
            }
            if (!signedOut) Toast.makeText(this, R.string.openai_key_failed, Toast.LENGTH_LONG).show()
            setup.edit().remove("finished").apply()
            message = ""
            show(Page.SIGN_IN)
            true
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun editCustomEndpoint() {
        if (live || pendingStart || signing || dialog != null) return
        phoneInputs++
        var owner: AlertDialog? = null
        owner = CustomEndpointSettings.dialog(this, onClosed = {
            phoneInputs--
            if (dialog === owner) dialog = null
        }) {
            CustomConversation.active.clear()
            Routes(this).clear()
            if (CustomEndpointSettings.isConfigured(this)) chooseModel(LiveProvider.CUSTOM)
            else if (!signedIn) show(Page.SIGN_IN) else refresh()
        }
        dialog = owner
    }

    /** Swaps the model that runs phone sessions, or goes to sign-in if it needs an account. */
    private fun chooseModel(provider: LiveProvider) {
        if (live || pendingStart || signing) return
        GlassesService.current?.stopTalk()
        LiveProvider.choose(this, provider)
        GlassesService.current?.credentialsChanged()
        accessDenied = false
        awaitingLogin = false
        signInError = null
        message = ""
        if (!provider.signedIn(this)) show(Page.SIGN_IN)
        else if (page == Page.SIGN_IN) show(if (provider == LiveProvider.CUSTOM) Page.HOME else Page.ACCESS)
        else refresh()
    }

    /** Google sign-in through Clerk, which unlocks Gemini with the key this build carries. */
    private fun googleSignIn() {
        if (live || pendingStart || signing) return
        val provider = listOf(LiveProvider.GEMINI, LiveProvider.OPENROUTER).firstOrNull { it.hasKey(this) }
        if (provider == null) {
            signInError = getString(R.string.gemini_unavailable)
            return refresh()
        }
        GlassesService.current?.stopTalk()
        LiveProvider.choose(this, provider)
        GlassesService.current?.credentialsChanged()
        signInError = null
        awaitingLogin = true
        if (signedIn) return refresh()
        signing = true
        refresh()
        val app = applicationContext
        loginScope.launch {
            val failure = runCatching { GoogleAccount.signIn(app) }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                signing = false
                signInError = when (failure) {
                    null -> null
                    is GoogleAccount.Failed -> failure.message
                    else -> "Google sign-in didn’t complete. Try again."
                }
                if (failure == null) GlassesService.current?.credentialsChanged()
                else if (failure !is GoogleAccount.Failed) android.util.Log.w("Dash", "Google sign-in failed: " + failure.javaClass.simpleName)
                visible.value?.refresh()
            }
        }
    }

    private fun joinIosWaitlist() {
        val url = BuildConfig.IOS_WAITLIST_URL
        if (url.isEmpty()) return Toast.makeText(this, R.string.ios_waitlist_soon, Toast.LENGTH_SHORT).show()
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun startVoice(task: PhoneTask? = null) {
        if (!canStart || task?.valid == false) return
        if (!signedIn) return show(Page.SIGN_IN)
        beginStart(task)
    }

    private fun beginStart(task: PhoneTask?) {
        offerWidget = false
        message = ""
        GlassesService.current?.stopTalk()
        approvedTask = task
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    /** Starts the voice session while Dash is visible, which Android requires for the microphone. */
    private fun startTalk() {
        // With a cloud speech key the phone's own recognizer is not needed.
        if (BuildConfig.SARVAM_API_KEY.isBlank() && !LocalVoice.onDeviceAvailable(this))
            return refuseTalk(R.string.custom_task_no_speech)
        // The answer resumes this Start in onRequestPermissionsResult.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), TALK_MICROPHONE)
        clearStart()
        startCustom(Intent(this, DashForeground::class.java).setAction(DashForeground.CUSTOM_VOICE))
    }

    private fun refuseTalk(reason: Int) {
        clearStart()
        message = getString(reason)
        typeOffer = message
        refresh()
    }

    private fun promptConversation() {
        if (dialog != null) return
        phoneInputs++
        var owner: AlertDialog? = null
        owner = CustomConversationDialog.show(this, requestMicrophone = ::requestCustomMic, onControl = { text ->
            if (visible.value === this && canStart && customSelected && CustomTask.allowed(text)) {
                customTask = text
                beginStart(null)
            }
        }, onClosed = {
            customMicPermission = null
            phoneInputs--
            if (dialog === owner) dialog = null
        })
        dialog = owner
    }

    private fun requestCustomMic(reply: (Boolean) -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            reply(true)
        } else {
            customMicPermission = reply
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), CUSTOM_MICROPHONE)
        }
    }

    private fun runCustomTask() {
        val review = approvedTask
        val text = customTask ?: review?.approvedText
        clearStart()
        if (text.isNullOrBlank() || text.length > 1_000 || !CustomTask.allowed(text)) {
            message = getString(R.string.custom_task_invalid)
        } else if (!connected) {
            message = getString(R.string.controls_timeout)
        } else {
            startCustom(Intent(this, DashForeground::class.java).setAction(DashForeground.CUSTOM_TASK).putExtra("task", text))
        }
    }

    private fun startCustom(session: Intent) {
        try {
            startForegroundService(session)
        } catch (_: RuntimeException) {
            message = getString(R.string.custom_task_start_failed)
        }
    }

    private fun requestVoicePermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        else share()
    }

    private fun share(request: Int = onlineRequest) {
        if (approvedTask?.valid == false) return refresh()
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(prompt, request)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code == CUSTOM_MICROPHONE) {
            val reply = customMicPermission
            customMicPermission = null
            reply?.invoke(grants.firstOrNull() == PackageManager.PERMISSION_GRANTED)
            return
        }
        if (code == TALK_MICROPHONE) {
            if (!pendingStart) return
            if (grants.firstOrNull() != PackageManager.PERMISSION_GRANTED)
                return refuseTalk(R.string.custom_task_no_microphone)
            // Controls may have changed behind the prompt. The session starts once Dash is visible again.
            controlsWait.begin(SystemClock.uptimeMillis())
            return refresh()
        }
        if (code == UPDATE_NOTIFICATIONS) {
            if (grants.firstOrNull() != PackageManager.PERMISSION_GRANTED)
                Toast.makeText(this, R.string.update_notifications_off, Toast.LENGTH_LONG).show()
            return
        }
        if (code != MICROPHONE || !pendingStart || approvedTask != null) return
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) share()
        else {
            pendingStart = false
            message = "Allow microphone access to start a voice session."
            refresh()
        }
    }

    private fun hasNetwork(): Boolean {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun networkChanged() = main.post {
        val up = hasNetwork()
        if (up == networkUp) return@post
        networkUp = up
        refresh()
    }

    private fun askApiKey(gemini: Boolean) {
        GlassesService.current?.stopTalk()
        val input = EditText(this).apply {
            hint = getString(if (gemini) R.string.gemini_key_hint else R.string.openai_key_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            // Android's default password transformation briefly reveals the last character.
            transformationMethod = object : PasswordTransformationMethod() {
                override fun getTransformation(source: CharSequence, view: View) = object : CharSequence {
                    override val length get() = source.length
                    override fun get(index: Int) = '•'
                    override fun subSequence(startIndex: Int, endIndex: Int) = "•".repeat(endIndex - startIndex)
                    override fun toString() = subSequence(0, length)
                }
            }
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSaveEnabled = false
            isSaveFromParentEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        val box = FrameLayout(this).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) }
        val prompt = AlertDialog.Builder(this).setTitle(if (gemini) R.string.gemini_key_menu else R.string.openai_key_menu)
            .setMessage(if (gemini) R.string.gemini_key_explain else R.string.openai_key_explain)
            .setView(box)
            .setPositiveButton(R.string.vault_save) { _, _ -> updateApiKey(input.text.toString().trim(), gemini) }
            .setNeutralButton(R.string.openai_key_clear) { _, _ -> updateApiKey(null, gemini) }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { source ->
                input.text.clear()
                phoneInputs--
                if (dialog === source) dialog = null
            }
            .create()
        prompt.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog = prompt
        phoneInputs++
        prompt.show()
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
        prompt.getButton(AlertDialog.BUTTON_NEUTRAL).filterTouchesWhenObscured = true
    }

    private fun updateApiKey(key: String?, gemini: Boolean) {
        val app = applicationContext
        phoneInputs++
        voiceScope.launch {
            try {
                val result = try {
                    withContext(Dispatchers.IO) { if (gemini) GeminiVoice.setKey(app, key) else OpenAiVoice.setKey(app, key) }
                    if (key == null) R.string.openai_key_cleared else R.string.openai_key_saved
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IllegalArgumentException) {
                    if (gemini) R.string.gemini_key_invalid else R.string.openai_key_invalid
                } catch (_: Exception) {
                    R.string.openai_key_failed
                }
                // A write failure can still have revoked consent for the previous key.
                if (result != R.string.openai_key_invalid && result != R.string.gemini_key_invalid) GlassesService.current?.credentialsChanged()
                Toast.makeText(app, result, Toast.LENGTH_LONG).show()
                if (gemini && result == R.string.openai_key_saved) visible.value?.chooseModel(LiveProvider.GEMINI)
                else visible.value?.refresh()
            } finally {
                phoneInputs--
            }
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != onlineRequest || !pendingStart) return
        if (code == GLASSES_SCREEN && (result != RESULT_OK || data == null)) GlassesService.current?.phoneTaskCancelled()
        if (result == RESULT_OK && data != null && signedIn && !signing && !live) {
            // Recheck after Android's consent UI, including time asleep and network changes while paused.
            val task = if (code == GLASSES_SCREEN) approvedTask?.approvedText?.takeIf { reviewOnline() } else ""
            if (!connected) message = getString(R.string.controls_timeout)
            else if (task != null) startForegroundService(Intent(this, DashForeground::class.java)
                .putExtra("projection", data).putExtra("task", task))
        }
        clearStart()
        refresh()
    }

    // Only the private widget alias may request Start. Recents and ordinary launches just open the UI.
    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
        openUpdate(intent)
    }

    // Tapped the "new version available" notification.
    private fun openUpdate(intent: Intent?) {
        if (intent?.getBooleanExtra(Updates.EXTRA, false) != true) return
        intent.removeExtra(Updates.EXTRA)
        checkUpdates()
    }

    // Keep the update prompt in `dialog`, so onDestroy and the glasses task review dismiss it too.
    private fun checkUpdates() {
        // Update notifications need this permission; ask while the user is looking at updates.
        if (Updates.supported && !Updates.canNotify(this)) {
            // After repeated denials Android answers "denied" at once, which shows the Settings hint.
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), UPDATE_NOTIFICATIONS)
            else Toast.makeText(this, R.string.update_notifications_off, Toast.LENGTH_LONG).show()
        }
        showUpdate()
    }

    private fun showUpdate() = Updates.checkNow(this) { builder ->
        dialog?.dismiss()
        val prompt = builder.setOnDismissListener { source -> if (dialog === source) dialog = null }.create()
        dialog = prompt
        prompt.show()
    }

    private fun reviewOnline(): Boolean {
        if (hasNetwork()) return true
        Toast.makeText(this, R.string.glasses_task_online, Toast.LENGTH_LONG).show()
        return false
    }

    private fun showTaskReview(review: PhoneTask) {
        widgetStart = false
        if (!customSelected && !reviewOnline()) return review.cancellation.cancel()
        dialog?.dismiss()
        val prompt = AlertDialog.Builder(this)
            .setTitle("Let Dash use your phone?")
            .setMessage(if (customSelected) getString(R.string.custom_task_glasses_review, review.text)
                else "Review this request before sharing your screen and allowing ${LiveProvider.current(this).label} to control your phone:\n\n${review.text}")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Continue") { source, _ ->
                if (dialog === source && dialog?.isShowing == true && visible.value === this &&
                    canStart && signedIn && (customSelected || reviewOnline()) && review.approve()) startVoice(review)
            }
            .setOnDismissListener { source ->
                phoneInputs--
                if (dialog === source) dialog = null
                review.cancellation.setOnCancelListener(null)
                if (approvedTask !== review) review.cancellation.cancel()
            }
            .show()
        phoneInputs++
        dialog = prompt
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
        review.cancellation.setOnCancelListener { prompt.dismiss() }
    }

    override fun onResume() {
        super.onResume()
        // Reconnect the glasses if the app was killed (e.g. cleared from Recents) while they were connected.
        GlassesService.resume(this)
        Updates.schedule(this)
        Updates.checkSoon(this)
        openUpdate(intent)
        networkUp = hasNetwork()
        connectivity.registerDefaultNetworkCallback(networkWatch)
        visible.value = this
        refresh()
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startVoice()
            }
        }
    }

    override fun onPause() {
        runCatching { connectivity.unregisterNetworkCallback(networkWatch) }
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        clearStart()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val SCREEN = 2
        private const val NOTIFICATIONS = 4
        private const val TASK_MICROPHONE = 5
        private const val GLASSES_SCREEN = 6
        private const val UPDATE_NOTIFICATIONS = 7
        private const val CUSTOM_MICROPHONE = 8
        private const val TALK_MICROPHONE = 9
        private val voiceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main + CoroutineName("Voice"))
        private val visible = MutableStateFlow<MainActivity?>(null)
        private val loginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("Sign-in"))
        private const val RETURN_TIMEOUT_MS = 180_000L
        private suspend fun awaitActivity() = withTimeout(RETURN_TIMEOUT_MS) { visible.filterNotNull().first() }

        // Main-thread owners overlap as dialogs hand off to consent. No Activity survives in this count.
        private var phoneInputs = 0
        internal val phoneBusy get() = phoneInputs > 0 || signing

        private var finishingLogin = false
        @Volatile internal var signing = false
            private set
        private var browserUrl: Uri? = null
        private var cancelCallback: (() -> Unit)? = null
        private var signInError: String? = null
        private var message = ""
        /** The last [message] that offers typing. Tapping that message opens the typed dialog. */
        private var typeOffer = ""
        private var denialPending = false

        /** The service's sanitized reason for the last access refusal, shown under the eligibility text. */
        private var denialReason: String? = null

        /** Whether the main screen is the one the user is looking at. */
        internal val inFront get() = visible.value != null

        /** Makes [text] open the typed dialog when it is shown on the home screen and tapped. */
        internal fun offerTyping(text: String) { typeOffer = text }

        internal fun dashDenied(reason: String? = null) {
            denialPending = true
            denialReason = reason
            update("")
        }

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
