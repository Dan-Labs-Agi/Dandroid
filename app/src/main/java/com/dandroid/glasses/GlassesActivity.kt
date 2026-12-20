package com.dandroid.glasses

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
import android.Manifest.permission.POST_NOTIFICATIONS
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.*
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import com.dandroid.R
import com.dandroid.art.dp

private val daniService = ParcelUuid.fromString("7b9a0001-3c2e-4f6a-8d1b-2e5f6a7b8c9d")
private val danService = ParcelUuid.fromString("d4a10001-6c3b-4a5e-9e0b-0a7a5e5d0001")
private val ink = 0xffe6e6e6.toInt()
private val muted = 0xffa1a1a6.toInt()

class GlassesActivity : ComponentActivity(), GlassesService.Ui {
    private val adapter by lazy { getSystemService(BluetoothManager::class.java)?.adapter }
    private val settings by lazy { VoiceSettings(applicationContext) }
    private var consentDialog: AlertDialog? = null
    private var realtimeEnabled = false
    private var volumeMenu: PopupMenu? = null
    private var service: GlassesService? = null
    private var bound = false
    private var starting = false
    private var resumed = false
    private var scanRequested = false
    private var enablePrompted = false
    private var nearbyDenied = false
    private var notificationsDenied = false
    private var notificationsGranted = false
    private var scanner: BluetoothLeScanner? = null
    private var callback: ScanCallback? = null
    private val main = Handler(Looper.getMainLooper())
    private class ScanRow(val title: TextView, val signal: TextView, val action: Button)
    private val found = mutableMapOf<String, ScanRow>()
    private val pendingNames = mutableMapOf<String, String>()
    private val scanTimeout = Runnable { finishScan() }

    private lateinit var device: TextView
    private lateinit var status: TextView
    private lateinit var discovery: LinearLayout
    private lateinit var scanNote: TextView
    private lateinit var scan: Button
    private lateinit var permissions: Button
    private lateinit var results: LinearLayout
    private lateinit var disconnect: Button
    private lateinit var voiceStatus: TextView
    private lateinit var voice: LinearLayout
    private lateinit var talk: Button
    private lateinit var wake: Switch
    private lateinit var review: LinearLayout
    private lateinit var task: TextView
    private lateinit var realtimeStatus: TextView
    private lateinit var realtimeAction: Button
    private lateinit var tests: LinearLayout
    private lateinit var level: ProgressBar
    private lateinit var packets: TextView
    private lateinit var event: TextView
    private lateinit var notifications: Button

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as GlassesService.LocalBinder).service.also { it.ui = this@GlassesActivity }
            render()
            scanIfRequested()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            detach()
            stopScan()
            render()
        }
    }

    private fun detach() {
        dismissVolumeMenu()
        service?.let { if (it.ui === this) it.ui = null }
        service = null
        starting = false
    }

    private val bluetoothChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = updateBluetooth()
    }

    private val nearby = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        nearbyDenied = !hasNearby()
        if (nearbyDenied) updateBluetooth() else requestScan()
    }
    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        enablePrompted = true
        if (it.resultCode == RESULT_OK) requestScan() else updateBluetooth()
    }
    private val notify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notificationsDenied = !granted
        notificationsGranted = granted
        render()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(screen())
    }

    override fun onStart() {
        super.onStart()
        registerReceiver(bluetoothChanged, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), RECEIVER_EXPORTED)
        bound = bindService(Intent(this, GlassesService::class.java), connection, Context.BIND_AUTO_CREATE)
        render()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        notificationsGranted = granted(POST_NOTIFICATIONS)
        showRealtimeStatus()
        updateBluetooth()
        scanIfRequested()
    }

    override fun onPause() {
        resumed = false
        if (callback != null) finishScan()
        super.onPause()
    }

    override fun onStop() {
        scanRequested = false
        consentDialog?.dismiss()
        unregisterReceiver(bluetoothChanged)
        detach()
        if (bound) unbindService(connection)
        bound = false
        super.onStop()
    }

    override fun onStateChanged() {
        starting = false
        render()
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private fun hasNearby() = granted(BLUETOOTH_SCAN) && granted(BLUETOOTH_CONNECT)

    private fun updateBluetooth() {
        val supported = adapter != null && packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        val permitted = hasNearby()
        if (permitted) nearbyDenied = false
        scan.isEnabled = supported
        scan.alpha = if (supported) 1f else .5f
        permissions.isVisible = nearbyDenied
        if (!supported || !permitted || adapter?.isEnabled != true) {
            stopScan()
            clearResults()
            scanNote.text = when {
                !supported -> "This phone doesn’t support Bluetooth LE."
                nearbyDenied -> "Allow Nearby devices to find your glasses. If Android stops asking, open App info and choose Permissions."
                !permitted -> "Turn on your glasses and keep them nearby. Android will ask for Nearby devices access."
                else -> "Turn on Bluetooth, then scan again."
            }
        } else if (found.isEmpty() && callback == null) {
            scanNote.text = "Turn on your glasses and keep them close to your phone."
        }
        render()
    }

    private fun requestScan() {
        scanRequested = true
        scanIfRequested()
    }

    // Permission and Bluetooth dialogs can return before the Activity resumes or the binder arrives.
    @SuppressLint("MissingPermission")
    private fun scanIfRequested() {
        if (!scanRequested || !resumed || service == null) return
        scanRequested = false
        if (service?.running == true || starting || callback != null) return
        if (!hasNearby()) {
            nearby.launch(arrayOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT))
            return
        }
        try {
            if (adapter?.isEnabled != true) {
                if (enablePrompted) return updateBluetooth()
                enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                return
            }
            val active = adapter?.bluetoothLeScanner
            if (active == null) {
                scanNote.text = "Bluetooth isn’t ready. Wait a moment and scan again."
                return
            }
            clearResults()
            val listener = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (callback === this) showResult(result)
                }

                override fun onScanFailed(errorCode: Int) {
                    if (callback !== this) return
                    finishScan(if (errorCode == SCAN_FAILED_SCANNING_TOO_FREQUENTLY)
                        "Too many scans. Wait 30 seconds and try again."
                    else "Bluetooth scan failed ($errorCode). Try scanning again.")
                }
            }
            scanner = active
            callback = listener
            scan.text = "Stop scan"
            scanNote.text = "Looking for nearby Dan glasses…"
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            // Some firmware advertises only a local name. Match the two known families in showResult.
            active.startScan(null, settings, listener)
            main.postDelayed(scanTimeout, 8_000)
        } catch (_: ActivityNotFoundException) {
            finishScan("Turn on Bluetooth in Settings, then try again.")
        } catch (_: SecurityException) {
            finishScan("Android blocked the scan. Check Nearby devices access and try again.")
            permissions.isVisible = true
        } catch (_: IllegalStateException) {
            finishScan("Bluetooth isn’t ready. Turn it on and try again.")
        }
    }

    private fun showResult(result: ScanResult) {
        val record = result.scanRecord ?: return
        val name = record.deviceName.orEmpty().trim()
        val address = result.device.address
        val info = found.getOrPut(address) {
            val services = record.serviceUuids.orEmpty()
            val newer = when {
                name.startsWith("DAN-", true) || danService in services -> true
                name.startsWith("Dani-", true) || daniService in services -> false
                else -> {
                    // The name-only response can arrive before the service advertisement.
                    if (name.isNotEmpty()) pendingNames[address] = name
                    return
                }
            }
            scanNote.text = "Choose your glasses by name and Bluetooth address."
            val row = column()
            val pending = pendingNames.remove(address)
            val title = label(name.ifEmpty { pending ?: if (newer) "Dan glasses" else "Dani glasses" }, 18, ink)
            row.add(title)
            val signal = label("")
            row.add(signal, 4)
            if (newer) row.add(label("We’ll verify audio support when you connect."), 4)
            val action = button("Connect", true) { connect(address) }
            action.contentDescription = "Connect to ${title.text}, $address"
            row.add(action, 12)
            results.add(row, 24)
            ScanRow(title, signal, action)
        }
        // A separate scan response can supply the name without repeating the service UUID.
        if (name.isNotEmpty() && info.title.text != name) {
            info.title.text = name
            info.action.contentDescription = "Connect to $name, $address"
        }
        info.signal.show("$address  ·  ${result.rssi} dBm")
    }

    private fun clearResults() {
        results.removeAllViews()
        found.clear()
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        val active = callback ?: return
        callback = null
        pendingNames.clear()
        main.removeCallbacks(scanTimeout)
        try {
            scanner?.stopScan(active)
        } catch (_: SecurityException) {
            // Nearby devices access was revoked during discovery.
        } catch (_: IllegalStateException) {
            // The adapter was turned off during discovery.
        }
        scanner = null
        scan.text = "Scan again"
    }

    private fun finishScan(message: String? = null) {
        stopScan()
        if (message != null) scanNote.text = message
        else if (found.isEmpty()) scanNote.text = "No glasses found. Make sure they’re on and not connected to another phone."
    }

    private fun connect(address: String) {
        if (!resumed || starting || service?.running != false) return
        stopScan()
        if (!hasNearby() || adapter?.isEnabled != true) return updateBluetooth()
        val intent = Intent(this, GlassesService::class.java).setAction(GlassesService.ACTION_CONNECT)
            .putExtra(GlassesService.EXTRA_ADDRESS, address)
        starting = try {
            startForegroundService(intent) != null
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!starting) scanNote.text = "Android couldn’t start the connection. Check Nearby devices access and try again."
        render()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Dandroid in Settings → Apps.", Toast.LENGTH_LONG).show()
        }
    }

    private fun showRealtimeStatus() {
        if (FishAudio.available) {
            // Fish Audio voice is always on while the glasses are connected: nothing to enable.
            realtimeAction.visibility = android.view.View.GONE
            realtimeStatus.show(if (settings.signedIn) "Always on. Speak to the glasses; Fish Audio hears you and speaks short updates while the phone works."
                else "Sign in to Dandroid with ChatGPT so spoken requests can run on the phone.")
            return
        }
        val signedIn = settings.signedIn
        val available = signedIn && settings.keyAvailable
        realtimeEnabled = available && settings.hasKey
        val name = settings.provider.label
        realtimeAction.text = if (realtimeEnabled) "Disable $name voice" else "Enable $name voice"
        realtimeAction.isEnabled = available
        realtimeAction.alpha = if (available) 1f else .5f
        realtimeStatus.show(when {
            !signedIn -> "Sign in to Dandroid with ChatGPT to use Talk. Bluetooth and local “Hey Dani” detection work without signing in."
            !available -> "On the Dandroid home screen, open More options → Gemini API key (or OpenAI API key) to add your key."
            realtimeEnabled -> "On for glasses, using $name. Disabling ends any conversation but keeps your API key on this phone."
            else -> "Off for glasses. Your saved API key won’t be used for glasses until you enable it."
        })
    }

    private fun setRealtime(enabled: Boolean) {
        try {
            if (enabled) settings.enable() else settings.clear()
        } catch (_: IllegalStateException) {
            if (!enabled) service?.credentialsChanged()
            showRealtimeStatus()
            if (realtimeAction.isEnabled) realtimeStatus.show("Couldn’t save your glasses voice setting. Try again.")
            return
        }
        showRealtimeStatus()
        service?.credentialsChanged()
    }

    private fun confirmRealtime() {
        consentDialog = AlertDialog.Builder(this)
            .setTitle("Enable paid voice for glasses?")
            .setMessage("Talk and hands-free “Hey Dani” can start conversations that send glasses audio directly from this phone to ${settings.provider.label}. ${settings.provider.label} bills your API account separately from ChatGPT. Wake detection stays on this phone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Enable paid voice") { _, _ -> setRealtime(true) }
            .setOnDismissListener { if (consentDialog === it) consentDialog = null }
            .show().apply { getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true }
    }

    private fun dismissVolumeMenu() {
        val menu = volumeMenu ?: return
        volumeMenu = null
        menu.dismiss()
    }

    private fun render() {
        val link = service
        val running = link?.running == true
        val connected = link?.glassesConnected == true
        if (!connected) dismissVolumeMenu()
        val talking = link?.talking == true
        val handsFree = link?.wakeEnabled == true
        device.show(if (running) link?.glassesName.orEmpty() else "")
        status.show(when {
            starting -> "Connecting…"
            link != null -> link.status
            bound -> "Opening glasses controls…"
            else -> "Glasses controls unavailable. Close this screen and try again."
        })
        discovery.isVisible = link != null && !running && !starting
        disconnect.isVisible = running
        voiceStatus.show(link?.voiceStatus.orEmpty())
        voice.isVisible = connected || talking || handsFree
        talk.show(if (talking) "End" else "Talk")
        talk.isEnabled = talking || (connected && realtimeEnabled)
        talk.alpha = if (talk.isEnabled) 1f else .5f
        wake.isEnabled = handsFree || connected
        wake.isChecked = handsFree
        review.isVisible = link?.pendingTask != null
        task.show(link?.pendingTask.orEmpty())
        tests.isVisible = connected
        level.progress = if (connected) link?.micLevel ?: 0 else 0
        packets.show(if (link == null) "" else
            "${link.micPackets} mic packets received  ·  ${link.micLost} lost\n" +
            "${link.speakerDropped} speaker frames dropped  ·  MTU ${link.mtu}")
        event.show(link?.lastEvent.orEmpty())
        notifications.show(when {
            !running || notificationsGranted -> ""
            notificationsDenied -> "Manage notifications in Settings"
            else -> "Allow connection notifications (optional)"
        })
    }

    private fun screen(): ScrollView {
        val page = column().apply { setPadding(dp(30), dp(4), dp(30), dp(28)) }
        page.addView(ImageButton(this, null, android.R.attr.borderlessButtonStyle).apply {
            setImageResource(R.drawable.back)
            setPadding(0, 0, 0, 0)
            contentDescription = "Back"
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = -dp(18) })
        page.add(label("Dan glasses", 24, ink).apply { isAccessibilityHeading = true })
        page.addView(ImageView(this).apply { setImageResource(R.drawable.glasses_frame) },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(20)
            })
        device = label("", 18, ink)
        status = liveLabel()
        page.add(device, 16)
        page.add(status, 8)
        discovery = column()
        scanNote = liveLabel()
        scan = button("Scan nearby", true) {
            if (callback == null) {
                enablePrompted = false
                requestScan()
            } else finishScan()
        }
        permissions = button(getString(R.string.open_app_info)) { openAppInfo() }
        results = column()
        discovery.add(scanNote)
        discovery.add(scan, 16)
        discovery.add(permissions, 8)
        discovery.add(results)
        page.add(discovery, 12)
        disconnect = button("Disconnect") { service?.stopEverything() }
        page.add(disconnect, 16)

        voiceStatus = liveLabel()
        page.add(voiceStatus, 20)
        voice = column()
        talk = button("Talk", true) {
            val link = service ?: return@button
            when {
                link.talking -> link.stopTalk()
                link.glassesConnected -> link.startTalk()
            }
        }
        wake = Switch(this).apply {
            text = "Hands-free “Hey Dani”"
            textSize = 16f
            setTextColor(ink)
            minimumHeight = dp(48)
            switchPadding = dp(12)
            filterTouchesWhenObscured = true
            setOnCheckedChangeListener { _, enabled ->
                val link = service ?: return@setOnCheckedChangeListener
                if (enabled != link.wakeEnabled) {
                    if (!enabled || link.glassesConnected) link.setWakeEnabled(enabled)
                    isChecked = link.wakeEnabled
                }
            }
        }
        voice.add(talk)
        voice.add(wake, 12)
        voice.add(label("When enabled and connected, your phone checks the glasses mic locally for “Hey Dani”. Only active conversations send audio to the cloud voice (Gemini or OpenAI)."), 4)
        voice.add(label("After 30 seconds of silence, voice returns to standby."), 8)
        page.add(voice, 12)
        review = column()
        review.add(label("Requested task", 18, ink).apply { isAccessibilityHeading = true })
        task = liveLabel()
        review.add(task, 8)
        review.add(button("Review on phone", true) { service?.reviewTask() }, 12)
        review.add(button("Decline") { service?.declineTask() }, 8)
        page.add(review, 24)

        tests = column()
        tests.add(label("Glasses microphone", 18, ink).apply { isAccessibilityHeading = true })
        level = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            contentDescription = "Glasses microphone level"
            max = 100
        }
        tests.add(level, 8)
        val checks = LinearLayout(this)
        checks.addView(button("Ping") { service?.ping() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        checks.addView(button("Test tone") { service?.beep() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        tests.add(checks, 16)
        val volume = button("Set speaker volume") { anchor ->
            val link = service?.takeIf { it.glassesConnected } ?: return@button
            dismissVolumeMenu()
            PopupMenu(this, anchor, Gravity.CENTER).apply {
                volumeMenu = this
                setOnDismissListener { if (volumeMenu === it) volumeMenu = null }
                for (percent in 0..100 step 10) menu.add("$percent%").setOnMenuItemClickListener {
                    if (volumeMenu !== this || service !== link || !link.glassesConnected) {
                        return@setOnMenuItemClickListener false
                    }
                    link.setVolume(percent)
                    true
                }
                show()
            }
        }
        tests.add(volume, 8)
        page.add(tests, 24)
        packets = label("", 14)
        page.add(packets, 16)
        event = label("", 14)
        page.add(event, 12)
        notifications = button("") {
            if (notificationsDenied) openAppInfo() else notify.launch(POST_NOTIFICATIONS)
        }
        page.add(notifications, 20)

        page.add(label("Glasses voice", 18, ink).apply { isAccessibilityHeading = true }, 28)
        page.add(label("Your voice and the spoken updates go through Fish Audio. Phone tasks run in Online mode."), 8)
        realtimeStatus = liveLabel()
        page.add(realtimeStatus, 8)
        realtimeAction = button("") {
            if (realtimeEnabled) setRealtime(false) else confirmRealtime()
        }
        page.add(realtimeAction, 12)
        return ScrollView(this).apply {
            isFillViewport = true
            setOnApplyWindowInsetsListener { view, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val width = windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right
                val pad = ((width - dp(520)) / 2).coerceAtLeast(0)
                view.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
            addView(page, MATCH_PARENT, WRAP_CONTENT)
        }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun LinearLayout.add(child: View, gap: Int = 0) = addView(child,
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(gap) })

    private fun label(words: String, size: Int = 15, color: Int = muted) = TextView(this).apply {
        text = words
        textSize = size.toFloat()
        setTextColor(color)
        typeface = Typeface.create(Typeface.DEFAULT, 500, false)
        gravity = Gravity.CENTER
        includeFontPadding = false
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun liveLabel() = label("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }

    private fun TextView.show(words: String) {
        if (text != words) text = words
        isVisible = words.isNotBlank()
    }

    private fun button(words: String, primary: Boolean = false, tap: (View) -> Unit) = Button(this).apply {
        text = words
        isAllCaps = false
        textSize = if (primary) 17f else 16f
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        letterSpacing = 0f
        includeFontPadding = false
        minimumHeight = dp(if (primary) 56 else 48)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        filterTouchesWhenObscured = true
        stateListAnimator = null
        setTextColor(if (primary) Color.BLACK else ink)
        val shape = GradientDrawable().apply {
            cornerRadius = dp(100).toFloat()
            setColor(if (primary) Color.WHITE else 0xff262626.toInt())
        }
        val ripple = ColorStateList.valueOf(if (primary) 0x33000000 else 0x33ffffff)
        background = RippleDrawable(ripple, shape, null)
        setOnClickListener(tap)
    }
}
