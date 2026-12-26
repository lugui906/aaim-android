package com.chinai3.android.server

import io.ktor.http.ContentType

/**
 * Resolution of a static-asset request to a path inside the APK's assets.
 *
 * Kept pure and separate from the route so the guard can be tested: this decides
 * what a client-supplied file name is allowed to reach, and getting it wrong is
 * a path-traversal hole, not just a 404.
 */
object WebAssets {

    /**
     * @return the assets path to serve, or null when the request must be refused.
     */
    fun resolve(fileName: String): String? {
        if (fileName.isEmpty()) return null
        // Never shadow the API surface.
        if (fileName.startsWith("api")) return null
        // Never escape web/: no traversal, no nested paths, no backslashes.
        if (fileName.contains("..")) return null
        if (fileName.contains('/') || fileName.contains('\\')) return null
        if (fileName.contains('\u0000')) return null
        return "web/$fileName"
    }

    fun contentTypeFor(name: String): ContentType =
        when (name.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> ContentType.Text.Html
            "js", "mjs" -> ContentType.Text.JavaScript
            "css" -> ContentType.Text.CSS
            "json" -> ContentType.Application.Json
            "svg" -> ContentType.parse("image/svg+xml")
            "png" -> ContentType.Image.PNG
            "jpg", "jpeg" -> ContentType.Image.JPEG
            "webp" -> ContentType.parse("image/webp")
            "ico" -> ContentType.parse("image/x-icon")
            "woff2" -> ContentType.parse("font/woff2")
            "woff" -> ContentType.parse("font/woff")
            "ttf" -> ContentType.parse("font/ttf")
            else -> ContentType.Application.OctetStream
        }
}
