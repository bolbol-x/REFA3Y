package com.cloudstreampc.server

/** Draws the generated pictures of the Jellyfin façade (brand tiles, title cards) with Java 2D. The Android app has its own Gfx.kt (Canvas). */
object Gfx {
    fun hsb(h: Float, s: Float, b: Float): Int = java.awt.Color.HSBtoRGB(h, s, b)

    fun brand(w: Int, h: Int, c1: Int, c2: Int, label: String, boxed: Boolean): ByteArray {
        System.setProperty("java.awt.headless", "true")
        val img = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.paint = java.awt.GradientPaint(0f, 0f, java.awt.Color(c1), w.toFloat(), h.toFloat(), java.awt.Color(c2)); g.fillRect(0, 0, w, h)
        g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val size = if (label.length > 6) 76 else 120
        g.font = java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, size); val fm = g.fontMetrics
        val tw = fm.stringWidth(label); val x = (w - tw) / 2; val y = (h + fm.ascent - fm.descent) / 2
        if (boxed) { g.color = java.awt.Color.WHITE; g.fillRect(x - 22, y - fm.ascent + 6, tw + 44, fm.ascent + 8); g.color = java.awt.Color(c1) } else g.color = java.awt.Color.WHITE
        g.drawString(label, x, y)
        g.dispose()
        val bo = java.io.ByteArrayOutputStream(); javax.imageio.ImageIO.write(img, "jpg", bo); return bo.toByteArray()
    }

    fun titleCard(title: String, wide: Boolean): ByteArray {
        System.setProperty("java.awt.headless", "true")
        val w = if (wide) 640 else 400; val h = if (wide) 360 else 600
        val img = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        val hue = (Math.abs(title.lowercase().hashCode()) % 360) / 360f
        g.paint = java.awt.GradientPaint(0f, 0f, java.awt.Color.getHSBColor(hue, 0.55f, 0.55f), w.toFloat(), h.toFloat(), java.awt.Color.getHSBColor(hue, 0.7f, 0.22f))
        g.fillRect(0, 0, w, h)
        runCatching {
            g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.color = java.awt.Color.WHITE
            g.font = java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, if (wide) 40 else 44)
            val fm = g.fontMetrics; val lines = ArrayList<String>(); var cur = ""
            for (word in title.split(' ').filter { it.isNotBlank() }) { if (cur.isNotEmpty() && fm.stringWidth("$cur $word") > w - 60) { lines += cur; cur = word } else cur = if (cur.isEmpty()) word else "$cur $word" }
            if (cur.isNotEmpty()) lines += cur
            val shown = lines.take(6); val total = shown.size * fm.height; var y = (h - total) / 2 + fm.ascent
            for (l in shown) { g.drawString(l, (w - fm.stringWidth(l)) / 2, y); y += fm.height }
        }
        g.dispose()
        val bo = java.io.ByteArrayOutputStream(); javax.imageio.ImageIO.write(img, "jpg", bo); return bo.toByteArray()
    }
}
