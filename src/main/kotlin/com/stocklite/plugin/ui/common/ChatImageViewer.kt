package com.stocklite.plugin.ui.common

import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import javax.swing.JDialog
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

/**
 * 图片放大查看器：窗口始终紧贴图片本身，无多余黑边。
 *
 * 交互：
 * - 滚轮缩放（以光标位置为锚点，放大缩小均围绕当前指向的像素）；
 * - 图片超出屏幕时按住拖动平移；
 * - 点击（未拖动）、按 Esc 或关闭窗口退出。
 */
object ChatImageViewer {

    private const val MIN_ZOOM = 0.15
    private const val MAX_ZOOM = 8.0
    private const val ZOOM_STEP = 1.1

    fun show(parent: Component, image: BufferedImage) {
        val owner = SwingUtilities.getWindowAncestor(parent) as? java.awt.Dialog
        val dialog = JDialog(owner)
        dialog.isModal = false
        dialog.isUndecorated = true

        val screen = dialog.graphicsConfiguration?.bounds ?: java.awt.GraphicsEnvironment
            .getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration.bounds
        val maxW = (screen.width * 0.85).toInt().coerceAtLeast(200)
        val maxH = (screen.height * 0.85).toInt().coerceAtLeast(200)
        val imgW = image.width.coerceAtLeast(1)
        val imgH = image.height.coerceAtLeast(1)

        // 初始缩放：只把超出屏幕的图缩小到贴屏，小图按原尺寸 1:1 显示
        var zoom = minOf(1.0, maxW.toDouble() / imgW, maxH.toDouble() / imgH)
        var panX = 0f
        var panY = 0f
        var viewW = 1
        var viewH = 1

        val panel = object : JPanel() {
            override fun paintComponent(g: Graphics) {
                super.paintComponent(g)
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                    g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    g2.color = Color(0, 0, 0, 230)
                    g2.fillRect(0, 0, width, height)
                    g2.drawImage(image, panX.toInt(), panY.toInt(), (imgW * zoom).toInt(), (imgH * zoom).toInt(), null)
                } finally {
                    g2.dispose()
                }
            }
        }
        panel.isFocusable = true

        fun dispW(): Double = imgW * zoom
        fun dispH(): Double = imgH * zoom

        /** 把平移偏移夹取到合法区间；图片不大于视口时居中（无黑边） */
        fun clampPan() {
            val dw = dispW()
            val dh = dispH()
            panX = if (dw <= viewW) ((viewW - dw) / 2).toFloat() else panX.coerceIn((viewW - dw).toFloat(), 0f)
            panY = if (dh <= viewH) ((viewH - dh) / 2).toFloat() else panY.coerceIn((viewH - dh).toFloat(), 0f)
        }

        fun relayout(recenter: Boolean) {
            val newW = dispW().toInt().coerceIn(1, maxW)
            val newH = dispH().toInt().coerceIn(1, maxH)
            val centerX: Int
            val centerY: Int
            if (recenter && dialog.isVisible) {
                centerX = dialog.x + dialog.width / 2
                centerY = dialog.y + dialog.height / 2
            } else {
                centerX = screen.x + screen.width / 2
                centerY = screen.y + screen.height / 2
            }
            viewW = newW
            viewH = newH
            panel.preferredSize = Dimension(newW, newH)
            dialog.contentPane = panel
            dialog.pack()
            val x = (centerX - newW / 2).coerceIn(screen.x, screen.x + screen.width - newW)
            val y = (centerY - newH / 2).coerceIn(screen.y, screen.y + screen.height - newH)
            dialog.setLocation(x, y)
            clampPan()
            panel.revalidate()
            panel.repaint()
        }

        panel.addMouseWheelListener(object : MouseAdapter() {
            override fun mouseWheelMoved(e: MouseWheelEvent) {
                val factor = if (e.wheelRotation < 0) ZOOM_STEP else 1.0 / ZOOM_STEP
                val newZoom = (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                if (newZoom == zoom) return
                // 以光标为锚点：缩放后光标下的图像点保持不动
                val ix = (e.x - panX) / zoom
                val iy = (e.y - panY) / zoom
                zoom = newZoom
                relayout(recenter = true)
                panX = e.x - (ix * zoom).toFloat()
                panY = e.y - (iy * zoom).toFloat()
                clampPan()
                panel.repaint()
            }
        })

        var pressX = 0
        var pressY = 0
        var dragBaseX = 0f
        var dragBaseY = 0f
        var panning = false
        panel.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                pressX = e.x
                pressY = e.y
                dragBaseX = panX
                dragBaseY = panY
                panning = dispW() > viewW || dispH() > viewH
                panel.requestFocusInWindow()
            }

            override fun mouseReleased(e: MouseEvent) {
                val moved = kotlin.math.abs(e.x - pressX) > 3 || kotlin.math.abs(e.y - pressY) > 3
                if (!moved) dialog.dispose()
            }
        })
        panel.addMouseMotionListener(object : MouseAdapter() {
            override fun mouseDragged(e: MouseEvent) {
                if (!panning) return
                panX = dragBaseX + (e.x - pressX)
                panY = dragBaseY + (e.y - pressY)
                clampPan()
                panel.repaint()
            }

            override fun mouseMoved(e: MouseEvent) {
                // 图片超出视口（可平移）时显示手型光标
                panel.cursor = if (dispW() > viewW || dispH() > viewH)
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                else
                    Cursor.getDefaultCursor()
            }
        })

        dialog.rootPane.registerKeyboardAction(
            { dialog.dispose() },
            javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0),
            javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW
        )
        dialog.addWindowFocusListener(object : WindowAdapter() {
            override fun windowGainedFocus(e: WindowEvent) {
                panel.requestFocusInWindow()
            }
        })
        dialog.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        dialog.isResizable = false
        relayout(recenter = false)
        dialog.isVisible = true
    }
}
