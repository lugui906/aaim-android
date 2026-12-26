package com.chinai3.android

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃取证。
 *
 * 闪退时用户只能看到"应用已停止"，拿不到栈；而这台机器上的开发环境又不一定
 * 连着 adb。所以崩溃时把栈（外加本进程最近的 logcat）写成一个 txt 放到
 * 「下载」目录——用手机自带的文件管理器就能打开，发给开发者即可定位。
 *
 * 只写文件，不做任何 UI（此时 Activity 已经在销毁流程里，弹窗只会再崩一次）。
 */
object CrashLog {

    private const val TAG = "CrashLog"

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { write(app, thread, error) }
                .onFailure { Log.e(TAG, "写崩溃日志失败", it) }
            // 交回系统：保留系统的"应用已停止"行为，不要吞掉崩溃。
            previous?.uncaughtException(thread, error)
        }
    }

    private fun write(ctx: Context, thread: Thread, error: Throwable) {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val body = buildString {
            appendLine("Aaim 崩溃报告")
            appendLine("时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("版本: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("机型: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("线程: ${thread.name}")
            appendLine()
            appendLine("===== 异常栈 =====")
            val sw = StringWriter()
            PrintWriter(sw).use { error.printStackTrace(it) }
            appendLine(sw.toString())
            appendLine("===== 本进程最近日志 =====")
            appendLine(runCatching { logcat() }.getOrElse { "（读不到 logcat：${it.message}）" })
        }
        Log.e(TAG, body)

        val name = "Aaim-crash-$stamp.txt"
        if (writeToDownloads(ctx, name, body)) return
        // 下载目录写不进去就退到应用自己的外部目录（仍可被文件管理器看到）。
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        runCatching { File(dir, name).writeText(body) }
    }

    /** 下载目录：Android 10+ 走 MediaStore，老系统直接写公共目录。 */
    private fun writeToDownloads(ctx: Context, name: String, body: String): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return false
            resolver.openOutputStream(uri)?.use { it.write(body.toByteArray()) }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            File(dir, name).writeText(body)
            true
        }
    }.getOrDefault(false)

    /** 只拿得到本进程自己的日志，这正好够用（崩溃就在本进程里）。 */
    private fun logcat(): String {
        val p = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "800")
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().readText()
        runCatching { p.waitFor() }
        return out.takeLast(200_000)
    }
}
