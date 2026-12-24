package com.cloudstreampc.server

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface

/** Android version of the picture drawing (Canvas instead of Java 2D). Same functions as the PC Gfx.kt. */
object Gfx {
    fun hsb(h: Float, s: Float, b: Float): Int = Color.HSVToColor(floatArrayOf(h * 360f, s, b)) and 0xFFFFFF

    private fun jpeg(bm: Bitmap): ByteArray {
        val bo = java.io.ByteArrayOutputStream(); bm.compress(Bitmap.CompressFormat.JPEG, 88, bo); bm.recycle(); return bo.toByteArray()
    }

    private fun textPaint(size: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = size; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD) }

    fun brand(w: Int, h: Int, c1: Int, c2: Int, label: String, boxed: Boolean): ByteArray {
        val bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bm)
        val bg = Paint().apply { shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), 0xFF000000.toInt() or c1, 0xFF000000.toInt() or c2, Shader.TileMode.CLAMP) }
        cv.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bg)
        val p = textPaint(if (label.length > 6) 76f else 120f)
        val tw = p.measureText(label); val x = (w - tw) / 2f
        val fm = p.fontMetrics; val y = (h - (fm.ascent + fm.descent)) / 2f
        if (boxed) {
            val box = Paint().apply { color = Color.WHITE }
            cv.drawRect(x - 22, y + fm.ascent - 6, x + tw + 22, y + fm.descent + 6, box)
            p.color = 0xFF000000.toInt() or c1
        }
        cv.drawText(label, x, y, p)
        return jpeg(bm)
    }

    fun titleCard(title: String, wide: Boolean): ByteArray {
        val w = if (wide) 640 else 400; val h = if (wide) 360 else 600
        val bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bm)
        val hue = (Math.abs(title.lowercase().hashCode()) % 360).toFloat()
        val c1 = Color.HSVToColor(floatArrayOf(hue, 0.55f, 0.55f)); val c2 = Color.HSVToColor(floatArrayOf(hue, 0.7f, 0.22f))
        cv.drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), c1, c2, Shader.TileMode.CLAMP) })
        val p = textPaint(if (wide) 40f else 44f)
        val lines = ArrayList<String>(); var cur = ""
        for (word in title.split(' ').filter { it.isNotBlank() }) {
            if (cur.isNotEmpty() && p.measureText("$cur $word") > w - 60) { lines += cur; cur = word } else cur = if (cur.isEmpty()) word else "$cur $word"
        }
        if (cur.isNotEmpty()) lines += cur
        val shown = lines.take(6); val fm = p.fontMetrics; val lh = fm.descent - fm.ascent
        var y = (h - shown.size * lh) / 2f - fm.ascent
        val r = Rect()
        for (l in shown) { p.getTextBounds(l, 0, l.length, r); cv.drawText(l, (w - p.measureText(l)) / 2f, y, p); y += lh }
        return jpeg(bm)
    }
}
