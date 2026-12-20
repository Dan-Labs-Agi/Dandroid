package com.dandroid.update

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.dandroid.BuildConfig
import com.dandroid.MainActivity
import com.dandroid.R
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A GitHub release built by .github/workflows/release.yml. Its tag ends in the APK's versionCode. */
internal data class Release(val tag: String, val versionCode: Int, val apkUrl: String, val notes: String, val size: Long)

/**
 * App updates from the GitHub Releases page: check for a newer release, notify about it, and
 * download and install its APK.
 */
internal object Updates {
    const val REPO = "rajarshidattapy/Dandroid"
    const val EXTRA = "dandroid_update"
    private const val TAG = "DandroidUpdate"
    private const val CHANNEL = "updates"
    private const val NOTIFY_ID = 7301
    private const val JOB_ID = 7302
    private const val PREFS = "updates"
    private const val KEY_NOTIFIED = "notified"
    private const val KEY_CHECKED = "checked"

    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS).build()
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var downloading = false

    /** Latest published release, or null when there is none or GitHub can't be reached. */
    fun latest(): Release? = runCatching {
        val request = Request.Builder().url("https://api.github.com/repos/$REPO/releases/latest")
            .header("Accept", "application/vnd.github+json").build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            parse(JSONObject(checkNotNull(response.body).string()))
        }
    }.onFailure { Log.w(TAG, "Update check failed", it) }.getOrNull()

    fun parse(json: JSONObject): Release? {
        val tag = json.optString("tag_name")
        val code = tag.substringAfterLast('.').toIntOrNull() ?: return null
        val assets = json.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            if (asset.optString("name").endsWith(".apk")) return Release(tag, code,
                asset.getString("browser_download_url"), json.optString("body"), asset.optLong("size"))
        }
        return null
    }

    /**
     * Releases are signed `com.dandroid` builds. A debug build (`com.dandroid.debug`) would install
     * them as a second app instead of updating itself, so debug builds never offer them.
     */
    val supported get() = !BuildConfig.DEBUG

    fun isNewer(release: Release) = supported && release.versionCode > BuildConfig.VERSION_CODE

    /** Check every few hours in the background, even when the app isn't open. */
    fun schedule(context: Context) {
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return
        if (!supported) return jobs.cancel(JOB_ID)
        if (jobs.getPendingJob(JOB_ID) != null) return
        jobs.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, UpdateJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(TimeUnit.HOURS.toMillis(6))
            .setPersisted(true)
            .build())
    }

    /** Background check: post a notification once per new release. Returns when finished. */
    fun checkAndNotify(context: Context) {
        if (!supported) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_CHECKED, System.currentTimeMillis()).apply()
        val release = latest() ?: return
        if (!isNewer(release) || prefs.getString(KEY_NOTIFIED, null) == release.tag) return
        // Only remember the release once the notification was shown; if notifications are off,
        // announce it again after they are allowed.
        if (notifyAvailable(context, release)) prefs.edit().putString(KEY_NOTIFIED, release.tag).apply()
    }

    /** Check when the app opens, at most once an hour. */
    fun checkSoon(context: Context) {
        if (!supported) return
        val app = context.applicationContext
        val last = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_CHECKED, 0)
        if (System.currentTimeMillis() - last < TimeUnit.HOURS.toMillis(1)) return
        worker.execute { checkAndNotify(app) }
    }

    private fun channel(context: Context): NotificationManager {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,
            context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT))
        return manager
    }

    private fun notifyAvailable(context: Context, release: Release): Boolean {
        val open = Intent(context, MainActivity::class.java).putExtra(EXTRA, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap = PendingIntent.getActivity(context, NOTIFY_ID, open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return post(context, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(context.getString(R.string.update_available, release.tag))
            .setContentText(context.getString(R.string.update_tap_download))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build())
    }

    fun canNotify(context: Context) = context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED && context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    /** Returns false when Android won't show notifications for Dandroid. */
    private fun post(context: Context, notification: Notification): Boolean {
        if (!canNotify(context)) return false
        channel(context).notify(NOTIFY_ID, notification)
        return true
    }

    /**
     * "Check for updates" from the menu: ask GitHub, then offer the download. [show] displays the
     * prompt so the activity can track and dismiss it with its other dialogs.
     */
    fun checkNow(activity: Activity, show: (AlertDialog.Builder) -> Unit) {
        if (!supported) {
            Toast.makeText(activity, R.string.update_debug_build, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(activity, R.string.update_checking, Toast.LENGTH_SHORT).show()
        worker.execute {
            val release = latest()
            main.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                when {
                    release == null -> Toast.makeText(activity, R.string.update_failed, Toast.LENGTH_LONG).show()
                    !isNewer(release) -> Toast.makeText(activity,
                        activity.getString(R.string.update_latest, BuildConfig.VERSION_NAME), Toast.LENGTH_LONG).show()
                    else -> show(offer(activity, release))
                }
            }
        }
    }

    private fun offer(activity: Activity, release: Release): AlertDialog.Builder {
        val mb = release.size / (1024 * 1024)
        val notes = release.notes.lines().filter { it.isNotBlank() }.take(8).joinToString("\n")
        return AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_available, release.tag))
            .setMessage(activity.getString(R.string.update_message, BuildConfig.VERSION_NAME, mb) +
                if (notes.isEmpty()) "" else "\n\n$notes")
            .setPositiveButton(R.string.update_download) { _, _ -> download(activity, release) }
            .setNegativeButton(R.string.update_later, null)
    }

    private fun download(activity: Activity, release: Release) {
        val app = activity.applicationContext
        if (!app.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(activity, R.string.update_allow_install, Toast.LENGTH_LONG).show()
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${app.packageName}")))
            return
        }
        if (downloading) return
        downloading = true
        Toast.makeText(activity, R.string.update_downloading, Toast.LENGTH_SHORT).show()
        worker.execute {
            val dir = File(app.cacheDir, "updates").apply { mkdirs(); listFiles()?.forEach(File::delete) }
            val apk = File(dir, "dandroid-${release.tag}.apk")
            val result = runCatching {
                http.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { response ->
                    check(response.isSuccessful) { "HTTP ${response.code}" }
                    val body = checkNotNull(response.body)
                    val total = body.contentLength()
                    var done = 0L
                    var shown = -1
                    body.byteStream().use { input ->
                        apk.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                done += read
                                val percent = if (total > 0) (done * 100 / total).toInt() else 0
                                if (percent / 5 != shown) {
                                    shown = percent / 5
                                    progress(app, release, percent, total <= 0)
                                }
                            }
                        }
                    }
                }
            }
            downloading = false
            main.post {
                result.onSuccess { install(app, apk, release) }.onFailure {
                    Log.w(TAG, "Update download failed", it)
                    channel(app).cancel(NOTIFY_ID)
                    Toast.makeText(app, R.string.update_download_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun progress(context: Context, release: Release, percent: Int, unknown: Boolean) {
        post(context, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(context.getString(R.string.update_downloading_title, release.tag))
            .setProgress(100, percent, unknown)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build())
    }

    private fun install(context: Context, apk: File, release: Release) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        // Tapping the notification installs too, in case Android blocks opening the installer now.
        val tap = PendingIntent.getActivity(context, NOTIFY_ID + 1, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        post(context, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(context.getString(R.string.update_ready, release.tag))
            .setContentText(context.getString(R.string.update_tap_install))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build())
        runCatching { context.startActivity(intent) }
    }
}

/** Periodic background update check scheduled by [Updates.schedule]. */
class UpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            Updates.checkAndNotify(applicationContext)
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters) = true
}
