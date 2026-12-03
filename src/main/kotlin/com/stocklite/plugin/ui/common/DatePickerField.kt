package com.stocklite.plugin.ui.common

import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBTextField
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.TradeTimeUtil
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

/**
 * 交易日期输入：只读文本框（yyyy-MM-dd），点击文本框弹出月历选择。
 */
class DatePickerField(initial: LocalDate = TradeTimeUtil.today()) : JPanel(BorderLayout(2, 0)) {

    private val textField = JBTextField().apply {
        isEditable = false
        isFocusable = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        toolTipText = L10n.datePickerTip
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e)) showCalendar()
            }
        })
    }

    init {
        textField.text = TradeTimeUtil.formatDate(initial)
        add(textField, BorderLayout.CENTER)
    }

    /** 日期被重新选择后回调（用于联动自动逻辑） */
    var onDateChanged: (() -> Unit)? = null

    var date: LocalDate
        get() = dateOrNull ?: TradeTimeUtil.today()
        set(value) {
            val changed = dateOrNull != value
            textField.text = TradeTimeUtil.formatDate(value)
            if (changed) onDateChanged?.invoke()
        }

    val dateOrNull: LocalDate?
        get() = TradeTimeUtil.parseDate(textField.text)

    private fun showCalendar() {
        var month: YearMonth = YearMonth.from(dateOrNull ?: TradeTimeUtil.today())
        val selected: LocalDate? = dateOrNull
        val today = TradeTimeUtil.today()

        val monthLbl = JLabel("", SwingConstants.CENTER).apply { font = font.deriveFont(Font.BOLD, 12f) }
        val grid = JPanel(GridLayout(6, 7, 2, 2))
        lateinit var popup: JBPopup

        fun flatBtn(text: String, w: Int, onClick: () -> Unit) = JButton(text).apply {
            isBorderPainted = false; isContentAreaFilled = false; isFocusPainted = false
            font = font.deriveFont(11f)
            foreground = Color(0x888aaa)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            preferredSize = Dimension(w, 24)
            addActionListener { onClick() }
        }

        fun render() {
            monthLbl.text = if (L10n.isEn()) "%d-%02d".format(month.year, month.monthValue)
                            else "${month.year}年${month.monthValue}月"
            grid.removeAll()
            // 固定 42 格（6 周），避免切换月份时弹层高度跳动
            val offset = month.atDay(1).dayOfWeek.value - DayOfWeek.MONDAY.value
            repeat(offset) { grid.add(JLabel("")) }
            for (d in 1..month.lengthOfMonth()) {
                val date = month.atDay(d)
                val isSel = date == selected
                val isToday = date == today
                grid.add(JButton(d.toString()).apply {
                    isFocusPainted = false
                    margin = Insets(0, 0, 0, 0)
                    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    preferredSize = Dimension(34, 24)
                    isContentAreaFilled = isSel
                    isBorderPainted = isToday && !isSel
                    if (isToday && !isSel) border = BorderFactory.createLineBorder(Color(0x888aaa))
                    if (isSel) {
                        background = JBColor(0x3574F0, 0x4A7DF0)
                        foreground = Color.WHITE
                    }
                    addActionListener {
                        this@DatePickerField.date = date
                        popup.cancel()
                    }
                })
            }
            repeat(42 - offset - month.lengthOfMonth()) { grid.add(JLabel("")) }
            grid.revalidate()
            grid.repaint()
        }

        val prevBtn = flatBtn("◀", 26) { month = month.minusMonths(1); render() }
        val nextBtn = flatBtn("▶", 26) { month = month.plusMonths(1); render() }
        val todayBtn = flatBtn(L10n.calendarToday, 40) {
            month = YearMonth.from(today); this@DatePickerField.date = today; popup.cancel()
        }

        val header = JPanel(BorderLayout()).apply {
            add(prevBtn, BorderLayout.WEST)
            add(monthLbl, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 2, 0)).apply {
                add(nextBtn); add(todayBtn)
            }, BorderLayout.EAST)
        }
        val locale = if (L10n.isEn()) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE
        val weekdayRow = JPanel(GridLayout(1, 7, 2, 0)).apply {
            DayOfWeek.values().forEach { dow ->
                add(JLabel(dow.getDisplayName(TextStyle.NARROW, locale), SwingConstants.CENTER).apply {
                    font = font.deriveFont(10f)
                    foreground = Color(0x888aaa)
                })
            }
        }
        val body = JPanel(BorderLayout(0, 4)).apply {
            border = BorderFactory.createEmptyBorder(8, 8, 8, 8)
            add(header, BorderLayout.NORTH)
            add(JPanel(BorderLayout(0, 2)).apply {
                add(weekdayRow, BorderLayout.NORTH)
                add(grid, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
        }

        render()
        popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(body, body)
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .setResizable(false)
            .setMovable(false)
            .createPopup()
        popup.showUnderneathOf(this)
    }
}
