package com.stocklite.plugin.ui.common

import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBTextField
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.TradeTimeUtil
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.LocalTime
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * 交易时间输入：只读显示 HH:mm，点击文本框弹层内按“时 / 分”网格点选。
 * 未选择（文本为空）表示只精确到日；弹层内可“清除”恢复未选择状态。
 * 设置 [onPopupOpen] 后弹层顶部额外显示“按价匹配”候选时刻（由调用方异步推送）。
 */
class TimePickerField : JPanel(BorderLayout(2, 0)) {

    private val textField = JBTextField(5).apply {
        isEditable = false
        isFocusable = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        toolTipText = L10n.timePickerTip
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e)) showPicker()
            }
        })
    }

    /** 候选时刻：null 表示匹配中；空列表表示无匹配（可带提示） */
    private var candidates: List<LocalTime>? = null
    private var candidateHint: String? = null
    private var popupOpen = false
    private var popupRefresh: (() -> Unit)? = null

    /** 弹层打开前回调（用于触发候选时刻匹配） */
    var onPopupOpen: (() -> Unit)? = null

    init {
        add(textField, BorderLayout.CENTER)
    }

    /** null 表示未选时间（交易只精确到日） */
    var time: LocalTime?
        get() = if (textField.text.isBlank()) null else TradeTimeUtil.parseTime(textField.text)
        set(value) { textField.text = value?.let { TradeTimeUtil.formatTime(it) } ?: "" }

    /** 更新“按价匹配”候选；弹层打开时立即刷新显示 */
    fun setCandidates(list: List<LocalTime>?, hint: String? = null) {
        candidates = list
        candidateHint = hint
        if (popupOpen) popupRefresh?.invoke()
    }

    private fun showPicker() {
        val now = TradeTimeUtil.now().toLocalTime()
        val current = time ?: now
        var hour = current.hour
        var minute = current.minute

        onPopupOpen?.invoke()

        val hourGrid = JPanel(GridLayout(4, 6, 2, 2))
        val minuteGrid = JPanel(GridLayout(5, 12, 2, 2))
        // 固定高度：候选是异步刷新的，避免弹层因此跳动
        val candPanel = JPanel(FlowLayout(FlowLayout.LEFT, 2, 2)).apply {
            preferredSize = Dimension(306, 50)
        }
        lateinit var popup: JBPopup

        fun cell(text: String, selected: Boolean, w: Int, onClick: () -> Unit) = JButton(text).apply {
            isFocusPainted = false
            margin = Insets(0, 0, 0, 0)
            font = font.deriveFont(10.5f)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            preferredSize = Dimension(w, 20)
            isContentAreaFilled = selected
            if (selected) {
                background = JBColor(0x3574F0, 0x4A7DF0)
                foreground = Color.WHITE
            }
            addActionListener { onClick() }
        }

        fun commit() { this.time = LocalTime.of(hour, minute) }

        fun render() {
            hourGrid.removeAll()
            for (h in 0..23) hourGrid.add(cell("%02d".format(h), h == hour, 36) {
                hour = h; commit(); render()
            })
            minuteGrid.removeAll()
            for (m in 0..59) minuteGrid.add(cell("%02d".format(m), m == minute, 24) {
                minute = m; commit(); popup.cancel()
            })
            hourGrid.revalidate(); hourGrid.repaint()
            minuteGrid.revalidate(); minuteGrid.repaint()
        }

        fun renderCandidates() {
            candPanel.removeAll()
            val list = candidates
            if (list == null || list.isEmpty()) {
                val text = if (list == null) L10n.timeCandidatesLoading
                           else candidateHint ?: L10n.timeCandidatesNone
                candPanel.add(JLabel(text).apply {
                    font = font.deriveFont(10.5f)
                    foreground = Color(0x888aaa)
                    preferredSize = Dimension(296, 20)
                })
            } else {
                list.take(12).forEach { t ->
                    candPanel.add(JButton(TradeTimeUtil.formatTime(t)).apply {
                        isFocusPainted = false
                        margin = Insets(0, 0, 0, 0)
                        font = font.deriveFont(10.5f)
                        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                        preferredSize = Dimension(42, 20)
                        toolTipText = t.toString()
                        addActionListener {
                            this@TimePickerField.time = t
                            popup.cancel()
                        }
                    })
                }
            }
            candPanel.revalidate(); candPanel.repaint()
        }

        fun flatBtn(text: String, w: Int, onClick: () -> Unit) = JButton(text).apply {
            isBorderPainted = false; isContentAreaFilled = false; isFocusPainted = false
            font = font.deriveFont(11f)
            foreground = Color(0x888aaa)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            preferredSize = Dimension(w, 24)
            addActionListener { onClick() }
        }

        fun section(title: String, grid: JPanel) = JPanel(BorderLayout(0, 2)).apply {
            add(JLabel(title).apply {
                font = font.deriveFont(10f)
                foreground = Color(0x888aaa)
            }, BorderLayout.NORTH)
            add(grid, BorderLayout.CENTER)
        }

        val bottom = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply {
            add(flatBtn(L10n.btnNowTrade, 44) {
                this@TimePickerField.time = TradeTimeUtil.now().toLocalTime()
                popup.cancel()
            })
            add(flatBtn(L10n.btnClearTime, 44) {
                this@TimePickerField.time = null
                popup.cancel()
            })
        }
        val body = JPanel(BorderLayout(0, 4)).apply {
            border = BorderFactory.createEmptyBorder(8, 8, 6, 8)
            val grids = JPanel(BorderLayout(0, 6)).apply {
                // 无候选能力（未设置 onPopupOpen 且未推送过候选）时不显示该区块
                if (candidates != null || onPopupOpen != null) {
                    add(section(L10n.timeCandidates, candPanel), BorderLayout.NORTH)
                }
                add(JPanel(BorderLayout(0, 6)).apply {
                    add(section(L10n.timePickerHour, hourGrid), BorderLayout.NORTH)
                    add(section(L10n.timePickerMinute, minuteGrid), BorderLayout.CENTER)
                }, BorderLayout.CENTER)
            }
            add(grids, BorderLayout.CENTER)
            add(bottom, BorderLayout.SOUTH)
        }

        render()
        renderCandidates()
        popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(body, body)
            .setRequestFocus(true)
            .setResizable(false)
            .setMovable(false)
            .createPopup()
        popup.addListener(object : JBPopupListener {
            override fun onClosed(event: LightweightWindowEvent) {
                popupOpen = false
                popupRefresh = null
            }
        })
        popupOpen = true
        popupRefresh = { renderCandidates() }
        popup.showUnderneathOf(this)
    }
}
