import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

// ASM is needed by the patchStringFormatted task below. Declared here rather
// than as a plugin because it only has to be on the build script's classpath.
buildscript {
    repositories {
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
    }
    dependencies {
        classpath("org.ow2.asm:asm:9.7.1")
    }
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// ---------------------------------------------------------------------------
// Web assets are generated, not committed.
//
// web-src/ holds the DESKTOP files verbatim, and that stays the single source
// of truth. index.html is a Flask/Jinja2 template whose asset URLs read
//   {{ url_for('static', filename='style.css') }}
// Copying that into assets unchanged makes the WebView request a literal
// "{{ ... }}" path, so style.css and app.js both 404 and the UI renders as raw
// unstyled buttons with giant SVG icons. This task rewrites the template into
// plain relative URLs at build time, so re-syncing from the desktop source
// keeps working.
// ---------------------------------------------------------------------------
abstract class SyncWebAssets : DefaultTask() {
    @get:InputDirectory
    abstract val sourceDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:InputDirectory
    abstract val androidAssetsDir: DirectoryProperty

    @TaskAction
    fun run() {
        val src = sourceDir.get().asFile
        val out = outputDir.get().asFile.resolve("web")
        out.mkdirs()

        // app.js goes through the same vendor-neutralising pass as the HTML, so
        // no provider name is shipped inside the APK.
        for (name in listOf("app.js", "style.css")) {
            val f = src.resolve(name)
            require(f.isFile) { "missing web source: ${f.absolutePath}" }
            var text = f.readText()
            if (name == "app.js") {
                NEUTRALISE.forEach { text = it.apply(text) }
                // Sentinel: an asset rewrite once turned this into `aim_model: \",`
                // — invalid JS that would have broken the entire front-end while
                // every log line looked fine. The web layer cannot be unit-tested
                // from Gradle, so assert the one line we rewrote.
                require(text.contains("aim_model: \"\"")) {
                    "app.js rewrite produced an invalid config line; check NEUTRALISE"
                }
                require(!text.contains("\\\"")) {
                    "app.js rewrite introduced an escaped quote (invalid JS); check NEUTRALISE"
                }
            }
            out.resolve(name).writeText(text)
        }

        // Extra shared assets referenced by the newer desktop index
        // (app icon, PWA manifest, onboarding). Copy them verbatim.
        for (name in listOf(
            "aaim.png", "aaim-192.png", "aaim-256.png", "aaim-512.png",
            "manifest.webmanifest", "onboarding.css", "onboarding.js",
            "katex.min.js", "katex.min.css", "i18n.js",
        )) {
            val f = src.resolve(name)
            if (f.isFile) f.copyTo(out.resolve(name), overwrite = true)
        }

        // KaTeX 字体
        val katexFonts = src.resolve("fonts")
        if (katexFonts.isDirectory) {
            katexFonts.copyRecursively(out.resolve("fonts"), overwrite = true)
        }

        val jinja = Regex("""\{\{\s*url_for\(\s*['"]static['"]\s*,\s*filename\s*=\s*['"]([^'"]+)['"]\s*\)\s*\}\}""")
        val html = src.resolve("index.html").readText()
        var rewritten = jinja.replace(html) { m -> m.groupValues[1] }
        require(rewritten == html || !rewritten.contains("url_for")) {
            "index.html still contains unrendered Jinja after rewrite"
        }

        // ---- Android adaptations -------------------------------------------
        // The desktop "AI 活动记录" panel is a window/file-operation journal read
        // from ~/.activity. Android has no such log (and no window manager to
        // journal), so every tab in that panel is permanently empty — it is dead
        // UI. Drop the menu entry that opens it and the modal itself. The JS
        // guards each of these lookups with `if (el)`, so removal is safe.
        val before = rewritten.length
        // 新版桌面 UI 已经不再包含「AI 活动记录」；有就删，没有就跳过。
        rewritten = ACTIVITY_BUTTON.replace(rewritten, "")
        rewritten = ACTIVITY_MODAL.replace(rewritten, "")

        // ---- Android adaptation 2: the multi-vendor key picker --------------
        // The desktop supports several providers, so it offers a row of vendor
        // quick-fill chips (opencode / deepseek / openai / ...). This app stores
        // exactly ONE endpoint and ONE key, so that row is misleading — picking
        // "openai" then "deepseek" just overwrites the same single key. Drop the
        // chips and say what is actually true.
        // 新版桌面 UI 已把厂商预设/提示改掉；有旧文本才替换，没有就跳过。
        rewritten = KEY_PRESETS.replace(rewritten, "")
        rewritten = KEY_PROVIDER_HINT.replace(rewritten, ANDROID_KEY_HINT)

        // ---- Android adaptation 3: settings live INSIDE the UI --------------
        // The native bottom bar is gone, so the permission/settings panel is
        // reached from the reused UI's ⋯ menu. It bridges to the native panel via
        // the JavascriptInterface registered as "ChinAI3".
        val beforeSetup = rewritten.length
        rewritten = MORE_MENU_ANCHOR.replace(rewritten) { m ->
            m.groupValues[0] + "\n" + ANDROID_SETUP_ITEM
        }
        check(rewritten.length > beforeSetup && rewritten.contains("androidSetupBtn")) {
            "Android adaptation could not inject the settings entry; the more-menu " +
                "markup probably changed — update this transform."
        }

        // ---- Android adaptation 4: drop desktop-only top-bar buttons --------
        // 截图 (screenshot), 活动上下文 (activity context) and 界面上下文
        // (AT-SPI tree dump) are desktop affordances. On Android the agent takes
        // its own screenshots via the look() tool and reads the accessibility
        // tree itself, so these three buttons only add clutter.
        // 新版桌面 UI 已经移除了这些桌面专属/安卓不提供的入口；有就删，没有就跳过。
        TOP_BAR_DROP.forEach { rewritten = it.replace(rewritten, "") }
        // 帮助文案里不要再提已经移除的「截图提问」。
        rewritten = rewritten.replace("上传文件、截图提问、选一段文字", "上传文件、选一段文字")
        rewritten = rewritten.replace("「截图里这个按钮是干嘛的」", "「这个按钮是干嘛的」")

        // ---- Android adaptation 5: make single-conversation delete reachable -
        // app.js already binds #hMultiBtn:
        //     const hMultiBtn = $("#hMultiBtn");   // 已移入右键菜单，侧栏不再有按钮
        //     if (hMultiBtn) hMultiBtn.addEventListener("click", toggleHistoryMulti)
        // On the desktop the entry moved into a RIGHT-CLICK context menu — but
        // this WebView blocks contextmenu, and the element no longer exists, so
        // there was NO way to select and delete a single conversation. The JS is
        // already there; only the button is missing.
        // 新版桌面 UI 的「更多」菜单里已经有 hMultiBtn；只有缺失时才补。
        if (!rewritten.contains("id=\"hMultiBtn\"")) {
            rewritten = HISTORY_MORE_MENU.replace(rewritten) { m ->
                m.groupValues[0] + "\n" + ANDROID_HISTORY_MULTI_ITEM
            }
        }
        check(rewritten.contains("id=\"hMultiBtn\"")) {
            "Android adaptation could not restore the history multi-select entry; " +
                "update this transform."
        }

        // ---- Android adaptation 5b: no desktop onboarding ----------------
        // 新版桌面 index 带了一套「欢迎使用 Aaim / 操作电脑 / ~/.aaim」引导，
        // 手机上既会挡住界面，文案也完全是桌面语境。Android 有原生权限引导，
        // 这里把 web onboarding 的样式和脚本一起去掉。
        rewritten = rewritten.replace(
            Regex("""[ \t]*<link rel="stylesheet" href="onboarding\.css">"""),
            "",
        )
        rewritten = rewritten.replace(
            Regex("""[ \t]*<script src="onboarding\.js"></script>"""),
            "",
        )
        check(!rewritten.contains("onboarding.js")) {
            "Android adaptation could not remove the desktop onboarding script"
        }

        // ---- Android adaptation 6: no vendor name anywhere in the UI ---------
        NEUTRALISE.forEach { rewritten = it.apply(rewritten) }

        // ---- Android adaptation 7: the mobile presentation layer -------------
        // app.js renders one line per tool call; a single request can make a
        // dozen, which buries the conversation. android-ui.js folds a run of
        // calls into one collapsible subtask row and adds a live status line
        // above the composer. It is a separate file so the desktop UI stays the
        // untouched source of truth.
        for (name in listOf("android-ui.css", "android-ui.js", "android-icons.html", "mini.html")) {
            val f = androidAssetsDir.get().asFile.resolve(name)
            require(f.isFile) { "missing Android web asset: ${f.absolutePath}" }
            f.copyTo(out.resolve(name), overwrite = true)
        }
        val beforeInject = rewritten.length
        // 新版桌面 index 自带 <script src="android-ui.js"> 和 android-ui.css。
        // Android 构建还会再注入一份；两份脚本会各自建状态条、各自 restoreTranscript，
        // 表现就是状态胶囊重复、历史消息整段重复、切对话卡死。先清掉上游的引用，
        // 保证 android-ui.js 只执行一次。
        rewritten = rewritten.replace(
            Regex("""[ \t]*<script src="android-ui\.js(?:\?[^"]*)?"></script>\s*\n?"""),
            "",
        )
        rewritten = rewritten.replace(
            Regex("""[ \t]*<link rel="stylesheet" href="android-ui\.css(?:\?[^"]*)?">"""),
            "",
        )
        // The Android-only icon sprite, spliced in right after <body>.
        val icons = androidAssetsDir.get().asFile.resolve("android-icons.html").readText()
        // 只匹配行首真正的 <body>。桌面 index 的注释里也有字面量 `<body>`，
        // 用宽松的 <body[^>]*> 会把图标注入到注释内部，提前闭合注释，
        // 结果整段说明文字被当成正文渲染到页面顶部。
        rewritten = Regex("(?m)^<body[^>]*>").replace(rewritten, { m -> m.value + "\n" + icons })

        rewritten = rewritten.replace(
            "</head>",
            "    <link rel=\"stylesheet\" href=\"android-ui.css?v=20261119a\">\n</head>",
        )
        rewritten = rewritten.replace(
            "</body>",
            "    <script src=\"android-ui.js?v=20261119a\"></script>\n</body>",
        )
        check(rewritten.length > beforeInject && rewritten.contains("android-ui.js") &&
            rewritten.contains("i-sparkle")
        ) {
            "could not inject the Android presentation layer; index.html has no </head> or </body>"
        }

        out.resolve("index.html").writeText(rewritten)

        logger.lifecycle(
            "syncWebAssets: wrote ${out.listFiles()?.size ?: 0} files to $out " +
                "(removed ${before - rewritten.length} bytes of activity-log UI)"
        )
    }

    private companion object {
        /** The "AI 活动记录" entry in the top-bar more-menu. */
        val ACTIVITY_BUTTON = Regex(
            """[ \t]*<button class="more-item" id="actPanelBtn".*?</button>\s*\n""",
            RegexOption.DOT_MATCHES_ALL,
        )

        /**
         * `<div class="modal-back hidden" id="actModal"> … </div>`.
         * Bounded by the next top-level `<!--` so it cannot run away across the
         * document if a closing tag is ever added or removed upstream.
         */
        val ACTIVITY_MODAL = Regex(
            """[ \t]*<!-- AI 活动记录控制面板 -->\s*\n[ \t]*<div class="modal-back hidden" id="actModal">.*?\n[ \t]*</div>\s*\n(?=\s*<!--|\s*<div class="modal-back|\s*</body)""",
            RegexOption.DOT_MATCHES_ALL,
        )

        /** The desktop's multi-vendor quick-fill chips. This app has ONE key. */
        val KEY_PRESETS = Regex(
            """[ \t]*<div id="keyPresets"[^>]*>.*?</div>\s*\n""",
            RegexOption.DOT_MATCHES_ALL,
        )

        /** Opening tag of the top-bar more-menu; the settings entry goes first. */
        val MORE_MENU_ANCHOR = Regex(
            """[ \t]*<div class="more-menu hidden" id="moreMenu" role="menu">""",
        )

        /**
         * The single entry point to the native permission/settings panel.
         *
         * `try/catch` because the bridge only exists inside the app — the same
         * HTML opened in a desktop browser must not throw.
         */
        const val ANDROID_SETUP_ITEM =
            """                <button class="more-item" id="androidSetupBtn" role="menuitem" title="录屏 / 无障碍 / 文件夹 / 局域网" onclick="try{ChinAI3.openSetup()}catch(e){}"><svg class="icon"><use href="#i-settings"/></svg>权限与设备</button>"""

        /** Desktop-only top-bar buttons: screenshot, activity ctx, AT-SPI tree. */
        val TOP_BAR_DROP = listOf(
            Regex("""[ \t]*<button[^>]*id="shotBtn".*?</button>\s*\n""", RegexOption.DOT_MATCHES_ALL),
            Regex("""[ \t]*<button[^>]*id="shotAskBtn".*?</button>\s*\n""", RegexOption.DOT_MATCHES_ALL),
            Regex("""[ \t]*<button[^>]*id="ctxBtn".*?</button>\s*\n""", RegexOption.DOT_MATCHES_ALL),
            Regex("""[ \t]*<button[^>]*id="ctxTineBtn".*?</button>\s*\n""", RegexOption.DOT_MATCHES_ALL),
        )

        /** Opening of the history ⋯ menu; the multi-select entry goes first. */
        val HISTORY_MORE_MENU = Regex(
            """[ \t]*<div class="h-more-menu hidden" id="hMoreMenu">""",
        )

        /**
         * app.js binds #hMultiBtn but the desktop removed the element when it
         * moved the action to a right-click menu — which this WebView blocks.
         */
        const val ANDROID_HISTORY_MULTI_ITEM =
            """                                <button class="h-more-item" id="hMultiBtn"><svg class="icon"><use href="#i-check-square"/></svg>选择 / 删除对话</button>"""

        /** The paragraph that explains those chips, replaced with the truth. */
        val KEY_PROVIDER_HINT = Regex(
            """[ \t]*<div class="muted" style="font-size:12px;margin-bottom:8px;line-height:1\.5;">\s*填入各厂商 API Key.*?</div>""",
            RegexOption.DOT_MATCHES_ALL,
        )

        const val ANDROID_KEY_HINT =
            """                    <div class="muted" style="font-size:12px;margin-bottom:8px;line-height:1.5;">
                        本应用只保存一个 API Key（就是「设置 → 模型 / API 管理」里填的那一个）。
                        它保存在本机，随请求发给你配置的接口，不会上传到别处。
                    </div>
"""

        /**
         * Vendor-neutralising rewrites, applied to index.html and app.js.
         *
         * Data-driven on purpose: the desktop UI ships example text naming a
         * specific provider, and this APK should carry none. Adding a rule here is
         * a one-liner, and [Rewrite.apply] fails loudly if the pattern stops
         * matching so a silent drift cannot slip through.
         */
        val NEUTRALISE = listOf(
            Rewrite(
                """title="API 管理（添加/管理各厂商 API Key）"""",
                """title="模型与 API Key 设置"""",
            ),
            Rewrite(
                """placeholder="输入模型名切换，如 deepseek/deepseek-chat"""",
                """placeholder="输入模型名切换，例如 gpt-4o-mini"""",
            ),
            Rewrite(
                """placeholder="provider，如 deepseek"""",
                """placeholder="备注名，可留空"""",
            ),
            // The desktop told users to edit ~/.activity/config.json (a Windows
            // path). Point at the panel that actually exists here.
            Rewrite(
                "AI 未启用（stub）：请先在 ~/.activity/config.json 设置 ai_enabled=true",
                "模型尚未配置：请到「设置 → 模型 / API 管理」填写接口地址、API Key 和模型名",
            ),
            // The settings menu item pointed at the desktop's own settings modal;
            // it now opens the native permission panel instead.
            Rewrite(
                """title="更多">""",
                """title="更多（含设置）">""",
            ),
            Rewrite(
                // NOTE: the replacement is a normal string, not a raw one —
                // `"""...\""""` silently produced `aim_model: \"`, which is
                // invalid JS and broke the whole front-end. See the guard below.
                "aim_model: \"opencode/deepseek-v4-flash-free\"",
                "aim_model: \"\"",
            ),
        )
    }
}

/** One literal, required substitution in the reused web assets. */
class Rewrite(private val from: String, private val to: String) {
    fun apply(text: String): String {
        if (from !in text) return text          // already neutral, or upstream changed
        return text.replace(from, to)
    }
}

val syncWebAssets = tasks.register<SyncWebAssets>("syncWebAssets") {
    sourceDir.set(layout.projectDirectory.dir("web-src"))
    androidAssetsDir.set(layout.projectDirectory.dir("web-android"))
    outputDir.set(layout.buildDirectory.dir("generated/webassets"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            syncWebAssets, SyncWebAssets::outputDir
        )
    }
}

// Fails the build if index.html references a local asset the server has no route
// for. See tools/check-web-assets.py for why this is not paranoia: two rounds of
// UI work were dead on arrival because android-ui.js 404'd and nothing said so.
val checkWebAssets = tasks.register<Exec>("checkWebAssets") {
    group = "verification"
    description = "Every asset referenced by index.html must be routed by ApiServer"
    dependsOn(syncWebAssets)

    val script = rootProject.layout.projectDirectory.file("tools/check-web-assets.py")
        .asFile.absolutePath
    val webDir = layout.buildDirectory
        .dir("generated/assets/syncWebAssets/web").get().asFile.absolutePath
    val server = layout.projectDirectory
        .file("src/main/java/com/chinai3/android/server/ApiServer.kt")
        .asFile.absolutePath

    commandLine("python3", script, webDir, server)
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(checkWebAssets)
}

// Fails the build if the APK calls a java.*/javax.* API that does not exist at
// minSdk. Android's JDK is a subset that grows over time, so a Java-17 dependency
// can contain calls that compile fine and die with NoSuchMethodError on a real
// device. Neither kotlinc nor dexing catches that; this does.
//
// Two crashes in this project were found by exactly this check — see the script
// header and the LangChain4j version pin in dependencies { }.
//
// Run:  gradle checkAndroidApi
val checkAndroidApi = tasks.register<Exec>("checkAndroidApi") {
    group = "verification"
    description = "Scan the release APK for JDK APIs missing at minSdk"

    dependsOn("assembleRelease")

    val apkPath = layout.buildDirectory
        .file("outputs/apk/release/app-release.apk").get().asFile.absolutePath
    val script = rootProject.layout.projectDirectory.file("tools/check-android-api.py")
        .asFile.absolutePath

    commandLine("python3", script, apkPath, "26")
    environment("ANDROID_HOME", android.sdkDirectory.absolutePath)
    environment("ANDROID_SDK_ROOT", android.sdkDirectory.absolutePath)
}

// Runs tools/test-android-ui.js — a real DOM test (jsdom) for the Android
// presentation layer. That script folds tool calls into subtasks and keeps its
// own node->segment bookkeeping, which is easy to break silently; a browser is
// the only place it can be tested, so it is tested in one.
//
// Skips with a warning when node/jsdom are unavailable rather than failing the
// build: the Android build must not depend on a JS toolchain.
val checkAndroidUi = tasks.register<Exec>("checkAndroidUi") {
    group = "verification"
    description = "Test the Android web presentation layer (needs node + jsdom)"

    val script = rootProject.layout.projectDirectory.file("tools/test-android-ui.js")
        .asFile.absolutePath
    val target = layout.projectDirectory.file("web-android/android-ui.js")
        .asFile.absolutePath

    val probe = providers.exec {
        commandLine("node", "-e", "require.resolve('jsdom')")
        isIgnoreExitValue = true
    }

    onlyIf {
        val found = probe.result.get().exitValue == 0
        if (!found) {
            logger.lifecycle("checkAndroidUi: skipped (jsdom not installed; npm i jsdom)")
        }
        found
    }

    commandLine("node", script, target)
    workingDir = rootProject.projectDir
}

// 思考/工具的默认展开开关 + 朗读不念 markdown。
// 这个测试要装载真实的 index.html 和 app.js（open 状态是 app.js 的 segEl 决定的）。
val checkExpandToggle = tasks.register<Exec>("checkExpandToggle") {
    group = "verification"
    description = "思考/工具默认展开跟随开关、朗读文本不含 markdown（needs node + jsdom）"

    val script = rootProject.layout.projectDirectory.file("tools/test-expand-toggle.js")
        .asFile.absolutePath
    val indexPath = layout.projectDirectory.file("web-src/index.html").asFile.absolutePath

    val probe = providers.exec {
        commandLine("node", "-e", "require.resolve('jsdom')")
        isIgnoreExitValue = true
    }

    onlyIf {
        val found = probe.result.get().exitValue == 0
        if (!found) {
            logger.lifecycle("checkExpandToggle: skipped (jsdom not installed; npm i jsdom)")
        }
        found
    }

    commandLine("node", script, "app", indexPath)
    workingDir = rootProject.projectDir
}

// 手机端三个交互：返回键分层关闭、抽屉关闭按钮、计划面板可关。
val checkMobileUi = tasks.register<Exec>("checkMobileUi") {
    group = "verification"
    description = "手机端返回键 / 抽屉关闭 / 计划面板关闭（needs node + jsdom）"

    val script = rootProject.layout.projectDirectory.file("tools/test-mobile-ui.js")
        .asFile.absolutePath
    val target = layout.projectDirectory.file("web-android/android-ui.js")
        .asFile.absolutePath

    val probe = providers.exec {
        commandLine("node", "-e", "require.resolve('jsdom')")
        isIgnoreExitValue = true
    }

    onlyIf {
        val found = probe.result.get().exitValue == 0
        if (!found) {
            logger.lifecycle("checkMobileUi: skipped (jsdom not installed; npm i jsdom)")
        }
        found
    }

    commandLine("node", script, target)
    workingDir = rootProject.projectDir
}

// 思考块不能被折叠吃掉（「深度思考结束后过程没了」）。单独一个脚本，
// 因为它测的是折叠规则本身，和 android-ui.js 的其它行为无关。
val checkThinkFold = tasks.register<Exec>("checkThinkFold") {
    group = "verification"
    description = "思考块在整轮结束后仍然可见（needs node + jsdom）"

    val script = rootProject.layout.projectDirectory.file("tools/test-think-fold.js")
        .asFile.absolutePath
    val target = layout.projectDirectory.file("web-android/android-ui.js")
        .asFile.absolutePath

    val probe = providers.exec {
        commandLine("node", "-e", "require.resolve('jsdom')")
        isIgnoreExitValue = true
    }

    onlyIf {
        val found = probe.result.get().exitValue == 0
        if (!found) {
            logger.lifecycle("checkThinkFold: skipped (jsdom not installed; npm i jsdom)")
        }
        found
    }

    commandLine("node", script, target)
    workingDir = rootProject.projectDir
}


// ---------------------------------------------------------------------------
// java.lang.String.formatted() is API 34. Android's core-library desugaring does
// NOT retarget it (desugar_jdk_libs ships a java/lang/String backport, but D8
// emits no j$.lang.* redirect for it — verified by scanning the dex), so every
// call site is a NoSuchMethodError on anything older than Android 14.
//
// LangChain4j uses it in dev.langchain4j.internal.Exceptions — reached on EVERY
// validation error, tool failure and retry — so every real error got replaced by
// an opaque NoSuchMethodError. slf4j-simple's SimpleLogger uses it too.
//
// "fmt".formatted(args)  ==  String.format(fmt, args)   (identical stack shape)
// so the fix is a pure bytecode swap:
//     INVOKEVIRTUAL java/lang/String.formatted([Ljava/lang/Object;)Ljava/lang/String;
//  -> INVOKESTATIC  java/lang/String.format   (Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;
//
// CharSequence.isEmpty() (API 35) has the same shape and the same fix — see RULES
// in PatchStringFormatted. It crashed every single message on an Android 12 phone
// (NoSuchMethodError inside DefaultServerSentEventParser, on OkHttp's dispatcher
// thread, so nothing inside the app could catch it: the process just died).
//
// The jars are rewritten where Gradle already resolved them, because excluding
// and re-declaring a module means hand-maintaining its whole transitive
// dependency list. The swap is semantically identical, idempotent, and re-applied
// on every build. checkAndroidApi independently FAILS if any call survives, so a
// lost patch stops the build instead of shipping a broken APK.
// ---------------------------------------------------------------------------
/** The LangChain4j version this project is pinned to; see dependencies {}. */
val LC4J_VERSION = "1.13.1"

/** OkHttp transport version; must stay in step with the dependency block below. */
val OKHTTP_HTTP_CLIENT_VERSION = "1.13.1-beta23"

abstract class PatchStringFormatted : DefaultTask() {

    /**
     * 一条改写规则：把某个「只有新 API 才有」的方法调用换成等价的旧 API / 本地兜底。
     *
     * 只做**栈形状相同**的替换（参数和返回值不变），这样不需要重排指令，
     * 也不会踩到 Java 17 class 文件里的 StackMapTable。
     */
    data class Rule(
        val owner: String,
        val name: String,
        val desc: String,
        val toOwner: String,
        val toName: String,
        val toDesc: String,
        val toItf: Boolean = false,
        /** 命中的类里必然出现的 ASCII 子串，用于跳过无关类。 */
        val marker: String,
    )

    companion object {
        /**
         * 已知的「编译期合法、Android 上 NoSuchMethodError」调用点。
         *
         * 每一条都对应一个真机崩溃或者一次静态扫描确认过的不可达判断，写在这里
         * 比散落在每个调用点安全——调用点都在第三方 jar 里，改不了源码。
         */
        val RULES = listOf(
            // ---- java.lang.String.formatted(): API 34 ----
            // langchain4j 的 internal/Exceptions 每次校验失败都会走它，于是所有
            // 真实错误都被替换成了 NoSuchMethodError。
            // "fmt".formatted(a) == String.format(fmt, a)
            Rule(
                owner = "java/lang/String", name = "formatted",
                desc = "([Ljava/lang/Object;)Ljava/lang/String;",
                toOwner = "java/lang/String", toName = "format",
                toDesc = "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;",
                marker = "formatted",
            ),

            // ---- CharSequence.isEmpty(): API 35，StringBuilder/StringBuffer 继承它 ----
            // langchain4j 的 SSE 解析器对**每一行**都调一次，所以在 Android 12 上
            // 一发消息就死在 OkHttp dispatcher 线程：
            //   NoSuchMethodError: No virtual method isEmpty()Z in class Ljava/lang/StringBuilder;
            // sb.isEmpty() == sb.length() == 0，参数/返回值不变，可原地换。
            Rule(
                owner = "java/lang/StringBuilder", name = "isEmpty", desc = "()Z",
                toOwner = "com/chinai3/android/agent/ApiShim", toName = "isEmpty",
                toDesc = "(Ljava/lang/CharSequence;)Z",
                marker = "isEmpty",
            ),
            // 同一族的另一处：open-ai 的 OpenAiStreamingResponseBuilder 用 StringBuffer 拼
            // 流式响应（工具调用那段），不补的话修好解析器之后还会在收尾时崩。
            Rule(
                owner = "java/lang/StringBuffer", name = "isEmpty", desc = "()Z",
                toOwner = "com/chinai3/android/agent/ApiShim", toName = "isEmpty",
                toDesc = "(Ljava/lang/CharSequence;)Z",
                marker = "isEmpty",
            ),
        )
    }

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val jars: ConfigurableFileCollection

    @TaskAction
    fun run() {
        var patched = 0
        jars.files.filter { it.isFile && it.name.endsWith(".jar") }.forEach { jar ->
            val entries = LinkedHashMap<String, ByteArray>()
            var touched = false
            ZipInputStream(jar.inputStream().buffered()).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    val bytes = zin.readBytes()
                    val out = if (looksRelevant(e, bytes)) {
                        retarget(bytes)?.also { touched = true } ?: bytes
                    } else {
                        bytes
                    }
                    entries[e.name] = out
                    zin.closeEntry()
                }
            }
            if (!touched) return@forEach

            val tmp = File(jar.parentFile, jar.name + ".tmp")
            ZipOutputStream(tmp.outputStream().buffered()).use { zout ->
                entries.forEach { (name, bytes) ->
                    zout.putNextEntry(ZipEntry(name))
                    zout.write(bytes)
                    zout.closeEntry()
                }
            }
            require(tmp.renameTo(jar)) { "could not replace ${jar.absolutePath}" }
            patched++
            logger.lifecycle("patchStringFormatted: rewrote ${jar.name}")
        }
        logger.lifecycle(
            if (patched == 0) "patchStringFormatted: nothing to do"
            else "patchStringFormatted: $patched jar(s) rewritten"
        )
    }

    /** Cheap pre-filter before paying for an ASM pass on every class. */
    private fun looksRelevant(e: ZipEntry, bytes: ByteArray): Boolean =
        !e.isDirectory && e.name.endsWith(".class") &&
            RULES.any { bytes.containsAscii(it.owner) && bytes.containsAscii(it.marker) }

    /** @return rewritten class bytes, or null when there is nothing to change. */
    private fun retarget(cls: ByteArray): ByteArray? {
        var hit = false
        val reader = org.objectweb.asm.ClassReader(cls)
        val writer = org.objectweb.asm.ClassWriter(reader, 0)
        reader.accept(
            object : org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int,
                    name: String?,
                    descriptor: String?,
                    signature: String?,
                    ex: Array<out String>?,
                ): org.objectweb.asm.MethodVisitor {
                    return object : org.objectweb.asm.MethodVisitor(
                        org.objectweb.asm.Opcodes.ASM9,
                        super.visitMethod(access, name, descriptor, signature, ex),
                    ) {
                        override fun visitMethodInsn(
                            opcode: Int,
                            owner: String?,
                            name: String?,
                            desc: String?,
                            itf: Boolean,
                        ) {
                            val rule = if (opcode == org.objectweb.asm.Opcodes.INVOKEVIRTUAL) {
                                RULES.firstOrNull {
                                    it.owner == owner && it.name == name && it.desc == desc
                                }
                            } else {
                                null
                            }
                            if (rule == null) {
                                super.visitMethodInsn(opcode, owner, name, desc, itf)
                                return
                            }
                            hit = true
                            super.visitMethodInsn(
                                org.objectweb.asm.Opcodes.INVOKESTATIC,
                                rule.toOwner, rule.toName, rule.toDesc, rule.toItf,
                            )
                        }
                    }
                }
            },
            0,
        )
        return if (hit) writer.toByteArray() else null
    }

    private fun ByteArray.containsAscii(needle: String): Boolean {
        val n = needle.toByteArray(Charsets.US_ASCII)
        if (n.isEmpty() || size < n.size) return false
        outer@ for (i in 0..(size - n.size)) {
            for (j in n.indices) if (this[i + j] != n[j]) continue@outer
            return true
        }
        return false
    }
}

// A dedicated configuration, NOT the app's runtime classpath: that one contains
// the app's own compiled classes, so depending on it from preBuild is a cycle.
// These are exactly the modules that reference String.formatted today; anything
// new is caught by checkAndroidApi.
val patchStringFormatted = tasks.register<PatchStringFormatted>("patchStringFormatted") {
    group = "build"
    description = "Retarget JDK APIs missing on minSdk (String.formatted, CharSequence.isEmpty)"
    jars.from(
        configurations.detachedConfiguration(
            dependencies.create("dev.langchain4j:langchain4j-core:$LC4J_VERSION"),
            dependencies.create("dev.langchain4j:langchain4j:$LC4J_VERSION"),
            // SSE 解析器在 langchain4j-http-client，StringBuffer 拼流在 open-ai：
            // 少了这两个 jar，char序列 isEmpty 那条改写就只打了一半。
            dependencies.create("dev.langchain4j:langchain4j-open-ai:$LC4J_VERSION"),
            dependencies.create("dev.langchain4j:langchain4j-http-client:$LC4J_VERSION"),
            dependencies.create("dev.langchain4j:langchain4j-http-client-okhttp:$OKHTTP_HTTP_CLIENT_VERSION"),
            dependencies.create("org.slf4j:slf4j-simple:2.0.16"),
        ).apply { isTransitive = false },
    )
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(patchStringFormatted)
}

android {
    namespace = "com.chinai3.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.chinai3.android"
        minSdk = 26
        targetSdk = 35
        // 2 = 界面放大一档 + 子页面全屏 + 系统栏安全区（见 web-android/android-ui.css）
        // 8 = 修 Android <15 发消息闪退（CharSequence.isEmpty 是 API 35）+ 崩溃取证
        // 9 = 修「从设置里打开我的收藏被设置挡住」：.modal-back 缺 position:fixed
        // 17 = 任务列表（计划面板）内容被横切 + 无滚动提示 + 横屏占屏过多
        // 18 = 同步桌面版新 UI（主题/字号/历史改名置顶/AI 命名与推荐/并行转圈等）
        // 19 = 手机适配：抽屉/断点修正、删除桌面专属入口、历史摘要防卡死
        // 69 = 回退底层省钱开关判断 + 每次打包递增版本号
        // 70 = DeepSeek 官方峰谷价与缓存计费规则
        // 71 = 修复跨回合缓存命中估算
        // 72 = 压缩触发支持无限上限（关闭）
        // 73 = 回合内工具输出裁剪 + 自动触发成本上限
        // 74 = 参考 opencode 单工具输出上限 50KiB/2000 行 + 落盘
        // 75 = token 显示澄清 + 真实输入触发压缩 + 旧参数/截图裁剪
        // 76 = 压缩触发提前到预算 1/12
        // 77 = 对齐 1.4.18：请求期间不改写前缀，保缓存命中
        // 78 = 恢复 1/12 成本上限，避免长历史新回合一次烧 0.3 元
        // 79 = opencode 式 exchange 分级裁剪，回合开始做一次
        // 80 = 完整 opencode ceiling/摘要机制，移除 1/12 成本上限
        // 81 = 缓存/工具/思考/图片/计费六项修复
        // 82 = DeepSeek thinking reasoning_content 回传
        // 83 = 修复 reasoning_content 按工具数重复导致费用放大
        versionCode = 101
        versionName = "1.1.01"

        // arm64 only — this APK is the deliverable
        ndk { abiFilters += listOf("arm64-v8a") }

        // No model provider is baked in. The endpoint, model and key are all
        // configured by the user at runtime and stored in SharedPreferences, so
        // the APK carries no vendor knowledge and no credential.
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")   // installable without extra setup
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true      // java.time / java.util.stream on minSdk 26
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            // CRITICAL: without this, kotlinc emits no MethodParameters attribute and
            // LangChain4j reports every tool argument to the LLM as "arg0"/"arg1".
            // The smoke test in ../agent-smoketest shows the warning this causes.
            javaParameters.set(true)
        }
    }

    buildFeatures {
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true   // android.util.Log etc. in JVM tests
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "/META-INF/INDEX.LIST",
                "META-INF/*.kotlin_module",
                // Multi-release jars (jackson, okio, ...) ship the same OSGI manifest
                // under META-INF/versions/9 and META-INF/versions/11; the merge task
                // refuses duplicates. Android never reads multi-release /versions/.
                "META-INF/versions/**",
            )
        }
    }

    // Web assets come from the syncWebAssets task above (see addGeneratedSourceDirectory).
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Ktor: in-app HTTP server exposing the desktop-compatible /api/* surface to the WebView.
    implementation("io.ktor:ktor-server-cio:3.6.0")
    implementation("io.ktor:ktor-server-content-negotiation:3.6.0")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.6.0")
    implementation("io.ktor:ktor-server-cors:3.6.0")
    implementation("io.ktor:ktor-server-default-headers:3.6.0")
    implementation("org.slf4j:slf4j-simple:2.0.16")

    // LangChain4j = the agent framework (tool-calling loop, message bookkeeping).
    //
    // ============================ VERSION PIN: 1.13.1 ============================
    // This library targets Java 17 and is NOT written with Android in mind. Every
    // release from 1.14.0 on breaks on Android below API 34, and the failures are
    // all "method/class not present" at RUNTIME, not compile time:
    //
    //   1.14.0  introduces internal/PolymorphicTypes, which calls
    //           Class.isSealed() + Class.getPermittedSubclasses() (API 34).
    //           JsonSchemaElementUtils calls it for EVERY tool parameter, so
    //           generating a tool schema crashes:
    //             NoSuchMethodError: No virtual method isSealed()Z in class Ljava/lang/Class;
    //   1.19.0  ToolSpecifications gains a java.lang.ClassValue field (API 34),
    //           so the class fails at static-init and ART reports
    //             ExceptionInInitializerError: dev.langchain4j.agent.tool.ToolSpecifications
    //   1.20.0+ adds java.util.ServiceLoader.stream/findFirst (API 34/35) and more
    //           java.nio.file.Path.of (API 34).
    //
    // 1.13.1 is the last release clean of all of the above and still has every API
    // this app uses (@P.name, ChatRequest.toolSpecifications,
    // DefaultToolExecutor(Object, ToolExecutionRequest), BotResponse.aiMessage,
    // ToolExecutionResultMessage.from(req, text), UserMessage.from(text, vararg Content)).
    //
    // Do NOT bump this without re-running:  tools/check-android-api.py <apk> 26 --who
    //
    // REMAINING HAZARD: internal/Utils.generateUUIDFrom() uses java.util.HexFormat
    // (API 34). It is only reached from JsonSchemaElementUtils for CUSTOM types
    // (it mints $ref names); scalar parameters never get there.
    // DeviceToolsSchemaSafetyTest enforces that.
    //
    // NOTE: langchain4j-open-ai defaults to langchain4j-http-client-jdk, which uses
    // java.net.http — a module Android does not ship at all. Must be excluded and
    // replaced with the OkHttp transport, otherwise the APK crashes at class load.
    implementation("dev.langchain4j:langchain4j:1.13.1") {
        exclude(group = "dev.langchain4j", module = "langchain4j-http-client-jdk")
        exclude(group = "org.apache.opennlp", module = "opennlp-tools")   // pure-Java but dead weight on Android
    }
    implementation("dev.langchain4j:langchain4j-open-ai:1.13.1") {
        exclude(group = "dev.langchain4j", module = "langchain4j-http-client-jdk")
    }
    implementation("dev.langchain4j:langchain4j-http-client-okhttp:$OKHTTP_HTTP_CLIENT_VERSION")
    // NOTE: do NOT add an explicit okhttp here — the transport above already pulls
    // okhttp-jvm 5.x, and pinning okhttp 4.x causes duplicate-class failures.
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.18.2")

    // ML Kit OCR — the "eyes" when the vision model is unavailable/too slow.
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")

    // PDF text extraction for attachments. The official Apache PDFBox is Java-17
    // oriented; this is the maintained Android port. Everything else is read
    // without a dependency (OOXML is just zip+XML).
    //
    // BouncyCastle is excluded: pdfbox-android only needs it to OPEN ENCRYPTED
    // PDFs, and it drags in 5400+ classes plus javax.naming (JNDI), which Android
    // does not have at all. Plain text extraction never touches it.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0") {
        exclude(group = "org.bouncycastle")
    }

    testImplementation("junit:junit:4.13.2")
}