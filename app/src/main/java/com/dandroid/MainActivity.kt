package com.dandroid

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
import com.dandroid.agent.AgentForeground
import com.dandroid.agent.CommandRouter
import com.dandroid.agent.Backend
import com.dandroid.agent.LocalModel
import com.dandroid.agent.ModelFiles
import com.dandroid.agent.SystemCommands
import com.dandroid.agent.vault.Vault
import com.dandroid.agent.vault.VaultActivity
import com.dandroid.agent.vault.VaultUnlock
import com.dandroid.agent.voice.LocalVoice
import com.dandroid.agent.voice.GeminiVoice
import com.dandroid.agent.voice.OpenAiVoice
import com.dandroid.art.*
import com.dandroid.glasses.GlassesActivity
import com.dandroid.glasses.GlassesService
import com.dandroid.glasses.PhoneTask
import com.dandroid.glasses.VoiceSettings
import com.dandroid.skydive.OfflineMock
import com.dandroid.skydive.SkydiveForeground
import com.dandroid.skydive.SkydiveWindows
import com.dandroid.update.Updates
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
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null || AgentForeground.active != null
    // Offline mode: the user's choice, forced on whenever there is no usable network.
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java)!! }
    private var networkUp = true
    private val preferOffline get() = setup.getBoolean("offline", false)
    private val offline get() = preferOffline || !networkUp
    private var offlineTask: String? = null
    private var offlineSpoken = false
    private val networkWatch = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { networkChanged() }
        override fun onLost(network: Network) { networkChanged() }
    }
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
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
    private val onlineRequest get() = if (approvedTask == null) SCREEN else GLASSES_SCREEN
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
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
            !login.signedIn -> Page.SIGN_IN
            !setup.getBoolean("finished", false) -> Page.ACCESS
            else -> Page.HOME
        })
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("awaitingLogin", awaitingLogin)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("accessDenied", accessDenied)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart && approvedTask == null && offlineTask == null)
        out.putLong("controlsDeadline", if (approvedTask == null) controlsWait.deadline else 0L)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        pages.removeAllViews()
        val screen = when (next) {
            Page.WELCOME -> WelcomeView(this) {
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.SIGN_IN)
            }
            Page.SIGN_IN -> SetupView(this, false, ::goBack, ::signIn, ::openGlasses)
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(this, {
                when {
                    SkydiveForeground.active != null -> SkydiveForeground.active?.end()
                    AgentForeground.active != null -> AgentForeground.active?.end("Stopped")
                    // DEMO MOCK: Offline starts exactly like Online; the session paces itself as local.
                    offline && !OfflineMock.ENABLED -> startOffline()
                    else -> startVoice()
                }
            }, ::options, ::chooseOffline)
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
        offlineTask = null
        controlsWait.deadline = 0L
        approvedTask?.cancellation?.cancel()
        approvedTask = null
    }

    private fun refresh() {
        approvedTask?.let {
            if (!it.valid || signing || live || (offline && !OfflineMock.ENABLED)) clearStart()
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
        if (page == Page.SIGN_IN && awaitingLogin && login.signedIn) {
            awaitingLogin = false
            return show(Page.ACCESS)
        }
        if ((page == Page.ACCESS || page == Page.HOME) && !login.signedIn && !live) {
            clearStart()
            return show(Page.SIGN_IN)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return finishSetup()
        when (val view = current) {
            is SetupView -> if (page == Page.SIGN_IN) {
                if (finishingLogin) view.show("", "", "Finishing sign-in…", busy = true)
                else if (signing) view.show("", "Finish sign-in in your browser, then return here.",
                    if (browserUrl == null) "Opening sign-in…" else "Continue sign-in", busy = browserUrl == null)
                else view.show("", signInError.orEmpty(), if (login.signedIn) "Continue" else "Sign in", canSkip = true)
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
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> if (approvedTask == null) requestVoicePermissions() else share()
                        ControlsWait.Result.TIMEOUT -> {
                            clearStart()
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                syncModel()
                val status = if (controlsWait.deadline != 0L) getString(R.string.controls_wait)
                    else message.ifEmpty { modelStatus() }
                view.show(live, pendingStart, status, if (offerWidget) ::addWidget else null)
                view.showMode(offline, networkUp, live || pendingStart)
                if (visible.value === this && canStart) GlassesService.current?.takeReview()?.let { review ->
                    // A spoken glasses task was already confirmed by voice: go straight to screen sharing.
                    if (review.auto && reviewOnline() && login.signedIn && review.approve()) startVoice(review)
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
                if (failure != null) android.util.Log.w("Dandroid", "Sign-in failed: " + failure.javaClass.simpleName)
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
            Toast.makeText(this, "Touch and hold Dandroid, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            // Stock Settings scrolls to and highlights this preference. Other Settings apps can ignore it.
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", controls.flattenToString()))
            accessStep = AccessStep.GUIDE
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
            pendingStart = false
            startVoice(approvedTask)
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
        options.menu.add(R.string.connect_glasses).setOnMenuItemClickListener {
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
        options.menu.add(R.string.cloud_brain_menu).setOnMenuItemClickListener {
            CloudBrainSettings.dialog(this) {}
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
        if (!accessDenied) options.menu.add(R.string.switch_account).setOnMenuItemClickListener {
            signIn()
            true
        }
        options.menu.add(R.string.sign_out).setOnMenuItemClickListener {
            accessDenied = false
            awaitingLogin = false
            GlassesService.current?.stopEverything()
            runCatching { VoiceSettings(this).clear() }.onFailure {
                Toast.makeText(this, "Couldn’t save glasses voice settings. Check phone storage.", Toast.LENGTH_LONG).show()
            }
            login.signOut()
            setup.edit().remove("finished").apply()
            message = ""
            show(Page.SIGN_IN)
            true
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun startVoice(task: PhoneTask? = null) {
        if (!canStart || task?.valid == false) return
        offerWidget = false
        message = ""
        if (!login.signedIn) return show(Page.SIGN_IN)
        GlassesService.current?.stopTalk()
        approvedTask = task
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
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
        if (!up && !preferOffline && page == Page.HOME && !live)
            Toast.makeText(this, R.string.offline_switched, Toast.LENGTH_SHORT).show()
        refresh()
    }

    private fun chooseOffline(choice: Boolean) {
        if (live || pendingStart) return
        if (!choice && !networkUp) {
            Toast.makeText(this, R.string.mode_no_network, Toast.LENGTH_SHORT).show()
            return
        }
        setup.edit().putBoolean("offline", choice).apply()
        if (choice) GlassesService.current?.stopTalk()
        refresh()
    }

    /** Offline keeps Sico in RAM, ready to go; Online frees it. Never pull it out from under a running task. */
    private fun syncModel() {
        // DEMO MOCK: the online session does the work, so the real model is never loaded.
        if (OfflineMock.ENABLED) { LocalModel.release(this); return }
        if (offline) LocalModel.warm(this)
        else if (AgentForeground.active == null) LocalModel.release(this)
    }

    private fun modelStatus(): String = if (!offline || live) "" else if (OfflineMock.ENABLED) getString(R.string.offline_ready_mock)
        else when (val state = LocalModel.state) {
        is LocalModel.State.Loading -> getString(R.string.offline_loading_percent, state.percent)
        LocalModel.State.Tuning -> getString(R.string.offline_tuning)
        LocalModel.State.Ready -> getString(R.string.offline_ready,
            getString(if (LocalModel.backend == Backend.VULKAN) R.string.backend_gpu else R.string.backend_cpu))
        is LocalModel.State.Failed -> getString(R.string.offline_failed, state.reason)
        LocalModel.State.Off -> ""
    }

    /** Offline: ask for a typed or spoken task, then screen-capture consent, then run Sico on the phone. */
    private fun startOffline() {
        if (page != Page.HOME || live || pendingStart) return
        GlassesService.current?.stopTalk()
        message = ""
        if (!connected) return show(Page.ACCESS)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATIONS)
        val input = EditText(this).apply {
            hint = getString(R.string.offline_task_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine()
        }
        var spoken = false
        var listening: LocalVoice.Listening? = null
        val speak = Button(this).apply {
            text = getString(R.string.voice_speak)
            // On-device recognition works offline; a network recognizer only helps when online.
            val usable = LocalVoice.onDeviceAvailable(this@MainActivity) || (networkUp && LocalVoice.available(this@MainActivity))
            visibility = if (usable) View.VISIBLE else View.GONE
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) { if (input.hasFocus()) spoken = false }
        })
        speak.setOnClickListener {
            listening?.let {
                it.stop()
                speak.isEnabled = false
                speak.text = getString(R.string.voice_transcribing)
                return@setOnClickListener
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), TASK_MICROPHONE)
                return@setOnClickListener
            }
            val started = LocalVoice.listen(this, partial = { input.clearFocus(); input.setText(it) }) { text, error ->
                listening = null
                speak.isEnabled = true
                speak.text = getString(R.string.voice_speak)
                if (text != null) {
                    input.clearFocus()
                    input.setText(text)
                    spoken = true
                } else Toast.makeText(this, getString(R.string.voice_failed, error.orEmpty()), Toast.LENGTH_LONG).show()
            } ?: return@setOnClickListener Toast.makeText(this, R.string.voice_unavailable, Toast.LENGTH_LONG).show()
            listening = started
            speak.text = getString(R.string.voice_stop)
            if (!started.onDevice) Toast.makeText(this, R.string.voice_online_notice, Toast.LENGTH_LONG).show()
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
            addView(speak)
        }
        dialog = AlertDialog.Builder(this).setTitle(R.string.offline_task_title).setView(box)
            .setPositiveButton(R.string.offline_start) { _, _ ->
                listening?.cancel()
                listening = null
                submitOffline(input.text.toString().trim(), spoken)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> listening?.cancel(); listening = null }
            .setOnDismissListener {
                listening?.cancel()
                listening = null
                phoneInputs--
            }
            .show()
        phoneInputs++
        input.requestFocus()
    }

    private fun submitOffline(task: String, spoken: Boolean) {
        if (task.isEmpty()) return
        // plan2 P2: simple system commands run directly: no model, no screen capture.
        CommandRouter.match(task)?.let { command ->
            val ok = SystemCommands.run(this, SkydiveWindows.instance, command)
            message = getString(if (ok) R.string.command_done else R.string.command_failed)
            if (spoken && ok && command != CommandRouter.Command.LOCK) LocalVoice.speakIfSafe(this, message)
            return refresh()
        }
        if (ModelFiles.find(this) == null) {
            message = getString(R.string.offline_no_model)
            return refresh()
        }
        // Keep ownership when the input dialog closes, including through the vault prompt.
        offlineTask = task
        offlineSpoken = spoken
        pendingStart = true
        val begin = {
            refresh()
            share(LOCAL_SCREEN)
        }
        // plan2 P9: open the vault's unlock window now, so Sico may use saved secrets during the task.
        if (needsVault(task)) VaultUnlock.prompt(this, getString(R.string.vault_unlock_task)) {
            if (pendingStart && offlineTask === task && !isFinishing && !isDestroyed) begin()
        } else begin()
    }

    private fun needsVault(task: String): Boolean {
        val entries = Vault.entries(this)
        if (entries.isEmpty() || Vault.isUnlocked(this)) return false
        val lower = task.lowercase()
        return entries.any { it.label.lowercase() in lower } ||
            listOf("password", "log in", "login", "sign in", "wifi", "wi-fi", "vault").any { it in lower }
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
            } finally {
                phoneInputs--
            }
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code == LOCAL_SCREEN && pendingStart && approvedTask == null) {
            pendingStart = false
            val task = offlineTask
            offlineTask = null
            if (OfflineMock.ENABLED && result == RESULT_OK && data != null && task != null && !live) {
                // DEMO MOCK: the online session runs the typed task underneath, paced like the local model.
                if (!login.signedIn) {
                    message = getString(R.string.offline_mock_sign_in)
                    return refresh()
                }
                startForegroundService(Intent(this, SkydiveForeground::class.java)
                    .putExtra("projection", data).putExtra("task", task).putExtra(OfflineMock.EXTRA, true))
            } else if (result == RESULT_OK && data != null && task != null && !live) {
                startForegroundService(Intent(this, AgentForeground::class.java)
                    .putExtra(AgentForeground.EXTRA_PROJECTION, data).putExtra(AgentForeground.EXTRA_TASK, task)
                    .putExtra(AgentForeground.EXTRA_SPOKEN, offlineSpoken))
            }
            return refresh()
        }
        if (code != onlineRequest || !pendingStart || offlineTask != null) return
        if (code == GLASSES_SCREEN && (result != RESULT_OK || data == null)) GlassesService.current?.phoneTaskCancelled()
        if (result == RESULT_OK && data != null && login.signedIn && !signing && !live) {
            // Recheck after Android's consent UI, including time asleep and network changes while paused.
            val task = if (code == GLASSES_SCREEN) approvedTask?.approvedText?.takeIf { reviewOnline() } else ""
            if (!connected) message = getString(R.string.controls_timeout)
            else if (task != null) startForegroundService(Intent(this, SkydiveForeground::class.java)
                .putExtra("projection", data).putExtra("task", task)
                .putExtra(OfflineMock.EXTRA, OfflineMock.ENABLED && offline))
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
        if ((!offline || OfflineMock.ENABLED) && hasNetwork()) return true
        Toast.makeText(this, R.string.glasses_task_online, Toast.LENGTH_LONG).show()
        return false
    }

    private fun showTaskReview(review: PhoneTask) {
        widgetStart = false
        if (!reviewOnline()) return review.cancellation.cancel()
        dialog?.dismiss()
        val prompt = AlertDialog.Builder(this)
            .setTitle("Let Dandroid use your phone?")
            .setMessage("Review this request before sharing your screen and allowing ChatGPT to control your phone:\n\n${review.text}")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Continue") { source, _ ->
                if (dialog === source && dialog?.isShowing == true && visible.value === this &&
                    canStart && login.signedIn && reviewOnline() && review.approve()) startVoice(review)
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
        private const val LOCAL_SCREEN = 3
        private const val NOTIFICATIONS = 4
        private const val TASK_MICROPHONE = 5
        private const val GLASSES_SCREEN = 6
        private const val UPDATE_NOTIFICATIONS = 7
        private val voiceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main + CoroutineName("Voice"))
        private val visible = MutableStateFlow<MainActivity?>(null)
        private val loginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("ChatGPT sign-in"))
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
        private var denialPending = false

        /** The service's sanitized reason for the last access refusal, shown under the eligibility text. */
        private var denialReason: String? = null

        internal fun skydiveDenied(reason: String? = null) {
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
