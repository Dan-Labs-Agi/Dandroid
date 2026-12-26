package com.dash.control

import android.Manifest
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import com.dash.R
import com.dash.agent.safety.SafetyLists

/**
 * Waits, while Dash Controls is off for a payment, for the owner to leave the payment app, then switches it on
 * again. It learns only which app is in front, never what is on it. Started by [DashWindows] stepping aside and
 * by nothing else, so a switch the owner turned off stays off.
 */
class PayWatch : Service() {
    companion object {
        private const val PAYMENT_NOTICE = 41
        private const val WATCH_NOTICE = 42
        private const val BACK_NOTICE = 43
        private const val APP = "app"
        private const val POLL_MS = 1_000L
        /** A screen that only flashes past on the way back into the payment app is not leaving it. */
        private const val SETTLE_MS = 2_000L
        private const val GIVE_UP_MS = 10 * 60_000L

        /** Screens a payment opens over itself without the owner having left it. */
        private val helpers = setOf(
            "android", "com.android.systemui", "com.android.intentresolver", "com.android.credentialmanager",
            "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.google.android.gms",
        )

        internal fun left(front: String, payment: Set<String>) = front !in payment && front !in helpers

        /** The enabled-services setting with [service] in it and every other service kept. */
        internal fun withService(enabled: String?, service: String): String {
            val all = enabled.orEmpty().split(':').filter { it.isNotEmpty() }
            return (if (service in all) all else all + service).joinToString(":")
        }

        /** False when the owner has not granted what coming back needs, or Android refuses the start. */
        fun start(context: Context, app: String): Boolean {
            if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED)
                return false
            val usage = context.getSystemService(AppOpsManager::class.java)!!
                .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            if (usage != AppOpsManager.MODE_ALLOWED && (usage != AppOpsManager.MODE_DEFAULT ||
                    context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) != PackageManager.PERMISSION_GRANTED))
                return false
            return try {
                context.startForegroundService(Intent(context, PayWatch::class.java).putExtra(APP, app))
                true
            } catch (e: IllegalStateException) {
                android.util.Log.w("Dash", "Could not watch for the payment to end", e)
                false
            }
        }

        /** Dash is back on: nothing is left to watch for or to ask of the owner. */
        fun finished(context: Context) {
            context.stopService(Intent(context, PayWatch::class.java))
            context.getSystemService(NotificationManager::class.java)!!.cancel(PAYMENT_NOTICE)
        }

        /** Without a way back of its own, the notice leads the owner to the switch. */
        fun askOwner(context: Context) {
            // Without the notification permission this does nothing; the switch-off still happens.
            context.getSystemService(NotificationManager::class.java)!!.notify(PAYMENT_NOTICE,
                notice(context, R.string.payment_off_title, R.string.payment_off_text).setAutoCancel(true).build())
        }

        private fun notice(context: Context, title: Int, text: Int): Notification.Builder {
            context.getSystemService(NotificationManager::class.java)!!.createNotificationChannel(NotificationChannel(
                "payment", context.getString(R.string.payment_channel), NotificationManager.IMPORTANCE_DEFAULT))
            val settings = PendingIntent.getActivity(context, 0, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(context, "payment").setSmallIcon(R.drawable.notification_cursor)
                .setContentTitle(context.getString(title)).setContentText(context.getString(text))
                .setStyle(Notification.BigTextStyle().bigText(context.getString(text)))
                .setContentIntent(settings)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var front = ""
    private var since = 0L
    private var deadline = 0L
    private val poll = object : Runnable {
        override fun run() {
            if (SystemClock.elapsedRealtime() >= deadline) {
                askOwner(this@PayWatch)
                return stopSelf()
            }
            val now = System.currentTimeMillis()
            // From the last change seen, so an event recorded late is still read.
            val events = getSystemService(UsageStatsManager::class.java)!!.queryEvents(since, now)
            val event = UsageEvents.Event()
            while (events?.getNextEvent(event) == true) {
                if (event.eventType != UsageEvents.Event.ACTIVITY_RESUMED) continue
                front = event.packageName
                since = event.timeStamp
            }
            if (left(front, SafetyLists.paymentPackages) && now - since >= SETTLE_MS) return comeBack()
            handler.postDelayed(this, POLL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val watching = notice(this, R.string.payment_off_title, R.string.payment_watch_text)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE).build()
        startForeground(WATCH_NOTICE, watching,
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        val app = intent?.getStringExtra(APP)
        if (app == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        front = app
        since = System.currentTimeMillis() - SETTLE_MS
        deadline = SystemClock.elapsedRealtime() + GIVE_UP_MS
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, POLL_MS)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        super.onDestroy()
    }

    private fun comeBack() {
        try {
            val service = ComponentName(this, DashWindows::class.java).flattenToString()
            val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            Settings.Secure.putString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                withService(enabled, service))
            Settings.Secure.putInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            getSystemService(NotificationManager::class.java)!!.notify(BACK_NOTICE,
                notice(this, R.string.payment_back_title, R.string.payment_back_text).setTimeoutAfter(5_000).build())
        } catch (e: SecurityException) {
            android.util.Log.w("Dash", "Could not switch Dash Controls back on", e)
            askOwner(this)
        }
        stopSelf()
    }
}
