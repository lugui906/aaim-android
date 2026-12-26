package com.chinai3.android.fs

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.StaticLayout
import android.text.TextPaint
import java.io.ByteArrayOutputStream

/**
 * 把纯文本排版成真正的 PDF（A4，自动分页）。
 * 不依赖外部 PDF 工具，Android 上也能直接生成。
 */
object PdfFiles {
    fun build(text: String): ByteArray? = runCatching {
        val pageW = 595
        val pageH = 842
        val margin = 48
        val contentW = pageW - margin * 2
        val contentH = pageH - margin * 2

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 11f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val layout = StaticLayout.Builder
            .obtain(text, 0, text.length, paint, contentW)
            .setLineSpacing(1.5f, 1.15f)
            .setIncludePad(false)
            .build()

        val doc = PdfDocument()
        var top = 0
        var pageNo = 1
        while (top < layout.height && pageNo <= 500) {
            val page = doc.startPage(
                PdfDocument.PageInfo.Builder(pageW, pageH, pageNo).create()
            )
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)
            canvas.translate(margin.toFloat(), margin.toFloat() - top)
            layout.draw(canvas)
            doc.finishPage(page)
            top += contentH
            pageNo++
        }
        val out = ByteArrayOutputStream()
        doc.writeTo(out)
        doc.close()
        out.toByteArray()
    }.getOrNull()
}
