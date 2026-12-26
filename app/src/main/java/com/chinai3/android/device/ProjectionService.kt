package com.chinai3.android.device

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.chinai3.android.App

/**
 * Holds the mediaProjection foreground service AND acquires the projection.
 *
 * Two ordering rules have to be satisfied, and getting either wrong produces the
 * same misleading "Media projections require a foreground service of type
 * ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION":
 *
 *  1. The foreground service must ALREADY be running. `startForegroundService()`
 *     only schedules that, so `getMediaProjection()` must not be called from the
 *     activity's consent callback on the next line — it has to happen here, after
 *     `startForeground()` returns.
 *
 *  2. `startForeground()` must actually register the MEDIA_PROJECTION type. The
 *     3-arg overload exists since API 29, and passing FOREGROUND_SERVICE_TYPE_NONE
 *     does NOT inherit the manifest type on every version — it registers the
 *     service with no type at all, which fails the check above. So the type is
 *     passed on every API level that has the overload.
 */
class ProjectionService : Service() {

    companion object {
        private const val TAG = "ProjectionService"
        const val EXTRA_RESULT_CODE = "com.chinai3.android.extra.RESULT_CODE"
        const val EXTRA_DATA = "com.chinai3.android.extra.DATA"
        private const val NOTIF_ID = 1001
        private const val MAX_ATTEMPTS = 4
        private const val RETRY_DELAY_MS = 400L
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()

        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data = intent?.parcelableExtra<Intent>(EXTRA_DATA)

        attempt(code, data, attempt = 1)
        return START_NOT_STICKY
    }

    /**
     * Registering the service can become visible to ActivityManager a moment
     * after startForeground() returns, and the projection check reads it back.
     * Retrying briefly is cheaper (and far less confusing) than failing.
     */
    private fun attempt(code: Int, data: Intent?, attempt: Int) {
        val capture = (application as App).capture
        capture.start(code, data)

        if (capture.isProjecting) {
            Log.i(TAG, "projection established on attempt $attempt")
            toast("屏幕录制已开启")
            return
        }

        if (attempt < MAX_ATTEMPTS) {
            Log.w(TAG, "attempt $attempt failed (${capture.lastError}); retrying")
            Handler(Looper.getMainLooper()).postDelayed(
                { attempt(code, data, attempt + 1) }, RETRY_DELAY_MS,
            )
            return
        }

        val err = capture.lastError ?: "未知原因"
        Log.e(TAG, "projection failed after $attempt attempts: $err")
        toast("屏幕录制失败：$err\n(Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
        stopSelf()
    }

    override fun onDestroy() {
        // The service exists only to hold the FGS token for a live projection.
        (application as App).capture.stop()
        super.onDestroy()
    }

    private fun toast(msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    @Suppress("DEPRECATION")
    private inline fun <reified T : android.os.Parcelable> Intent.parcelableExtra(key: String): T? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            getParcelableExtra(key, T::class.java)
        else
            getParcelableExtra(key) as? T

    private fun startForegroundCompat() {
        val mgr = getSystemService(NotificationManager::class.java)
        val chanId = "screen_capture"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val chan = NotificationChannel(
                chanId,
                getString(com.chinai3.android.R.string.proj_channel),
                NotificationManager.IMPORTANCE_MIN,
            )
            chan.setShowBadge(false)
            mgr?.createNotificationChannel(chan)
        }
        val n: Notification = Notification.Builder(this, chanId)
            .setContentTitle(getString(com.chinai3.android.R.string.app_name))
            .setContentText(getString(com.chinai3.android.R.string.proj_channel))
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // API 29 is where both the typed overload and
            // FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION appeared. Pass it from
            // there on — do NOT fall back to 0 for 29..33.
            try {
                // microphone is included because 实时监听插话 records while the
                // app is in the background, which needs this type declared on
                // the running foreground service.
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(NOTIF_ID, n, type)
                return
            } catch (t: Throwable) {
                Log.w(TAG, "typed startForeground failed, falling back", t)
            }
        }
        startForeground(NOTIF_ID, n)
    }
}
