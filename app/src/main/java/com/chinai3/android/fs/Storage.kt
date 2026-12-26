package com.chinai3.android.fs

import android.content.Context
import android.os.Build
import android.os.Environment
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/**
 * File operations under Android scoped storage.
 *
 * Reality of the platform (this is why the desktop "shell out to cp/grep" model
 * cannot be ported literally):
 *  - App-private dirs (filesDir / getExternalFilesDir) are freely readable and
 *    writable with no permission. These are the default workspace.
 *  - Everything else needs either MANAGE_EXTERNAL_STORAGE (Play-policy hostile,
 *    and we are not shipping to Play) or a user-granted SAF tree.
 *
 * We take the SAF route, and the user may grant SEVERAL folders (Downloads AND
 * Documents AND a project dir, say) — one tree is not enough in practice.
 *
 * Naming: each granted root gets a short display name ("Download", "Documents").
 * Agent paths address files as `Name/sub/dir/file.txt`. A path with no root
 * prefix is resolved against whichever root already contains it, and otherwise
 * falls back to the first root, so old single-root habits keep working.
 */
class Storage(private val ctx: Context) {

    /** One user-granted SAF root. */
    data class Root(val uri: Uri, val name: String)

    private val prefs = ctx.getSharedPreferences("chinai3", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val roots = ArrayList<Root>()

    init {
        loadRoots()
    }

    // ----------------------------------------------------------- roots (SAF)

    fun listRoots(): List<Root> = roots.toList()

    fun hasUserTree(): Boolean = roots.isNotEmpty()

    /**
     * Add a granted folder. Repeatable — that is the whole point.
     * @return the assigned display name, or null if the grant could not be taken.
     */
    fun addTree(uri: Uri): String? {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        // A re-grant of the same folder is a no-op, not an error.
        roots.firstOrNull { it.uri == uri }?.let { return it.name }

        runCatching { ctx.contentResolver.takePersistableUriPermission(uri, flags) }
            .onFailure { Log.w(TAG, "takePersistableUriPermission failed for $uri", it) }

        // Still register it: some providers hand out usable grants without
        // supporting persistable permissions.
        val proposed = displayNameOf(uri)
        val root = Root(uri, uniqueName(roots.map { it.name }, proposed))
        roots.add(root)
        saveRoots()
        return root.name
    }

    fun removeTree(name: String): Boolean {
        val i = roots.indexOfFirst { it.name.equals(name, ignoreCase = true) }
        if (i < 0) return false
        val gone = roots.removeAt(i)
        runCatching {
            ctx.contentResolver.releasePersistableUriPermission(
                gone.uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        saveRoots()
        return true
    }

    fun clearTrees() {
        roots.forEach {
            runCatching {
                ctx.contentResolver.releasePersistableUriPermission(
                    it.uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        roots.clear()
        saveRoots()
    }

    private fun saveRoots() {
        val arr = buildJsonArray {
            roots.forEach { r ->
                add(buildJsonObject {
                    put("uri", r.uri.toString())
                    put("name", r.name)
                })
            }
        }
        prefs.edit().putString(KEY_ROOTS, arr.toString()).apply()
    }

    private fun loadRoots() {
        roots.clear()
        val raw = prefs.getString(KEY_ROOTS, null)
        if (!raw.isNullOrBlank()) {
            runCatching {
                json.parseToJsonElement(raw).jsonArray.forEach { e ->
                    val o = e.jsonObject
                    val uri = o["uri"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    roots.add(Root(Uri.parse(uri), name))
                }
            }.onFailure { Log.w(TAG, "saved roots unreadable", it) }
        }
        // The system keeps the permission across restarts, but the app used to
        // keep the URI only in memory — so after a restart it "forgot" folders
        // the user had already granted. Re-adopt anything persisted.
        runCatching {
            ctx.contentResolver.persistedUriPermissions.forEach { p ->
                if (!p.isReadPermission) return@forEach
                if (roots.any { it.uri == p.uri }) return@forEach
                roots.add(Root(p.uri, uniqueName(roots.map { it.name }, displayNameOf(p.uri))))
            }
        }.onFailure { Log.w(TAG, "could not read persisted uri permissions", it) }
        if (roots.isNotEmpty()) saveRoots()
    }

    private fun displayNameOf(uri: Uri): String {
        runCatching { DocumentFile.fromTreeUri(ctx, uri)?.name }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        // Fall back to the tree id: content://…/tree/primary%3ADownload -> Download
        val seg = Uri.decode(uri.lastPathSegment.orEmpty())
        return seg.substringAfterLast(':').ifBlank { seg }.ifBlank { "目录" }
    }

    // -------------------------------------------------------------- resolving

    /** Split an agent path into segments. */
    private fun segmentsOf(path: String): List<String> =
        path.trim('/').split('/').filter { it.isNotEmpty() && it != "." && it != ".." }

    /**
     * Which root does this path belong to, and what is the path inside it?
     *
     * 1. `Name/...` -> that root, explicitly.
     * 2. otherwise the root that already CONTAINS the path (so reads find files
     *    wherever the user put them).
     * 3. otherwise the first root (so writes land somewhere predictable).
     */
    private fun locate(path: String): Pair<Root, List<String>>? {
        if (roots.isEmpty()) return null
        val parts = segmentsOf(path)
        if (parts.isEmpty()) return roots.first() to emptyList()

        roots.firstOrNull { it.name.equals(parts[0], ignoreCase = true) }
            ?.let { return it to parts.drop(1) }

        for (r in roots) {
            if (walk(r, parts) != null) return r to parts
        }
        return roots.first() to parts
    }

    /** Walk a root without creating anything. Null when the path is absent. */
    private fun walk(root: Root, parts: List<String>): DocumentFile? {
        var df = DocumentFile.fromTreeUri(ctx, root.uri) ?: return null
        for (p in parts) {
            df = df.findFile(p) ?: return null
        }
        return df
    }

    /**
     * Resolve an agent path to a concrete file under one of the SAF roots.
     * @param create when true, missing intermediate directories are created.
     */
    private fun resolveTreeFile(path: String, create: Boolean = false): DocumentFile? {
        val (root, parts) = locate(path) ?: return null
        var df = DocumentFile.fromTreeUri(ctx, root.uri) ?: return null
        for (p in parts) {
            var next = df.findFile(p)
            if (next == null) {
                if (!create) return null
                next = df.createDirectory(p) ?: return null
            }
            df = next
        }
        return df
    }

    /**
     * Resolves the DocumentFile to WRITE to.
     *
     * resolveTreeFile(create = true) cannot be used for this: it creates every
     * missing segment as a DIRECTORY, including the last one. Writing "notes.txt"
     * therefore produced a DIRECTORY called notes.txt, and openOutputStream on it
     * failed — which is why the agent could not write even a plain .txt.
     */
    private fun treeFileForWrite(path: String, create: Boolean = true): DocumentFile? {
        val (root, parts) = locate(path) ?: return null
        if (parts.isEmpty()) return null
        var dir = DocumentFile.fromTreeUri(ctx, root.uri) ?: return null
        for (p in parts.dropLast(1)) {
            var next = dir.findFile(p)
            if (next == null) {
                if (!create) return null
                next = dir.createDirectory(p) ?: return null
            }
            dir = next
        }
        val name = parts.last()
        return dir.findFile(name)
            ?: if (create) dir.createFile(mimeOf(name), name) else null
    }

    private fun appFile(path: String): File {
        val p = path.trim()
        // Absolute paths matter: the camera writes to filesDir/uploads and hands
        // the AI that absolute path, but the old code glued it onto
        // getExternalFilesDir() → a path that does not exist, so zoom_in/readFile
        // on a just-taken photo always failed with "读不到图片".
        if (p.startsWith("/")) {
            val f = File(p)
            val roots = listOfNotNull(ctx.filesDir, ctx.cacheDir, ctx.getExternalFilesDir(null))
            val allowed = runCatching {
                roots.any { root ->
                    val r = root.canonicalPath.trimEnd('/') + "/"
                    f.canonicalPath.startsWith(r)
                }
            }.getOrDefault(false)
            // Only our own directories. Anything else falls through and resolves
            // to a nonexistent path — never an arbitrary read.
            if (allowed) {
                f.parentFile?.mkdirs()
                return f
            }
        }
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val f = File(base, p.trimStart('/'))
        f.parentFile?.mkdirs()
        return f
    }

    /** Absolute file inside the app workspace — used by the document reader. */
    fun workspaceFile(path: String): File = appFile(path)

    /**
     * 是否拿到「所有文件访问」(MANAGE_EXTERNAL_STORAGE).
     *
     * 有了它就不需要逐个文件夹授权：/storage/emulated/0 下的路径可以直接用
     * java.io.File 读写。没有它时仍然走 SAF（用户授权的那几个目录）。
     */
    fun hasAllFiles(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    /** 绝对路径直连（仅 all-files 模式）。 */
    private fun direct(path: String): File? {
        if (!hasAllFiles()) return null
        val p = path.trim()
        if (!p.startsWith("/")) return null
        val f = File(p)
        // 只碰共享存储：内部私有目录已经由 appFile 处理。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val roots = listOf(
                Environment.getExternalStorageDirectory().absolutePath,
                "/sdcard",
                "/storage",
            )
            if (roots.none { f.absolutePath == it || f.absolutePath.startsWith(it + "/") }) return null
        }
        return f
    }

    fun exists(path: String): Boolean =
        direct(path)?.exists() ?: resolveTreeFile(path)?.exists() ?: appFile(path).exists()

    // ------------------------------------------------------------------ read

    /*
     * 这里曾经给 readBytes/read 加了默认上限（8 MB / 200 KB），超过就 copyOf
     * 截断。后果是：一张 12 MP 的照片被切成半个 JPEG、一个长文本只读到前
     * 200 KB，模型于是"看到"了损坏或残缺的内容。上限不是保护，是静默的数据
     * 损坏——现在一律读完整文件；需要分段的调用方自己按 offset/limit 处理。
     */

    /** Raw bytes for a path, from the granted tree or the app workspace. */
    fun readBytes(path: String): ByteArray? {
        direct(path)?.takeIf { it.isFile }?.let { f ->
            return runCatching { f.readBytes() }.getOrNull()
        }
        val inApp = runCatching { appFile(path).takeIf { it.isFile } }.getOrNull()
        if (inApp != null) {
            return runCatching { inApp.readBytes() }.getOrNull()
        }
        val df = resolveTreeFile(path)?.takeIf { it.isFile }
        if (df != null) {
            return runCatching {
                ctx.contentResolver.openInputStream(df.uri)?.use { it.readBytes() }
            }.getOrNull()
        }
        // 相机/上传只给了文件名时，回退到应用自己的 uploads 目录。
        val base = path.substringAfterLast('/')
        return File(ctx.filesDir, "uploads/$base").takeIf { it.isFile }?.let {
            runCatching { it.readBytes() }.getOrNull()
        }
    }

    /** Full text of a path. No byte cap: callers that want a slice do it themselves. */
    fun read(path: String): String {
        direct(path)?.takeIf { it.isFile }?.let { f ->
            return runCatching { f.readText() }.getOrElse { "ERROR: ${it.message}" }
        }
        val inApp = runCatching { appFile(path).takeIf { it.exists() } }.getOrNull()

        val bytes = if (inApp != null) {
            inApp.readBytes()
        } else {
            val df = resolveTreeFile(path)?.takeIf { it.isFile }
                ?: run {
                    val f2 = File(ctx.filesDir, "uploads/" + path.substringAfterLast('/'))
                    if (f2.isFile) return f2.readText()
                    return "ERROR: no such file: $path"
                }
            try {
                ctx.contentResolver.openInputStream(df.uri)?.use { it.readBytes() }
                    ?: return "ERROR: cannot open: $path"
            } catch (t: Throwable) {
                return "ERROR: ${t.message}"
            }
        }
        return String(bytes, Charsets.UTF_8)
    }

    // ----------------------------------------------------------------- write

    fun write(path: String, content: String, append: Boolean = false): String {
        // Office 文档不是"文本"：先按扩展名生成真正的 OOXML 包。
        val ext = path.substringAfterLast('.', "").lowercase()
        if (!append && ext == "pdf") {
            val bytes = PdfFiles.build(content)
                ?: return "ERROR: 生成 .pdf 失败"
            val res = writeBytes(path, bytes)
            return if (res.startsWith("wrote")) {
                "已生成 pdf 文件（${bytes.size} 字节）：$path"
            } else {
                res
            }
        }
        if (!append && ext in setOf("docx", "xlsx", "pptx")) {
            val bytes = OfficeFiles.build(ctx, ext, content)
                ?: return "ERROR: 生成 .$ext 失败"
            val res = writeBytes(path, bytes)
            return if (res.startsWith("wrote")) {
                "已生成 $ext 文件（${bytes.size} 字节）：$path"
            } else {
                res
            }
        }

        direct(path)?.let { f ->
            return runCatching {
                f.parentFile?.mkdirs()
                if (append) f.appendText(content) else f.writeText(content)
                "wrote ${f.length()} bytes -> ${f.absolutePath}"
            }.getOrElse { "ERROR: ${it.message}" }
        }

        // Prefer a user-granted root for anything the agent picks, because that
        // is where the user's real files live.
        if (roots.isNotEmpty()) {
            val df = treeFileForWrite(path)
            if (df == null) {
                return "ERROR: 在你授权的目录里创建「$path」失败（可能是没有写权限）。" +
                    "可以先用 listDir 确认路径，或让用户重新授权该文件夹。"
            }
            val ok = try {
                ctx.contentResolver.openOutputStream(df.uri, if (append) "wa" else "wt")?.use {
                    it.write(content.toByteArray())
                }
                true
            } catch (t: Throwable) {
                Log.w(TAG, "tree write failed for $path", t)
                false
            }
            if (ok) return "wrote ${df.length()} bytes -> $path"
            // Do not silently relocate the user's file: say what happened.
            return "ERROR: 写入「$path」失败：${df.uri} 打不开（可能没有写权限）"
        }
        return try {
            val f = appFile(path)
            if (append) f.appendText(content) else f.writeText(content)
            "wrote ${f.length()} bytes -> ${f.absolutePath}"
        } catch (t: Throwable) {
            "ERROR: ${t.message}"
        }
    }

    /** 写二进制（docx/xlsx/pptx、图片等）。 */
    fun writeBytes(path: String, bytes: ByteArray, append: Boolean = false): String {
        direct(path)?.let { f ->
            return runCatching {
                f.parentFile?.mkdirs()
                if (append) f.appendBytes(bytes) else f.writeBytes(bytes)
                "wrote ${f.length()} bytes -> ${f.absolutePath}"
            }.getOrElse { "ERROR: ${it.message}" }
        }
        if (roots.isNotEmpty()) {
            val df = treeFileForWrite(path)
                ?: return "ERROR: 在你授权的目录里创建「$path」失败。"
            return runCatching {
                ctx.contentResolver.openOutputStream(df.uri, if (append) "wa" else "wt")?.use {
                    it.write(bytes)
                }
                "wrote ${bytes.size} bytes -> $path"
            }.getOrElse { "ERROR: 写入「$path」失败：${it.message}" }
        }
        return runCatching {
            val f = appFile(path)
            if (append) f.appendBytes(bytes) else f.writeBytes(bytes)
            "wrote ${f.length()} bytes -> ${f.absolutePath}"
        }.getOrElse { "ERROR: ${it.message}" }
    }

    fun mkdir(path: String): String {
        direct(path)?.let { f ->
            return if (f.mkdirs() || f.isDirectory) "mkdir ok: $path" else "ERROR: 创建目录失败：$path"
        }
        if (roots.isNotEmpty()) {
            resolveTreeFile(path, create = true)?.let { if (it.isDirectory) return "mkdir ok: $path" }
        }
        return try {
            appFile(path).mkdirs()
            "mkdir ok: $path"
        } catch (t: Throwable) {
            "ERROR: ${t.message}"
        }
    }

    /**
     * Rename or move. The agent needs this for "把这个文件改名/移动过去",
     * and it is the one file operation SAF cannot express as a stream copy.
     */
    fun rename(from: String, to: String): String {
        val src = resolveTreeFile(from)
        if (src != null && src.exists()) {
            val sameDir = parentOf(from).equals(parentOf(to), ignoreCase = true)
            if (sameDir) {
                val renamed = runCatching { src.renameTo(newName(to)) }.getOrDefault(false)
                if (renamed) return "renamed $from -> $to"
            }
            // Cross-directory, or renameTo unsupported by this provider.
            val copied = copy(from, to)
            if (copied.startsWith("ERROR")) return "ERROR: rename failed, copy also failed: $copied"
            delete(from)
            return "renamed (via copy) $from -> $to"
        }
        return try {
            val a = appFile(from)
            if (!a.exists()) return "no such file: $from"
            val b = appFile(to)
            b.parentFile?.mkdirs()
            if (a.renameTo(b)) "renamed $from -> $to"
            else {
                b.writeBytes(a.readBytes())
                a.delete()
                "renamed (via copy) $from -> $to"
            }
        } catch (t: Throwable) {
            "ERROR: ${t.message}"
        }
    }

    /** Copy a file (or a whole directory, recursively). */
    fun copy(from: String, to: String): String = try {
        val srcDf = resolveTreeFile(from)?.takeIf { it.exists() }
        if (srcDf != null) {
            if (srcDf.isDirectory) return copyTreeDir(srcDf, to)
            val bytes = ctx.contentResolver.openInputStream(srcDf.uri)?.use { it.readBytes() }
                ?: return "ERROR: cannot open $from"
            val dstName = newName(to)
            val parent = resolveTreeFile(parentOf(to), create = true)
            val dst = parent?.createFile(mimeOf(dstName), dstName)
                ?: resolveTreeFile(to, create = true)
                ?: return "ERROR: cannot create $to"
            ctx.contentResolver.openOutputStream(dst.uri, "wt")?.use { it.write(bytes) }
            "copied $from -> $to (${bytes.size} bytes)"
        } else {
            val a = appFile(from)
            if (!a.exists()) return "no such file: $from"
            val b = appFile(to)
            b.parentFile?.mkdirs()
            if (a.isDirectory) a.copyRecursively(b, overwrite = true)
            else a.copyTo(b, overwrite = true)
            "copied $from -> $to"
        }
    } catch (t: Throwable) {
        "ERROR: ${t.message}"
    }

    fun delete(path: String): String {
        direct(path)?.let { f ->
            return if (f.delete()) "deleted: $path" else "ERROR: 删除失败：$path"
        }
        resolveTreeFile(path)?.let { if (it.exists() && it.delete()) return "deleted $path" }
        return try {
            val f = appFile(path)
            if (f.exists() && f.delete()) "deleted $path" else "no such file: $path"
        } catch (t: Throwable) {
            "ERROR: ${t.message}"
        }
    }

    private fun copyTreeDir(src: DocumentFile, to: String): String {
        var n = 0
        fun walkDir(dir: DocumentFile, prefix: String) {
            for (c in dir.listFiles()) {
                val name = c.name ?: continue
                val target = "$prefix/$name"
                if (c.isDirectory) {
                    resolveTreeFile(target, create = true)
                    walkDir(c, target)
                } else {
                    val bytes = ctx.contentResolver.openInputStream(c.uri)?.use { it.readBytes() }
                        ?: continue
                    val parent = resolveTreeFile(parentOf(target), create = true)
                    val dst = parent?.createFile(mimeOf(name), name) ?: continue
                    ctx.contentResolver.openOutputStream(dst.uri, "wt")?.use { it.write(bytes) }
                    n++
                }
            }
        }
        walkDir(src, to.trimEnd('/'))
        return "copied directory $to ($n files)"
    }

    // ------------------------------------------------------------------ list

    fun list(path: String = ""): String {
        direct(path.ifBlank { Environment.getExternalStorageDirectory().absolutePath })?.let { dir ->
            if (!dir.isDirectory) return "ERROR: 不是目录：$path"
            val kids = dir.listFiles()?.sortedBy { it.name.lowercase() }.orEmpty()
            if (kids.isEmpty()) return "（空目录）$path"
            // 不再只显示前 300 项：文件多的目录（相册、下载）被砍掉之后，
            // 模型会以为文件不存在。列目录本身不消耗太多 token，完整列出来。
            return kids.joinToString("\n") { f ->
                (if (f.isDirectory) "[dir]  " else "[file] ") + f.absolutePath +
                    (if (f.isFile) "  (${f.length()} B)" else "")
            }
        }
        // Root listing: show every granted folder, then the app workspace.
        if (path.isBlank()) {
            val sb = StringBuilder()
            if (roots.isEmpty()) {
                sb.append("（尚未授权任何文件夹，只能访问应用私有目录）\n")
            } else {
                sb.append("已授权的文件夹（路径写成 「名字/子路径」，例如 ${roots[0].name}/a.txt）：\n")
                roots.forEach { r ->
                    val df = runCatching { DocumentFile.fromTreeUri(ctx, r.uri) }.getOrNull()
                    sb.append("d ").append(r.name)
                    if (df == null || !df.canRead()) sb.append("  [无法访问，请重新授权]")
                    sb.append('\n')
                }
            }
            val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            sb.append("\napp_workspace: ").append(base.absolutePath).append('\n')
            base.listFiles()?.sortedBy { it.name }?.forEach {
                sb.append(if (it.isDirectory) "d " else "f ").append(it.name)
                if (it.isFile) sb.append("  (").append(it.length()).append(" bytes)")
                sb.append('\n')
            }
            return sb.toString()
        }

        val df = resolveTreeFile(path)
        if (df != null && df.isDirectory) {
            val sb = StringBuilder("dir: $path\n")
            df.listFiles()?.sortedBy { it.name ?: "" }?.forEach { c ->
                sb.append(if (c.isDirectory) "d " else "f ").append(c.name ?: "?")
                if (c.isFile) sb.append("  (").append(c.length()).append(" bytes)")
                sb.append('\n')
            }
            return sb.toString()
        }

        val f = appFile(path)
        if (!f.isDirectory) return "ERROR: not a directory: $path"
        val sb = StringBuilder("app-workspace: ${f.absolutePath}\n")
        f.listFiles()?.sortedBy { it.name }?.forEach {
            sb.append(if (it.isDirectory) "d " else "f ").append(it.name)
            if (it.isFile) sb.append("  (").append(it.length()).append(" bytes)")
            sb.append('\n')
        }
        return sb.toString()
    }

    /** Workspace overview injected into the agent prompt. */
    fun workspaceSummary(): String = buildString {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        append("app_workspace=").append(base.absolutePath).append('\n')
        if (roots.isEmpty()) {
            append("user_dirs=(none granted) 只能访问 app_workspace\n")
        } else {
            append("user_dirs=")
            append(roots.joinToString(", ") { it.name })
            append('\n')
            append("用 「名字/子路径」 访问它们，例如 ${roots[0].name}/报告.docx\n")
        }
    }

    // 长期记忆 lives in MemoryStore (a flat markdown entry list), not here —
    // keeping it out of Storage keeps "where the user's files are" and "what the
    // agent remembers" from being the same confusing thing.

    // --------------------------------------------------------------- helpers

    private fun parentOf(path: String): String =
        path.trimEnd('/').substringBeforeLast('/', "")

    private fun newName(path: String): String =
        path.trimEnd('/').substringAfterLast('/').ifEmpty { path }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "txt", "md", "log", "csv" -> "text/plain"
        "json" -> "application/json"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }

    companion object {
        private const val TAG = "Storage"
        private const val KEY_ROOTS = "saf_roots"

        /** Keeps granted-folder names unique so agent paths stay unambiguous. */
        internal fun uniqueName(existing: List<String>, proposed: String): String {
            val base = proposed.trim().ifBlank { "目录" }
            if (existing.none { it.equals(base, ignoreCase = true) }) return base
            var n = 2
            while (existing.any { it.equals("$base($n)", ignoreCase = true) }) n++
            return "$base($n)"
        }
    }
}
