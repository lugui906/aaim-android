package com.chinai3.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.io.File

import android.app.Activity
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebResourceError
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.chinai3.android.device.AgentAccessibilityService
import com.chinai3.android.device.AndroidMic
import com.chinai3.android.device.ProjectionService
import com.chinai3.android.device.ScheduleAlarmScheduler
import com.chinai3.android.agent.AgentRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "MainActivity"
private const val BASE = "http://127.0.0.1:8731"

/**
 * WebView host for the reused chinai3 front-end, plus the native permission
 * panel. Android will not let a WebView grant itself screen capture, SAF tree
 * access or accessibility, so those three must be driven from native code —
 * that panel is the only genuinely new UI this port needs.
 */
class MainActivity : AppCompatActivity() {
    private var micPermissionRequest: PermissionRequest? = null
    private val micPermissionCode = 4101
    private val androidMic by lazy { AndroidMic(this) }


    private lateinit var web: WebView
    private val app by lazy { application as App }

    /** 系统栏实际占用的高度（物理像素），转成 CSS px 后写进页面的 --sat / --sab。 */
    private var insetTopPx = 0
    private var insetBottomPx = 0

    /**
     * targetSdk 35 起 Android 15 强制 edge-to-edge：WebView 会铺到状态栏和手势条下面，
     * 而 WebView 里 env(safe-area-inset-*) 恒为 0（那个变量只有 Safari 和带
     * viewport-fit=cover 的内核才给）。不补这一步，顶栏文字和子页面抬头会被状态栏压住，
     * 输入框底部也会压在手势条上。这里把真实 inset 按 CSS px 注入，交给 android-ui.css 消费。
     */
    private fun pushSafeArea() {
        if (!::web.isInitialized) return
        val d = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        val top = Math.round(insetTopPx / d)
        val bottom = Math.round(insetBottomPx / d)
        val js = "document.documentElement.style.setProperty('--sat','${top}px');" +
            "document.documentElement.style.setProperty('--sab','${bottom}px');"
        web.post { runCatching { web.evaluateJavascript(js, null) } }
    }

    companion object {
        /** Set by the agent's requestScreenCapture tool. */
        const val ACTION_REQUEST_PROJECTION = "com.chinai3.android.action.REQUEST_PROJECTION"

        /** Agent 请求文件夹授权：直接弹出系统的文件夹选择器。 */
        const val ACTION_REQUEST_FOLDER = "com.chinai3.android.action.REQUEST_FOLDER"

        /**
         * 返回键先问页面：关掉最上面那层弹层/抽屉，返回 true 表示已处理。
         *
         * 用 evaluateJavascript 而不是让 JS 反向 push 状态，是为了避免
         * "标志没同步上 → 返回键被吞掉/误退出"这类竞态：每次都现场问一遍，
         * 代价只是一次同进程 JS 调用。
         */
        private const val BACK_JS =
            "(function(){try{return window.AaimBack?!!window.AaimBack():false}catch(e){return false}})()"
    }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK && res.data != null) {
                // Do NOT call capture.start() here. Android 10+ requires a running
                // mediaProjection foreground service BEFORE getMediaProjection(),
                // and startForegroundService() is asynchronous — doing both here
                // is a race that silently loses the projection. Hand the consent
                // token to the service and let it start the capture after
                // startForeground() returns.
                startForegroundService(
                    Intent(this, ProjectionService::class.java).apply {
                        putExtra(ProjectionService.EXTRA_RESULT_CODE, res.resultCode)
                        putExtra(ProjectionService.EXTRA_DATA, res.data)
                    }
                )
                // The service toasts the real outcome; re-read status a beat later
                // so this panel does not show a stale "未开启".
                Handler(Looper.getMainLooper()).postDelayed({ refreshPanel() }, 900)
            } else {
                toast("未授予屏幕录制权限，AI 看不到屏幕")
            }
        }

    private val treeLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val uri = res.data?.data
            if (res.resultCode == RESULT_OK && uri != null) {
                // Repeatable: each launch adds one more folder.
                val name = app.storage.addTree(uri)
                toast(if (name != null) "已添加文件夹：$name" else "授权失败")
            }
            refreshPanel()
        }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == micPermissionCode) {
            val req = micPermissionRequest
            micPermissionRequest = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                req?.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            } else {
                req?.deny()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        web = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
                // The front-end is served from our own loopback server; keep it isolated.
                // allowContentAccess MUST stay true: the file picker returns
                // content:// URIs, and the WebView needs to read them to build the
                // multipart body it POSTs to /api/upload.
                allowFileAccess = false
                allowContentAccess = true
            }
            // Long-press must reach the page: in a WebView that is how the user
            // selects part of an answer and copies it. (The desktop UI's
            // contextmenu blocker is neutralised in android-ui.js.)
            isLongClickable = true

            // 原生录音桥：Android WebView 没有 Web Speech API，后端 arecord
            // 也不存在。app.js 在 Android 上用这里的 AudioRecord 录 WAV，
            // 再交给 /api/asr/native 走 DeepSeek 识别。
            addJavascriptInterface(object {
                @JavascriptInterface
                fun start(): String = androidMic.start() ?: ""

                @JavascriptInterface
                fun stop(): String = androidMic.stop() ?: ""

                @JavascriptInterface
                fun cancel() { androidMic.cancel() }

                @JavascriptInterface
                fun level(): Double = androidMic.level

                @JavascriptInterface
                fun hasPermission(): Boolean = androidMic.hasPermission()
            }, "AaimAndroidMic")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView?, r: WebResourceRequest?): Boolean {
                    val u = r?.url ?: return false
                    // Only our loopback origin runs in-app; anything else goes to the system.
                    if (u.host == "127.0.0.1" || u.host == "localhost") return false
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, u)); true
                    } catch (_: Throwable) { true }
                }

                override fun onReceivedError(
                    v: WebView?,
                    req: WebResourceRequest?,
                    err: WebResourceError?,
                ) {
                    // The loopback server binds asynchronously in App.onCreate, so a
                    // first-paint race is possible. Retry the MAIN frame only.
                    if (req?.isForMainFrame == true) {
                        Log.w(TAG, "web load failed (${err?.description}); retrying")
                        loadWhenServerReady(retry = true)
                    }
                }

                override fun onPageFinished(v: WebView?, url: String?) {
                    // 页面重新加载后 documentElement 的 inline style 会丢，安全区变量要重写一遍。
                    pushSafeArea()
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest?) {
                    if (request == null) return
                    val wantsAudio = request.resources.any { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE }
                    if (!wantsAudio) {
                        request.deny()
                        return
                    }
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    } else {
                        micPermissionRequest = request
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), micPermissionCode)
                    }
                }

                override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                    Log.d(TAG, "[web] ${m.message()} @${m.lineNumber()}")
                    return true
                }

                /**
                 * Without this, clicking the paperclip (or any `<input type=file>`)
                 * does absolutely nothing: the WebView has no default file picker.
                 * That was the whole of "添加文件点击无效".
                 */
                override fun onShowFileChooser(
                    v: WebView?,
                    cb: ValueCallback<Array<Uri>>?,
                    params: FileChooserParams?,
                ): Boolean {
                    // Cancel any previous, still-pending request first.
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = cb
                    val intent = params?.createIntent()
                        ?: Intent(Intent.ACTION_GET_CONTENT).apply { type = "*/*" }
                    return try {
                        filePicker.launch(intent)
                        true
                    } catch (t: Throwable) {
                        Log.w(TAG, "file chooser launch failed", t)
                        filePathCallback = null
                        false
                    }
                }
            }
            addJavascriptInterface(AndroidBridge(), "ChinAI3")
        }
        root.addView(
            web,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0).apply { weight = 1f }
        )

        // No native chrome: the settings entry lives inside the web UI's ⋯ menu
        // (injected by syncWebAssets) and calls ChinAI3.openSetup() through the
        // JS bridge. A native bar wasted vertical space on every screen and
        // duplicated what the reused UI already provides.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(root)

        // 让页面自己处理系统栏（edge-to-edge），真实 inset 通过 --sat / --sab 传下去。
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val top = bars.top
            // 键盘弹出时 IME 比导航栏高：底部取两者最大值，输入框才不会被键盘盖住。
            val bottom = maxOf(bars.bottom, ime.bottom)
            if (top != insetTopPx || bottom != insetBottomPx) {
                insetTopPx = top
                insetBottomPx = bottom
                pushSafeArea()
            }
            insets
        }
        root.post { ViewCompat.requestApplyInsets(root) }

        installBackHandler()
        loadWhenServerReady()
        handleIntentAction(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentAction(intent)
    }

    /**
     * "帮我申请录屏" — the agent's `requestScreenCapture` tool fires this.
     *
     * A MediaProjection consent dialog can only be launched from a foreground
     * Activity, so the tool brings MainActivity up first and then we post the
     * launcher here (400ms: onCreate still owns the window).
     *
     * Once the dialog is on screen the agent taps 立即开始 through
     * accessibility — the same way it taps anything else.
     */
    private fun handleIntentAction(intent: Intent?) {
        if (intent?.action == ACTION_REQUEST_FOLDER) {
            intent.action = null
            window?.decorView?.postDelayed({
                runCatching {
                    treeLauncher.launch(
                        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                            addFlags(
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
                            )
                        },
                    )
                }.onFailure { toast("无法打开文件夹选择器：${it.message}") }
            }, 400)
            return
        }
        if (intent?.action != ACTION_REQUEST_PROJECTION) return
        // Consume it: a rotation recreates the Activity from the same Intent and
        // would otherwise re-open the consent dialog.
        intent.action = null
        window?.decorView?.postDelayed({
            runCatching { projectionLauncher.launch(app.capture.consentIntent()) }
                .onFailure { toast("无法弹出录屏授权：${it.message}") }
        }, 400)
    }

    private var loadRetries = 0

    /** Pending `<input type=file>` request; WebView hands us the callback to fulfil. */
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    /** Photo the camera is currently writing, and a guard against double launches. */
    private var pendingPhoto: java.io.File? = null
    private var cameraBusy = false

    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { ok ->
        cameraBusy = false
        val file = pendingPhoto
        pendingPhoto = null
        if (!ok || file == null || !file.isFile || file.length() == 0L) {
            // A cancelled shot should not leave a zero-byte file in the list.
            file?.delete()
            toast("已取消拍照")
            return@registerForActivityResult
        }
        // Hand it to the web layer, which appends it to attachedFiles exactly like
        // an uploaded file so /api/chat picks it up as an image.
        val js = "window.ChinAI3OnPhoto && window.ChinAI3OnPhoto(" +
            "${jsQuote(file.name)}, ${jsQuote(file.absolutePath)})"
        web.evaluateJavascript(js, null)
    }

    /** Quotes a string for embedding in a Javascript call. */
    private fun jsQuote(s: String): String =
        "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n") + "'"

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        cb.onReceiveValue(urisFrom(result.resultCode, result.data))
    }

    private fun urisFrom(resultCode: Int, data: Intent?): Array<Uri>? = when {
        resultCode != Activity.RESULT_OK -> null
        data?.clipData != null -> {
            val c = data.clipData!!
            Array(c.itemCount) { c.getItemAt(it).uri }
        }
        data?.data != null -> arrayOf(data.data!!)
        else -> null
    }

    /**
     * The Ktor server binds on a background thread in App.onCreate, so loading
     * the URL straight away is a race that shows up as a blank WebView. Poll the
     * port off the main thread and only navigate once something is listening.
     */
    private fun loadWhenServerReady(retry: Boolean = false) {
        if (retry) {
            if (++loadRetries > 3) {
                Log.e(TAG, "giving up after $loadRetries load retries")
                return
            }
        }
        val main = Handler(Looper.getMainLooper())
        val deadline = System.currentTimeMillis() + if (retry) 5_000 else 15_000
        var tries = 0

        fun attempt() {
            Thread {
                val listening = runCatching {
                    java.net.Socket("127.0.0.1", 8731).use { true }
                }.getOrDefault(false)

                main.post {
                    when {
                        listening -> web.loadUrl("$BASE/")
                        System.currentTimeMillis() < deadline -> {
                            tries++
                            main.postDelayed({ attempt() }, 200)
                        }
                        else -> {
                            Log.e(TAG, "server never came up after $tries tries")
                            web.loadData(
                                "<html><body style='font-family:sans-serif;padding:24px'>" +
                                    "<h3>本地服务未启动</h3>" +
                                    "<p>Aaim 的内嵌服务没能在 127.0.0.1:8731 上监听。" +
                                    "请完全退出后重新打开应用。</p>" +
                                    "<button style='padding:10px 16px;font-size:15px' " +
                                    "onclick=\"try{ChinAI3.openSetup()}catch(e){}\">" +
                                    "打开权限 / 设置</button></body></html>",
                                "text/html; charset=utf-8", "UTF-8",
                            )
                        }
                    }
                }
            }.start()
        }
        attempt()
    }

    /**
     * 页面里有东西可以关（弹层 / 侧栏抽屉 / 下拉菜单）时由 JS 置 true。
     *
     * 返回键不能直接退出应用：手机上随手打开一个弹层（设置、收藏、记忆…）后，
     * 第一反应是"按返回把它关掉"，而原来的实现是 `web.canGoBack()` 否则直接
     * finish()，单页应用的 history 几乎是空的，于是按返回 = 立刻退出。
     *
     * 由 JS 侧维护这个标志（见 android-ui.js 的 initBackHandler），
     * 按下返回时先请页面关掉最上面那一层。
     */
    @Volatile
    private var backConsumed = false

    /** 让页面接管一次返回键；页面说"没东西可关"时回到默认行为。 */
    private fun handleBackByPage() {
        web.evaluateJavascript(BACK_JS) { result ->
            if (result == "true") return@evaluateJavascript
            // 标志过期（页面里其实没东西可关了）→ 别吞掉这次返回
            backConsumed = false
            defaultBack()
        }
    }

    /**
     * 默认返回行为：先退回 WebView 上一条历史，没有就退出。
     *
     * 注意不能调 `super.onBackPressed()`：AppCompatActivity 的实现会转发到
     * onBackPressedDispatcher，而我们的 callback 是 enabled 的，会再回到这里
     * ——直接死循环。所以"退出"这一步自己 finish()。
     */
    private fun defaultBack() {
        if (web.canGoBack()) web.goBack()
        else finish()
    }

    /**
     * 返回键接管。
     *
     * 用 OnBackPressedDispatcher 而不是重写 onBackPressed()：targetSdk 35 在
     * Android 13+ 走的是 OnBackInvokedCallback，系统**不会**再调
     * onBackPressed()。androidx.activity 1.6+ 的 dispatcher 两种路径都覆盖。
     */
    private fun installBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (backConsumed) handleBackByPage() else defaultBack()
            }
        })
    }

    override fun onResume() {
        super.onResume()
        app.uiVisible = true
        // The user is looking at the app: the background-task notifications have
        // done their job.
        app.notifier.clear()
        askNotificationPermission()
    }

    override fun onPause() {
        app.uiVisible = false
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { androidMic.cancel() }
        web.removeJavascriptInterface("AaimAndroidMic")
        super.onDestroy()
    }

    /**
     * Android 13+ drops notifications without this grant. Without it the user
     * gets no visibility at all while the agent works in the background, so ask
     * once — but never block on it.
     */
    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) return
        runCatching {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 9001)
        }
    }

    // ------------------------------------------------------------ setup panel

    private fun showSetupPanel() {
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        scroll.addView(box)

        fun section(t: String) = box.addView(
            TextView(this).apply {
                text = t
                textSize = 17f
                setTextColor(0xFF4C8DFF.toInt())
                setPadding(0, dp(18), 0, dp(6))
            }
        )

        val status = TextView(this).apply { textSize = 13f; setPadding(0, dp(4), 0, dp(4)) }

        fun mkBtn(label: String, action: () -> Unit) = box.addView(
            Button(this).apply { text = label; setOnClickListener { action(); refreshPanel() } },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        section("1 · 屏幕录制（AI 的眼睛）")
        status.append("状态：${if (app.capture.isProjecting) "已开启" else "未开启"}\n")
        if (!app.capture.isProjecting) {
            app.capture.lastError?.let { status.append("原因：$it\n") }
        }
        status.append("Android ${android.os.Build.VERSION.RELEASE} / API ${android.os.Build.VERSION.SDK_INT}\n")
        box.addView(status)
        mkBtn(if (app.capture.isProjecting) "重新授权录屏" else "开启屏幕录制") {
            projectionLauncher.launch(app.capture.consentIntent())
        }

        section("2 · 无障碍手势（AI 的手）")
        box.addView(TextView(this).apply {
            text = "状态：${if (AgentAccessibilityService.isEnabled) "已开启" else "未开启（AI 只能看，不能点）"}"
            textSize = 13f
        })
        mkBtn("打开无障碍设置") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        section("3 · 文件夹授权（可添加多个）")
        val dirList = app.storage.listRoots()
        box.addView(TextView(this).apply {
            text = if (dirList.isEmpty()) {
                "尚未授权任何文件夹（只能访问应用私有目录）"
            } else {
                "已授权 ${dirList.size} 个文件夹"
            }
            textSize = 13f
        })

        dirList.forEach { r ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, 0)
            }
            row.addView(
                TextView(this).apply {
                    text = "📁 ${r.name}"
                    textSize = 13f
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { weight = 1f },
            )
            row.addView(
                Button(this).apply {
                    text = "移除"
                    setOnClickListener {
                        app.storage.removeTree(r.name)
                        toast("已移除 ${r.name}")
                        refreshPanel()
                    }
                }
            )
            box.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }

        // SAF's tree picker returns exactly one folder per launch, so "add
        // several" means this button stays available after each grant.
        mkBtn("＋ 添加文件夹") {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            }
            treeLauncher.launch(i)
        }
        if (dirList.isNotEmpty()) {
            mkBtn("清空全部授权") {
                app.storage.clearTrees()
                toast("已清空授权")
                refreshPanel()
            }
        }

        box.addView(TextView(this).apply {
            text = if (com.chinai3.android.fs.Storage(this@MainActivity).hasAllFiles()) {
                "所有文件访问：已授予（可读写 /storage/emulated/0 下任意路径）"
            } else {
                "所有文件访问：未授予。授予后可读写整个共享存储，不必逐个文件夹授权。"
            }
            textSize = 12f
            setTextColor(0xFF888888.toInt())
        })
        mkBtn("授予所有文件访问权限") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (android.os.Environment.isExternalStorageManager()) {
                    toast("已经授予了")
                } else {
                    runCatching {
                        startActivity(
                            Intent(
                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                android.net.Uri.parse("package:$packageName"),
                            ),
                        )
                    }
                }
            } else {
                toast("Android 11 以下请用文件夹授权")
            }
        }

        val prefsZoom = getSharedPreferences("chinai3", MODE_PRIVATE)
        box.addView(android.widget.CheckBox(this).apply {
            text = "允许 AI 放大图片（zoom_in）"
            textSize = 13f
            isChecked = prefsZoom.getBoolean("zoom_enabled", true)
            setOnCheckedChangeListener { _, on ->
                prefsZoom.edit().putBoolean("zoom_enabled", on).apply()
            }
        })

        section("3.5 · 拨号与通讯录")
        box.addView(TextView(this).apply {
            text = "直接拨号需要电话权限（只用拨号盘则不需要）。通讯录用于按姓名找号码。"
            textSize = 12f
            setTextColor(0xFF888888.toInt())
        })
        mkBtn("授予电话 / 通讯录") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                requestPermissions(
                    arrayOf(
                        android.Manifest.permission.CALL_PHONE,
                        android.Manifest.permission.READ_CONTACTS,
                    ),
                    9002,
                )
            }
        }

        section("3.6 · AI 电话（系统电话 / 微信通话）")
        box.addView(TextView(this).apply {
            text = "接听、挂断：有权限走系统接听；微信这类应用内通话用无障碍点它自己的按钮。\n" +
                "AI 只负责接通和挂断——**通话内容由你自己负责**，它不会说话，也不会录音。"
            textSize = 12f
            setTextColor(0xFF888888.toInt())
        })
        mkBtn("授予电话 / 接听权限") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                requestPermissions(
                    arrayOf(
                        android.Manifest.permission.READ_PHONE_STATE,
                        android.Manifest.permission.ANSWER_PHONE_CALLS,
                    ),
                    9003,
                )
            }
        }
        box.addView(TextView(this).apply {
            text = app.calls.summary()
            textSize = 12f
            setTextColor(0xFF666666.toInt())
        })
        box.addView(android.widget.CheckBox(this).apply {
            text = "自动接听来电（响铃约 2.6 秒后接听，并说下面的开场白）"
            textSize = 13f
            isChecked = app.calls.autoAnswer
            setOnCheckedChangeListener { _, on ->
                app.calls.autoAnswer = on
                toast(if (on) "已开启自动接听" else "已关闭自动接听")
            }
        })
        box.addView(android.widget.CheckBox(this).apply {
            text = "自动接听来电（响铃约 2.6 秒后接听，不代你说话）"
            textSize = 13f
            isChecked = app.calls.autoAnswer
            setOnCheckedChangeListener { _, on ->
                app.calls.autoAnswer = on
                toast(if (on) "已开启自动接听" else "已关闭自动接听")
            }
        })

        section("3.7 · 锁屏解锁（可选）")
        box.addView(TextView(this).apply {
            text = "填一次锁屏 PIN / 密码，定时任务在锁屏时能自己解开，AI 也能在你不在时操作界面。\n" +
                "密码用 Android Keystore 加密后存在本机——**AI 模型拿不到它**：工具不带参数，" +
                "返回结果也不回显，不会出现在任何请求或对话里。\n" +
                "不支持图案锁。当前状态：" +
                (if (com.chinai3.android.device.SecureStore.hasPin(this@MainActivity)) "已保存" else "未保存")
            textSize = 12f
            setTextColor(0xFF888888.toInt())
        })
        val pinField = android.widget.EditText(this).apply {
            hint = "锁屏密码 / PIN"
            textSize = 13f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(pinField)
        mkBtn("保存密码") {
            val v = pinField.text.toString().trim()
            if (v.isBlank()) {
                toast("请先输入密码")
            } else if (com.chinai3.android.device.SecureStore.putPin(this, v)) {
                pinField.setText("")
                toast("已加密保存")
                refreshPanel()
            } else {
                toast("保存失败（设备可能不支持 Keystore）")
            }
        }
        mkBtn("清除密码") {
            com.chinai3.android.device.SecureStore.clearPin(this)
            toast("已清除")
            refreshPanel()
        }

        section("3.8 · 悬浮小窗（快捷设置磁贴）")
        box.addView(TextView(this).apply {
            text = "把「Aaim」加到下拉快捷设置后，点一下就弹出一个悬浮小输入框，" +
                "能看当前在做什么、直接发消息；点右上角 ⤢ 放大成完整界面。\n" +
                "首次使用需要授予「显示在其他应用上层」。"
            textSize = 12f
            setTextColor(0xFF888888.toInt())
        })
        box.addView(android.widget.CheckBox(this).apply {
            text = "显示悬浮条（快捷设置磁贴也能开关）"
            textSize = 13f
            isChecked = com.chinai3.android.device.OverlayPrefs.enabled(this@MainActivity)
            setOnCheckedChangeListener { _, on ->
                com.chinai3.android.device.OverlayPrefs.setEnabled(this@MainActivity, on)
                if (on) {
                    if (!android.provider.Settings.canDrawOverlays(this@MainActivity)) {
                        toast("先授予悬浮窗权限")
                        return@setOnCheckedChangeListener
                    }
                    val i = Intent(this@MainActivity, com.chinai3.android.device.OverlayService::class.java)
                        .setAction(com.chinai3.android.device.OverlayService.ACTION_PANEL)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i)
                    else startService(i)
                } else {
                    val i = Intent(this@MainActivity, com.chinai3.android.device.OverlayService::class.java)
                        .setAction(com.chinai3.android.device.OverlayService.ACTION_CLOSE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i)
                    else startService(i)
                }
            }
        })

        section("3.9 · 局域网（手机 ⇄ 电脑）")
        box.addView(TextView(this).apply {
            text = "同一 Wi-Fi 下可以和电脑版 Chinai3 互发消息。先设一个本机密码（别人发给你时要用），" +
                "再扫描设备；发送时需要输入**对方**的密码，输入一次就会记住。"
            textSize = 12f
            setTextColor(0xFF888888.toInt())
        })
        val lanPw = android.widget.EditText(this).apply {
            hint = "本机局域网密码（别人发给你要用它）"
            textSize = 13f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(getSharedPreferences("chinai3", MODE_PRIVATE).getString("lan_password", ""))
        }
        box.addView(lanPw)
        mkBtn("保存本机密码") {
            getSharedPreferences("chinai3", MODE_PRIVATE).edit()
                .putString("lan_password", lanPw.text.toString().trim()).apply()
            toast("已保存（留空 = 拒绝别人的消息）")
        }
        mkBtn("扫描局域网设备") {
            toast("扫描中…")
            Thread {
                val peers = com.chinai3.android.device.LanDiscovery.scan()
                runOnUiThread {
                    if (peers.isEmpty()) {
                        toast("没发现设备（确认同一 Wi-Fi、电脑版已打开）")
                        return@runOnUiThread
                    }
                    val labels = peers.map {
                        "${it.name}  ·  ${it.platform}  ·  ${it.host}"
                    }.toTypedArray()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("选择设备")
                        .setItems(labels) { _, i -> askSendLan(peers[i]) }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }.apply { isDaemon = true }.start()
        }

        section("4 · 后台运行")
        val prefs = getSharedPreferences("chinai3", MODE_PRIVATE)
        val autoReturn = android.widget.CheckBox(this).apply {
            text = "AI 在后台完成/中止任务后，自动切回 Aaim"
            textSize = 13f
            isChecked = prefs.getBoolean("auto_return", true)
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean("auto_return", on).apply()
            }
        }
        box.addView(autoReturn)
        box.addView(TextView(this).apply {
            text = "任务运行期间会在通知栏显示当前步骤，点通知也能随时回到 Aaim。"
            textSize = 12f
            setTextColor(0xFF888888.toInt())
            setPadding(0, dp(4), 0, 0)
        })

        // Scheduled tasks fire from an AlarmManager alarm, so they work with the
        // app closed — provided the OS will honour an exact alarm.
        box.addView(TextView(this).apply {
            text = if (ScheduleAlarmScheduler.canScheduleExact(this@MainActivity)) {
                "定时日程：可以精确到分钟触发（App 关闭也会执行）✅"
            } else {
                "定时日程：系统未允许「精确闹钟」，触发时间可能有几分钟到几十分钟的偏差。"
            }
            textSize = 12f
            setTextColor(
                if (ScheduleAlarmScheduler.canScheduleExact(this@MainActivity)) 0xFF16A34A.toInt()
                else 0xFFD97706.toInt()
            )
            setPadding(0, dp(6), 0, 0)
        })
        if (!ScheduleAlarmScheduler.canScheduleExact(this)) {
            mkBtn("允许精确闹钟") {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching {
                        startActivity(
                            Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                                .setData(android.net.Uri.parse("package:$packageName"))
                        )
                    }
                }
            }
        }

        section("5 · 模型 API（自行填写，未内置任何厂商）")
        box.addView(TextView(this).apply {
            text = "OpenAI 兼容接口。填好后点「保存」，再到聊天页的「更多 → 模型」里可自动检测可用模型。"
            textSize = 12f
            setTextColor(0xFF888888.toInt())
            setPadding(0, 0, 0, dp(6))
        })
        val baseInput = EditText(this).apply {
            setText(app.agent.baseUrl)
            hint = "接口地址，例如 https://api.example.com/v1"
            textSize = 13f
        }
        val keyInput = EditText(this).apply {
            hint = "API Key"
            textSize = 13f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(app.agent.apiKey)
        }
        val modelInput = EditText(this).apply {
            setText(app.agent.modelName)
            hint = "模型名，例如 gpt-4o-mini"
            textSize = 13f
        }
        val tokensInput = EditText(this).apply {
            setText(app.agent.maxTokens.toString())
            hint = "最大输出 token（默认 ${AgentRuntime.DEFAULT_MAX_TOKENS}）"
            textSize = 13f
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        box.addView(baseInput)
        box.addView(keyInput)
        box.addView(modelInput)
        box.addView(tokensInput)
        mkBtn("保存") {
            app.agent.baseUrl = baseInput.text.toString()
            app.agent.apiKey = keyInput.text.toString()
            app.agent.modelName = modelInput.text.toString()
            tokensInput.text.toString().toIntOrNull()?.let { app.agent.maxTokens = it }
            toast(
                app.agent.configProblem()?.let { "已保存，但$it" } ?: "已保存"
            )
        }
        // Surface what is missing rather than letting the first chat attempt fail.
        app.agent.configProblem()?.let {
            box.addView(TextView(this).apply {
                text = "⚠ 配置未完成：$it"
                textSize = 12f
                setTextColor(0xFFD97706.toInt())
                setPadding(0, dp(4), 0, 0)
            })
        }

        section("6 · 诊断")
        box.addView(TextView(this).apply {
            text = diagnosticText()
            textSize = 12f
            setTextColor(0xFFBBBBBB.toInt())
        })
        mkBtn("刷新") { refreshPanel() }

        // setCanceledOnTouchOutside(false): this panel holds the API settings, and
        // tapping the dimmed area while editing a field used to dismiss it and throw
        // the input away. It now closes only via 关闭 (Back still works).
        AlertDialog.Builder(this)
            .setTitle("权限与设备")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .show()
            .apply { setCanceledOnTouchOutside(false) }
    }

    private fun askSendLan(peer: com.chinai3.android.device.LanDiscovery.Peer) {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        val pw = android.widget.EditText(this).apply {
            hint = "对方的局域网密码"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val msg = android.widget.EditText(this).apply { hint = "要发送的消息" }
        box.addView(pw)
        box.addView(msg)

        AlertDialog.Builder(this)
            .setTitle("发送给 ${peer.name}")
            .setView(box)
            .setPositiveButton("发送") { _, _ ->
                val p = pw.text.toString().trim()
                val t = msg.text.toString().trim()
                if (p.isBlank() || t.isBlank()) {
                    toast("密码和消息都要填")
                    return@setPositiveButton
                }
                Thread {
                    val err = com.chinai3.android.device.LanDiscovery.send(
                        peer.host, peer.port, p, t,
                        com.chinai3.android.device.LanDiscovery.selfName(this),
                    )
                    runOnUiThread {
                        if (err == null) {
                            com.chinai3.android.device.LanDiscovery.pair(this, peer.host, p)
                            toast("已发送")
                        } else {
                            toast("发送失败：$err")
                        }
                    }
                }.apply { isDaemon = true }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshPanel() {
        // Cheap: only used to keep the panel text honest on return.
        runCatching { recreate() }
    }


    private fun saveHtmlToDownloads(rawName: String, html: String): String {
        val safe = rawName.replace(Regex("""[^\p{L}\p{N}._-]+"""), "_").ifBlank { "visualization.html" }
        val name = if (safe.endsWith(".html", true)) safe else "$safe.html"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/html")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Aaim")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore 插入失败")
            resolver.openOutputStream(uri)?.use { it.write(html.toByteArray(Charsets.UTF_8)) }
                ?: throw IllegalStateException("无法写入下载目录")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "已保存到 下载/Aaim/$name"
        }
        // Android 9 及以下：应用专属下载目录，不需要存储权限
        val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        val sub = File(dir, "Aaim").apply { mkdirs() }
        val f = File(sub, name)
        f.writeText(html, Charsets.UTF_8)
        return "已保存到 ${f.absolutePath}"
    }

    private fun diagnosticText(): String = buildString {
        append("SDK: ").append(Build.VERSION.RELEASE).append(" (API ")
            .append(Build.VERSION.SDK_INT).append(")\n")
        append("录屏: ").append(if (app.capture.isProjecting) "已开启" else "未开启")
        append(" / ").append(app.capture.lastError ?: "-").append('\n')
        append("手势: ").append(if (AgentAccessibilityService.isEnabled) "已开启" else "未开启").append('\n')
        append("文件夹: ").append(
            app.storage.listRoots().joinToString("、") { it.name }.ifBlank { "未授权" }
        ).append('\n')
        append("模型: ").append(app.agent.modelName.ifBlank { "（未配置）" })
            .append(" @ ").append(app.agent.baseUrl.ifBlank { "（未配置）" }).append('\n')
        append("配置: ").append(app.agent.configProblem() ?: "完整").append('\n')
        // 发图方向诊断：竖拍变横图时，这一行能直接说明 EXIF 读到了什么
        append("发图: ").append(com.chinai3.android.agent.ImagePrep.lastReport).append('\n')
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    /** Minimal bridge the Web UI can call for the Android-only affordances. */
    inner class AndroidBridge {
        @android.webkit.JavascriptInterface
        fun openSetup() = runOnUiThread { showSetupPanel() }

        /**
         * 页面告诉原生「现在有没有东西能被返回键关掉」。
         *
         * 只在状态变化时由 JS 推一次（见 initBackHandler 的 sync），所以这里
         * 直接赋值就够，不需要做去抖。
         */
        @android.webkit.JavascriptInterface
        fun setBackConsumed(consumed: Boolean) {
            backConsumed = consumed
        }

        @android.webkit.JavascriptInterface
        fun isAndroid() = true


        /** 复制任意文本（HTML 源码），WebView 的 navigator.clipboard 不一定可用。 */
        @android.webkit.JavascriptInterface
        fun copyToClipboard(text: String): Boolean = runCatching {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Aaim", text))
            }
            true
        }.getOrDefault(false)

        /** 把可视化 HTML 存到系统“下载/Aaim/”。Android 10+ 走 MediaStore，无需权限。 */
        @android.webkit.JavascriptInterface
        fun saveHtml(name: String, html: String): String = runCatching {
            saveHtmlToDownloads(name, html)
        }.getOrElse { "保存失败：${it.message}" }

        /** 点击 Agent 产物：用系统默认应用打开（FileProvider 授权读）。 */
        @android.webkit.JavascriptInterface
        fun openFile(path: String): Boolean = runCatching {
            val f = File(path)
            if (!f.exists()) return false
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this@MainActivity, "$packageName.fileprovider", f
            )
            val ext = f.extension.lowercase()
            val mime = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(ext) ?: "*/*"
            runOnUiThread {
                val i = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(i, "打开 ${f.name}"))
            }
            true
        }.getOrDefault(false)

        /** 顶栏的小图标：显示/隐藏悬浮条。 */
        @android.webkit.JavascriptInterface
        fun togglePill() = runOnUiThread {
            val action = if (com.chinai3.android.device.FloatingOverlay.shown) {
                com.chinai3.android.device.OverlayService.ACTION_CLOSE
            } else {
                com.chinai3.android.device.OverlayService.ACTION_PANEL
            }
            if (!com.chinai3.android.device.FloatingOverlay.shown &&
                !android.provider.Settings.canDrawOverlays(this@MainActivity)
            ) {
                toast("先授予悬浮窗权限")
                return@runOnUiThread
            }
            runCatching {
                val i = Intent(this@MainActivity, com.chinai3.android.device.OverlayService::class.java)
                    .setAction(action)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i)
                else startService(i)
            }
        }

        /**
         * 拍照 — the attach menu's first entry.
         *
         * The camera app is handed a content:// URI to write into, so the photo
         * lands straight in the uploads dir the rest of the attachment pipeline
         * already uses, and /api/chat then sends it as a real image part.
         */
        @android.webkit.JavascriptInterface
        fun pickCamera() = runOnUiThread {
            if (cameraBusy) return@runOnUiThread
            try {
                val dir = java.io.File(filesDir, "uploads").apply { mkdirs() }
                val file = java.io.File(
                    dir,
                    "photo_${System.currentTimeMillis()}.jpg",
                )
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    this@MainActivity,
                    "$packageName.fileprovider",
                    file,
                )
                pendingPhoto = file
                cameraBusy = true
                cameraLauncher.launch(uri)
            } catch (t: Throwable) {
                Log.w(TAG, "camera launch failed", t)
                cameraBusy = false
                pendingPhoto = null
                toast("无法启动相机：${t.message}")
            }
        }
    }
}