package com.chinai3.android.device

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * OCR — the fallback "eyes".
 *
 * The vision model is usually enough, but OCR is cheap, local, latency-free and
 * returns EXACT tap coordinates for on-screen text. So the agent uses both: the
 * model to understand the screen, OCR to land the click on the right glyph.
 *
 * Only the Chinese recognizer is bundled: it handles Chinese AND Latin
 * characters/digits, so a second latin model would be dead weight.
 */
class Ocr {

    private val recognizer =
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())

    /** Why the last [read] returned nothing, if it failed rather than found none. */
    @Volatile
    var lastError: String? = null
        private set

    data class Hit(
        val text: String,
        val x: Int,
        val y: Int,
        val box: Rect,
        val confidence: Float
    )

    suspend fun read(bmp: Bitmap, minConfidence: Float = 0.3f): List<Hit> {
        val image = InputImage.fromBitmap(bmp, 0)
        // Distinguish "recogniser blew up" from "screen genuinely has no text":
        // both used to look like an empty list, which hid a black-frame bug.
        val res = runCatching { recognizer.process(image).await() }
            .getOrElse { t ->
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                return emptyList()
            }
        lastError = null
        val out = ArrayList<Hit>()
        for (block in res.textBlocks) {
            for (line in block.lines) {
                val r = line.boundingBox ?: continue
                out.add(
                    Hit(
                        text = line.text,
                        x = r.centerX(),
                        y = r.centerY(),
                        box = r,
                        confidence = 1f
                    )
                )
            }
        }
        return out.filter { it.text.isNotBlank() }.sortedBy { it.y }
    }

    /** Best-effort exact-ish match of `needle` on screen -> tap point. */
    suspend fun find(bmp: Bitmap, needle: String): Hit? {
        val hits = read(bmp)
        val n = needle.trim()
        if (n.isEmpty()) return null
        hits.firstOrNull { it.text == n }?.let { return it }
        hits.firstOrNull { it.text.contains(n, ignoreCase = true) }?.let { return it }
        // last resort: match on a distinctive token from the needle
        val token = n.split(Regex("[\\s，。,.!！?？:：]")).filter { it.length >= 2 }
            .maxByOrNull { it.length } ?: return null
        hits.firstOrNull { it.text.contains(token, ignoreCase = true) }?.let { return it }
        return null
    }

    private suspend fun <T> com.google.android.gms.tasks.Task<T>.await(): T =
        suspendCancellableCoroutine { cont ->
            addOnSuccessListener { cont.resume(it) }
            addOnFailureListener { cont.resumeWith(Result.failure(it)) }
            addOnCanceledListener { cont.cancel() }
        }
}