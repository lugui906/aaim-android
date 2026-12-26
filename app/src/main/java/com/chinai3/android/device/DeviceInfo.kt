package com.chinai3.android.device

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log

private const val TAG = "DeviceInfo"

/** Launchable-app inventory, foreground detection, clipboard — the "what am I looking at" layer. */
class DeviceInfo(private val ctx: Context) {

    data class AppEntry(val pkg: String, val label: String, val system: Boolean)

    fun launcherApps(includeSystem: Boolean = false): List<AppEntry> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (t: Throwable) {
            Log.w(TAG, "queryIntentActivities failed", t)
            emptyList()
        }
        val seen = HashSet<String>()
        val out = ArrayList<AppEntry>(resolved.size)
        for (ri in resolved) {
            val ai = ri.activityInfo?.applicationInfo ?: continue
            val pkg = ai.packageName ?: continue
            if (!seen.add(pkg)) continue
            val sys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (sys && !includeSystem) continue
            val label = try { pm.getApplicationLabel(ai).toString() } catch (_: Throwable) { pkg }
            out.add(AppEntry(pkg, label, sys))
        }
        return out.sortedBy { it.label }
    }

    /**
     * Launches an app and WAITS until it is actually in front.
     *
     * The model used to follow every launch with `wait(2000)`, which is both
     * slower than needed and still a guess. Polling the foreground package
     * costs a few hundred ms in the common case and removes an entire model
     * round trip from the loop, which is where the real latency lives.
     */
    fun launch(pkg: String, timeoutMs: Long = 2500): String {
        val pm = ctx.packageManager
        val intent = pm.getLaunchIntentForPackage(pkg)
            ?: return "no_launch_intent: $pkg"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val startedAt = System.currentTimeMillis()
        return try {
            ctx.startActivity(intent)
            // "unknown" means we cannot tell; do not spin for the full timeout.
            var waited = 0L
            while (waited < timeoutMs) {
                val fg = foregroundPackage()
                if (fg == pkg) {
                    return "launched $pkg (前台已就绪，${System.currentTimeMillis() - startedAt}ms)"
                }
                if (fg.isNotEmpty() && fg != "unknown" && waited > 600) {
                    // Something else came to the front — report it instead of
                    // pretending the launch worked.
                    return "launched $pkg，但前台现在是 $fg（可能被弹窗或权限页挡住）"
                }
                Thread.sleep(100)
                waited += 100
            }
            "launched $pkg（等了 ${timeoutMs}ms 仍未切到前台，可直接 read_screen 看看）"
        } catch (t: Throwable) {
            "launch_failed: ${t.message}"
        }
    }

    fun openUrl(url: String): String = try {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        "opened $url"
    } catch (t: Throwable) {
        "open_url_failed: ${t.message}"
    }

    fun openSettings(): String = try {
        ctx.startActivity(
            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        "opened_settings"
    } catch (t: Throwable) {
        "settings_failed: ${t.message}"
    }

    fun deviceSummary(): String {
        val dm = ctx.resources.displayMetrics
        return buildString {
            append("model=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
            append("android=").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("screen=").append(dm.widthPixels).append('x').append(dm.heightPixels)
            append(" density=").append(dm.densityDpi).append('\n')
            append("projection=").append(Projections.state()).append('\n')
            append("accessibility=").append(AgentAccessibilityService.isEnabled).append('\n')
        }
    }

    object Projections {
        @Volatile
        var state: () -> String = { "unknown" }
    }

    fun clipboardGet(): String {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        return try {
            cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
        } catch (_: Throwable) { "" }
    }

    fun clipboardSet(text: String): String {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return "no_clipboard_service"
        return try {
            cm.setPrimaryClip(ClipData.newPlainText("chinai3", text))
            "clipboard_set"
        } catch (t: Throwable) {
            "clipboard_failed: ${t.message}"
        }
    }

    /**
     * Best-effort foreground package without the UsageStats permission.
     * UsageStats would need a special-access screen; not worth it — the vision
     * path already tells the model what is on screen.
     */
    fun foregroundPackage(): String {
        // The accessibility tree already knows the active window and reading it
        // is a single cheap call, whereas getRunningTasks is deprecated and on
        // modern Android often reports our own process instead of the real
        // foreground app.
        AgentAccessibilityService.instance?.foregroundPackage()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            @Suppress("DEPRECATION")
            val t = am.getRunningTasks(1)
            t?.firstOrNull()?.baseActivity?.packageName ?: "unknown"
        } catch (_: Throwable) {
            "unknown"
        }
    }
}