package io.muzimi.studio.desktop

import java.awt.Color
import java.awt.Font
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage

internal class WindowsTray private constructor(
    restore: () -> Unit,
    start: () -> Unit,
    stop: () -> Unit,
    exit: () -> Unit,
) {
    private val startItem = MenuItem("启动本机后端…").apply { addActionListener { start() } }
    private val stopItem = MenuItem("停止本次后端…").apply { addActionListener { stop() } }
    private val status = MenuItem().apply { isEnabled = false }
    private val menu = PopupMenu().apply {
        add(MenuItem("显示 $TITLE").apply { addActionListener { restore() } })
        addSeparator()
        add(status)
        add(startItem)
        add(stopItem)
        addSeparator()
        add(MenuItem("退出 $TITLE").apply { addActionListener { exit() } })
    }
    private val icon = TrayIcon(iconImage(), TITLE, menu).apply {
        isImageAutoSize = true
        addActionListener { restore() }
    }

    fun update(state: BackendState, canStart: Boolean, canStop: Boolean) {
        status.label = "本机后端 · ${state.label}"
        icon.toolTip = "$TITLE · ${status.label}"
        startItem.isEnabled = canStart
        stopItem.isEnabled = canStop
    }

    fun remove() = SystemTray.getSystemTray().remove(icon)

    companion object {
        fun install(restore: () -> Unit, start: () -> Unit, stop: () -> Unit, exit: () -> Unit): WindowsTray? {
            // Do not offer hiding until Windows actually accepts the icon.
            return try {
                if (!SystemTray.isSupported()) return null
                WindowsTray(restore, start, stop, exit).also { SystemTray.getSystemTray().add(it.icon) }
            } catch (_: Exception) {
                null
            }
        }

        private fun iconImage(): BufferedImage {
            val image = BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g.color = Color(0x176D69)
                g.fillRoundRect(0, 0, 32, 32, 10, 10)
                g.color = Color.WHITE
                g.font = Font(Font.SANS_SERIF, Font.BOLD, 24)
                g.drawString("M", (32 - g.fontMetrics.stringWidth("M")) / 2, 25)
            } finally {
                g.dispose()
            }
            return image
        }
    }
}
