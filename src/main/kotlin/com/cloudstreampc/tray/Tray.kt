package com.cloudstreampc.tray

import org.slf4j.LoggerFactory
import java.awt.*
import java.awt.image.BufferedImage
import java.net.URI

object Tray {
    private val log = LoggerFactory.getLogger("tray")
    private var icon: TrayIcon? = null

    private fun makeIcon(): Image {
        val s = 64
        val img = BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.paint = GradientPaint(0f, 0f, Color(0x3b82f6), s.toFloat(), s.toFloat(), Color(0x8b5cf6))
        g.fillRoundRect(2, 2, s - 4, s - 4, 22, 22)
        g.color = Color.WHITE
        g.fillPolygon(intArrayOf(25, 25, 47), intArrayOf(18, 46, 32), 3)
        g.dispose()
        return img
    }

    fun openBrowser(url: String) {
        runCatching {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) Desktop.getDesktop().browse(URI(url))
            else log.info("Open this in your browser: $url")
        }.onFailure { log.warn("Could not open browser: ${it.message}. Open $url manually.") }
    }

    fun install(localUrl: String, lanUrl: String, ip: String, onExit: () -> Unit) {
        try {
            if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) {
                log.warn("System tray not available on this system - continuing without it. Use Ctrl+C in this window to quit.")
                return
            }
            val menu = PopupMenu()
            menu.add(MenuItem("Open CloudStreamPC").apply { addActionListener { openBrowser(localUrl) } })
            menu.add(MenuItem("Open LAN address ($ip)").apply { addActionListener { openBrowser(lanUrl) } })
            menu.addSeparator()
            menu.add(MenuItem("Exit").apply { addActionListener { onExit() } })
            val t = TrayIcon(makeIcon(), "CloudStreamPC - $lanUrl", menu)
            t.isImageAutoSize = true
            t.addActionListener { openBrowser(localUrl) }
            SystemTray.getSystemTray().add(t)
            icon = t
            log.info("Tray icon installed")
        } catch (t: Throwable) {
            log.warn("System tray unavailable (${t.message}) - continuing without it")
        }
    }

    fun remove() {
        runCatching { icon?.let { SystemTray.getSystemTray().remove(it) } }
        icon = null
    }
}
