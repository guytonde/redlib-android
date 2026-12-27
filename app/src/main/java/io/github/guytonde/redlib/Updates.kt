package io.github.guytonde.redlib

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Checks the GitHub releases of the repo this APK was built from (baked in by
 * CI as BuildConfig.UPDATE_REPO) and posts a notification when a release newer
 * than the installed build exists. Runs twice a day through JobScheduler and
 * whenever the app opens, if the last check is a few hours old.
 */
object Updates {
    private const val TAG = "redlib-update"
    private const val CHANNEL_ID = "updates"
    private const val NOTIFICATION_ID = 1
    private const val JOB_ID = 1
    private const val PERMISSION_REQUEST = 1

    private const val PREFS = "updates"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_NOTIFIED_TAG = "notified_tag"
    private const val KEY_ASKED_PERMISSION = "asked_permission"

    private val JOB_INTERVAL_MS = TimeUnit.HOURS.toMillis(12)
    private val ON_OPEN_INTERVAL_MS = TimeUnit.HOURS.toMillis(4)

    private val lock = Any()

    val enabled: Boolean get() = BuildConfig.UPDATE_REPO.isNotEmpty()

    data class Release(
        val tag: String,
        val title: String,
        /** Seconds since the epoch. */
        val publishedAt: Long,
        val pageUrl: String,
        val apkUrl: String?,
    )

    /** Parses one release object from the GitHub REST API. */
    fun parseRelease(json: JSONObject): Release {
        val tag = json.getString("tag_name")
        val assets = json.optJSONArray("assets")
        var apk: String? = null
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                if (asset.optString("name").endsWith(".apk")) {
                    apk = asset.optString("browser_download_url").takeIf { it.startsWith("https://") }
                    if (apk != null) break
                }
            }
        }
        val name = if (json.isNull("name")) "" else json.optString("name")
        return Release(
            tag = tag,
            title = name.ifBlank { tag },
            publishedAt = Instant.parse(json.getString("published_at")).epochSecond,
            pageUrl = json.getString("html_url").takeIf { it.startsWith("https://") }
                ?: throw IOException("release page is not https"),
            apkUrl = apk,
        )
    }

    /**
     * A release is newer when it is not the one this APK was published as and
     * it came out after this APK was built.
     */
    fun isNewer(release: Release, ownTag: String, buildTime: Long): Boolean =
        release.tag != ownTag && release.publishedAt > buildTime

    /** Latest non-draft, non-prerelease release, or null when the repo has none. */
    fun fetchLatest(repo: String, apiBase: String = "https://api.github.com"): Release? {
        val connection = URL("$apiBase/repos/$repo/releases/latest").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            connection.setRequestProperty("User-Agent", "redlib-android")
            return when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_OK -> parseRelease(
                    JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                )
                HttpURLConnection.HTTP_NOT_FOUND -> null
                else -> throw IOException("GitHub answered $code")
            }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Checks now (blocking, call off the main thread) and notifies if there is
     * something newer. Returns that release, or null when up to date or the
     * check failed.
     */
    fun checkNow(context: Context): Release? = try {
        runCheck(context)
    } catch (e: Exception) { // never let a check crash the app
        Log.w(TAG, "update check failed", e)
        null
    }

    private fun runCheck(context: Context): Release? {
        if (!enabled) return null
        synchronized(lock) {
            val release = try {
                fetchLatest(BuildConfig.UPDATE_REPO)
            } catch (e: Exception) {
                Log.w(TAG, "update check failed", e)
                return null
            }
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()

            if (release == null || !isNewer(release, BuildConfig.RELEASE_TAG, BuildConfig.BUILD_TIME)) {
                // Up to date, possibly because the user just installed the update.
                notificationManager(context).cancel(NOTIFICATION_ID)
                return null
            }
            Log.i(TAG, "update available: ${release.tag} (installed: ${BuildConfig.RELEASE_TAG.ifEmpty { "dev" }})")
            // One notification per release; a dismissed one stays dismissed.
            if (prefs.getString(KEY_NOTIFIED_TAG, null) != release.tag && notify(context, release)) {
                prefs.edit().putString(KEY_NOTIFIED_TAG, release.tag).apply()
            }
            return release
        }
    }

    /**
     * Called from MainActivity.onCreate: schedules the periodic check, asks for
     * notification permission once, and checks right away if it is due.
     * [onAvailable] runs on a background thread when an update exists but
     * notifications are not allowed, so the activity can show it instead.
     */
    fun onAppOpen(activity: Activity, onAvailable: (Release) -> Unit) {
        if (!enabled) return
        // A failure here must never stop the app from opening.
        try {
            schedule(activity)
            requestPermissionOnce(activity)
        } catch (e: Exception) {
            Log.w(TAG, "could not set up update checks", e)
        }
        val app = activity.applicationContext
        val last = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_CHECK, 0)
        if (System.currentTimeMillis() - last < ON_OPEN_INTERVAL_MS) return
        Thread({
            val release = checkNow(app)
            if (release != null && !canNotify(app)) onAvailable(release)
        }, "update-check").apply {
            isDaemon = true
            start()
        }
    }

    /** Forward Activity.onRequestPermissionsResult here. */
    fun onPermissionResult(context: Context, requestCode: Int, grantResults: IntArray) {
        if (requestCode != PERMISSION_REQUEST) return
        if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) return
        val app = context.applicationContext
        // An update may already have been found while notifications were off.
        Thread({ checkNow(app) }, "update-check").apply {
            isDaemon = true
            start()
        }
    }

    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val pending = scheduler.getPendingJob(JOB_ID)
        if (pending != null && pending.intervalMillis == JOB_INTERVAL_MS) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, UpdateJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(JOB_INTERVAL_MS, TimeUnit.HOURS.toMillis(2))
            .setPersisted(true) // survives reboots; needs RECEIVE_BOOT_COMPLETED
            .build()
        val result = try {
            scheduler.schedule(job)
        } catch (e: Exception) { // e.g. SecurityException for a missing permission
            Log.w(TAG, "could not schedule update checks", e)
            return
        }
        if (result != JobScheduler.RESULT_SUCCESS) Log.w(TAG, "could not schedule update checks")
    }

    private fun requestPermissionOnce(activity: Activity) {
        if (Build.VERSION.SDK_INT < 33) return
        if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ASKED_PERMISSION, false)) return
        prefs.edit().putBoolean(KEY_ASKED_PERMISSION, true).apply()
        activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), PERMISSION_REQUEST)
    }

    private fun canNotify(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = notificationManager(context)
        if (!manager.areNotificationsEnabled()) return false
        val channel = manager.getNotificationChannel(CHANNEL_ID)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** Returns false when notifications are turned off for the app. */
    private fun notify(context: Context, release: Release): Boolean {
        val manager = notificationManager(context)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        if (!canNotify(context)) return false

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.update_title))
            .setContentText(context.getString(R.string.update_text, release.title))
            .setContentIntent(viewIntent(context, 0, release.pageUrl))
            .setAutoCancel(true)
        release.apkUrl?.let { apk ->
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_notification),
                    context.getString(R.string.update_download),
                    viewIntent(context, 1, apk),
                ).build()
            )
        }
        manager.notify(NOTIFICATION_ID, builder.build())
        return true
    }

    private fun viewIntent(context: Context, requestCode: Int, url: String): PendingIntent =
        PendingIntent.getActivity(
            context,
            requestCode,
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun notificationManager(context: Context) =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
}
