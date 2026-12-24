package com.cloudstreampc.tray

import org.slf4j.LoggerFactory
import java.awt.*
import java.awt.image.BufferedImage
import java.net.URI

object Tray {
    private val log = LoggerFactory.getLogger("tray")
    private var icon: TrayIcon? = null

    /** The red REFA3Y "R" on a black rounded square (same shapes as the logo in the web app). */
    fun makeIcon(s: Int = 64): BufferedImage {
        val img = BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.color = Color(0x0b0b0d)
        g.fillRoundRect(0, 0, s, s, (s * 0.22).toInt(), (s * 0.22).toInt())
        val k = s * 0.68 / 140.0                      // logo is 104 x 140 units
        g.translate((s - 104 * k) / 2.0, (s - 140 * k) / 2.0); g.scale(k, k)
        g.color = Color(0xb1060f); g.fill(java.awt.geom.Rectangle2D.Double(0.0, 0.0, 28.0, 140.0))
        val bowl = java.awt.geom.Path2D.Double().apply {
            moveTo(28.0, 0.0); lineTo(62.0, 0.0); curveTo(86.0, 0.0, 102.0, 15.0, 102.0, 38.0); curveTo(102.0, 61.0, 86.0, 76.0, 62.0, 76.0)
            lineTo(28.0, 76.0); lineTo(28.0, 54.0); lineTo(60.0, 54.0); curveTo(70.0, 54.0, 76.0, 48.0, 76.0, 38.0); curveTo(76.0, 28.0, 70.0, 22.0, 60.0, 22.0)
            lineTo(28.0, 22.0); closePath()
        }
        g.color = Color(0xe50914); g.fill(bowl)
        g.fill(java.awt.geom.Path2D.Double().apply { moveTo(42.0, 76.0); lineTo(72.0, 76.0); lineTo(104.0, 140.0); lineTo(74.0, 140.0); closePath() })
        g.color = Color(0x8a0610)
        g.fill(java.awt.geom.Path2D.Double().apply { moveTo(42.0, 76.0); lineTo(57.0, 76.0); lineTo(89.0, 140.0); lineTo(74.0, 140.0); closePath() })
        g.dispose()
        return img
    }

    /** Opens the control panel in its own app-style window (Edge / Chrome "--app" mode); the normal browser if neither exists. */
    fun openPanel(baseUrl: String) {
        val url = baseUrl.trimEnd('/') + "/admin.html"
        val exe = runCatching { com.cloudstreampc.media.BrowserSniffer.browserPath() }.getOrNull()
        if (exe != null && !exe.contains("headless", true)) {
            val ok = runCatching { ProcessBuilder(exe, "--app=$url", "--window-size=1200,820", "--no-first-run").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start(); true }.getOrDefault(false)
            if (ok) return
        }
        openBrowser(url)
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
            menu.add(MenuItem("Control panel").apply { addActionListener { openPanel(localUrl) } })
            menu.add(MenuItem("Open REFA3Y").apply { addActionListener { openBrowser(localUrl) } })
            menu.add(MenuItem("Open LAN address ($ip)").apply { addActionListener { openBrowser(lanUrl) } })
            menu.addSeparator()
            menu.add(MenuItem("Exit").apply { addActionListener { onExit() } })
            val t = TrayIcon(makeIcon(64), "REFA3Y - $lanUrl", menu)
            t.isImageAutoSize = true
            t.addActionListener { openPanel(localUrl) }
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
