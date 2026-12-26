package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.service.PreparedImage
import com.stocklite.plugin.service.ScreenshotImportService
import com.stocklite.plugin.state.ImportCandidate
import com.stocklite.plugin.state.ImportStatus
import com.stocklite.plugin.state.StockGroupData
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.common.UiTheme
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.ParsedStockToken
import com.stocklite.plugin.util.StockTextParser
import java.awt.*
import java.awt.datatransfer.DataFlavor
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.*
import javax.swing.filechooser.FileNameExtensionFilter
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.DefaultTableModel

/** 批量导入确认后的单条添加请求，字段与 state.createStock 对齐 */
data class BatchImportItem(
    val symbol: String,
    val name: String,
    val groupId: String,
    val cost: Double,
    val qty: Double
)

/**
 * 批量导入股票：
 * 1. 粘贴一大段文本 → StockTextParser 纯词法拆分（或截图识别 → ScreenshotImportService → token）
 * 2. MarketDataService.resolveImportCandidates 批量校验（带进度）
 * 3. 表格勾选可添加的股票，逐行可指定分组（也可把勾选行统一分配到某分组）
 * 4. 成本默认回填现价、数量默认 0 —— 与单只添加逻辑一致；截图导入时回填识别出的数量与成本
 * 5. 截图导入且代码已在持仓中的行可勾选覆盖，导入前弹窗确认，覆盖走 onOverwrite 回调
 */
class BatchImportStockDialog(
    private val groups: List<StockGroupData>,
    private val defaultGroupId: String,
    private val existingSymbols: Set<String>,
    private val onImport: (List<BatchImportItem>) -> Unit,
    private val onOverwrite: ((List<BatchImportItem>) -> Unit)? = null
) : DialogWrapper(null, true) {

    private val groupNames = groups.map { it.name }.toTypedArray()
    private val defaultGroupIndex = groups.indexOfFirst { it.id == defaultGroupId }.takeIf { it >= 0 } ?: 0
    /** 会话内可变副本：本窗口添加过的股票再次解析时也能标"已存在" */
    private val existingSet = existingSymbols.toMutableSet()
    /** 打开窗口时已存在的代码（小写）：只有它们可被截图导入覆盖，仅本次新加的不会误判为可覆盖 */
    private val initialExisting = existingSymbols.map { it.lowercase() }.toSet()

    private fun isImportable(s: ImportStatus) = s == ImportStatus.OK || s == ImportStatus.AMBIGUOUS

    private fun isActionable(c: ImportCandidate): Boolean =
        isImportable(c.status) || canOverwrite(c)

    /** 已存在行仅当来自截图且识别出完整数量/成本时才允许覆盖，避免缺失字段被默认值误改写 */
    private fun canOverwrite(c: ImportCandidate): Boolean {
        val qty = c.suggestedQty ?: return false
        val cost = c.suggestedCost ?: return false
        return qty.isFinite() && cost.isFinite() && c.status == ImportStatus.EXISTS &&
            c.fromScreenshot && c.symbol.lowercase() in initialExisting
    }

    /** 表格一行：校验结果 + 用户可编辑的选择/分组/成本/数量 */
    private inner class Row(var cand: ImportCandidate) {
        var done: Boolean = false
        var overwritten: Boolean = false
        /** 新添加（OK/AMBIGUOUS） */
        val addable: Boolean get() = !done && isImportable(cand.status)
        /** 已存在且来自截图识别（带识别出的成本/数量）：可勾选覆盖 */
        val overwriteable: Boolean get() = !done && canOverwrite(cand)
        val selectable: Boolean get() = addable || overwriteable
        var checked: Boolean = isActionable(cand)
        var groupIndex: Int = defaultGroupIndex
        var cost: String = cand.suggestedCost?.let { formatNumber(it) }
            ?: if (cand.price > 0) String.format("%.2f", cand.price) else "0"
        var qty: String = cand.suggestedQty?.let { formatNumber(it) } ?: "0"
    }

    private val rows  = mutableListOf<Row>()
    private val busy  = AtomicBoolean(false)

    private val pasteArea    = JTextArea(5, 40)
    private val parseBtn     = JButton(L10n.biParse)
    private val pickShotBtn  = JButton(L10n.biShotPick)
    private val pasteShotBtn = JButton(L10n.biShotPaste)
    private val shotHintLabel = JLabel(L10n.biShotNoApiKeyTip)
    private val statusLabel  = JLabel(" ")

    private val tableModel: DefaultTableModel = object : DefaultTableModel(
        arrayOf(L10n.biColCheck, L10n.colSymbol, L10n.colName, L10n.colCost, L10n.colQty, L10n.biColGroup, L10n.biColStatus), 0
    ) {
        override fun getRowCount(): Int = rows.size
        override fun getColumnClass(column: Int): Class<*> =
            if (column == 0) java.lang.Boolean::class.java else String::class.java
        override fun isCellEditable(row: Int, column: Int): Boolean {
            val r = rows.getOrNull(row) ?: return false
            return when (column) {
                0 -> r.selectable
                3, 4 -> r.selectable && r.checked
                5 -> r.addable
                else -> false
            }
        }
        override fun getValueAt(row: Int, col: Int): Any {
            val r = rows[row]
            return when (col) {
                0 -> r.checked
                1 -> r.cand.symbol
                2 -> r.cand.name
                3 -> r.cost
                4 -> r.qty
                5 -> groupNames.getOrElse(r.groupIndex) { "" }
                else -> statusText(r)
            }
        }
        override fun setValueAt(aValue: Any?, row: Int, col: Int) {
            val r = rows.getOrNull(row) ?: return
            when (col) {
                0 -> { r.checked = aValue as? Boolean ?: false; updateSummary() }
                3 -> r.cost = aValue?.toString() ?: ""
                4 -> r.qty  = aValue?.toString() ?: ""
                5 -> r.groupIndex = (aValue as? String)?.let { groupNames.indexOf(it) }.takeIf { it != null && it >= 0 } ?: r.groupIndex
            }
            if (col == 0) tableModel.fireTableRowsUpdated(row, row) else fireTableCellUpdated(row, col)
        }
    }

    private val table = JBTable(tableModel)

    init {
        title = L10n.dlgBatchImport
        init()
        isOKActionEnabled = false
        // OK = 添加当前勾选（窗口保持打开，可分批继续操作）；关闭用右侧按钮
        setOKButtonText(L10n.btnBatchImport)
        setCancelButtonText(L10n.btnClose)
    }

    override fun getPreferredFocusedComponent(): JComponent = pasteArea

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(BorderLayout(8, 6))
        panel.preferredSize = Dimension(760, 600)

        // ── 粘贴区 + 截图入口 ──
        val pastePanel = JPanel(BorderLayout(4, 4))
        pastePanel.add(JLabel(L10n.biPasteHint), BorderLayout.NORTH)
        pastePanel.add(JBScrollPane(pasteArea), BorderLayout.CENTER)
        val parseBar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0))
        parseBar.add(parseBtn)
        parseBar.add(pickShotBtn)
        parseBar.add(pasteShotBtn)
        parseBar.add(statusLabel)
        shotHintLabel.foreground = UiTheme.DIM_FG
        val shotSouthPanel = JPanel(BorderLayout(0, 2))
        shotSouthPanel.add(parseBar, BorderLayout.NORTH)
        shotSouthPanel.add(shotHintLabel, BorderLayout.SOUTH)
        pastePanel.add(shotSouthPanel, BorderLayout.SOUTH)
        panel.add(pastePanel, BorderLayout.NORTH)

        // ── 操作条 + 表格 ──
        setupTable()
        val selectValidBtn = JButton(L10n.biSelectAllValid)
        val clearBtn       = JButton(L10n.biClearAll)
        val assignCombo    = JComboBox(groupNames)
        selectValidBtn.addActionListener {
            rows.forEach { if (it.selectable) it.checked = true }
            if (rows.isNotEmpty()) tableModel.fireTableRowsUpdated(0, rows.size - 1)
            updateSummary()
        }
        clearBtn.addActionListener {
            rows.forEach { it.checked = false }
            if (rows.isNotEmpty()) tableModel.fireTableRowsUpdated(0, rows.size - 1)
            updateSummary()
        }
        // 变更下拉即把分组应用到当前勾选的所有行（覆盖行不分组）
        assignCombo.addActionListener {
            val idx = assignCombo.selectedIndex
            if (idx < 0 || rows.isEmpty()) return@addActionListener
            rows.forEach { if (it.checked && it.addable) it.groupIndex = idx }
            tableModel.fireTableRowsUpdated(0, rows.size - 1)
        }

        val listBar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0))
        listBar.add(selectValidBtn); listBar.add(clearBtn)
        listBar.add(Box.createHorizontalStrut(16))
        listBar.add(JLabel(L10n.biAssignChecked)); listBar.add(assignCombo)

        val center = JPanel(BorderLayout(0, 4))
        center.add(listBar, BorderLayout.NORTH)
        center.add(JBScrollPane(table), BorderLayout.CENTER)
        panel.add(center, BorderLayout.CENTER)

        updateShotButtons(nowBusy = false)
        parseBtn.addActionListener { doParse() }
        pickShotBtn.addActionListener { chooseScreenshotFile() }
        pasteShotBtn.addActionListener { importScreenshotFromClipboard(showHint = true) }
        installImagePasteShortcut()
        return panel
    }

    private fun setupTable() {
        val model = table.columnModel
        fun col(i: Int, width: Int) {
            model.getColumn(i).apply {
                preferredWidth = width
                maxWidth = if (i == 2) Int.MAX_VALUE else width + 40
            }
        }
        col(0, 50); col(1, 90); col(2, 160); col(3, 80); col(4, 70); col(5, 110); col(6, 150)

        // 分组列：下拉编辑；状态列：按校验结果着色 + 悬浮提示原文/同名候选
        model.getColumn(5).cellEditor = DefaultCellEditor(JComboBox(groupNames))
        model.getColumn(6).cellRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                t: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
            ): Component {
                val c = super.getTableCellRendererComponent(t, value, isSelected, hasFocus, row, column)
                val r = rows.getOrNull(t.convertRowIndexToModel(row))
                if (r != null && !isSelected) {
                    c.foreground = when (r.cand.status) {
                        ImportStatus.OK        -> if (r.cand.nameCorrected) Color(0xd6b355) else Color(0x66bb6a)
                        ImportStatus.NOT_FOUND -> UiTheme.DIM_FG
                        ImportStatus.EXISTS    -> Color(0xe0a040)
                        ImportStatus.AMBIGUOUS -> Color(0xe0a040)
                    }
                    toolTipText = buildString {
                        append(L10n.biTipRaw); append(r.cand.raw)
                        if (r.cand.alternates.isNotEmpty()) {
                            append("\n"); append(L10n.biTipAmbiguous); append(r.cand.alternates.joinToString(", "))
                        }
                    }
                }
                return c
            }
        }
        table.rowHeight = 24
        table.autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
    }

    // ── 文本解析 ──────────────────────────────────────────────────────────

    private fun doParse() {
        if (busy.get()) return
        val tokens = StockTextParser.parse(pasteArea.text)
        if (tokens.isEmpty()) {
            JOptionPane.showMessageDialog(contentPane, L10n.biParsedNoResult)
            return
        }
        startResolve(tokens, busyHeld = false, prefixStatus = null)
    }

    // ── 截图导入 ──────────────────────────────────────────────────────────

    private fun hasApiKey(): Boolean = StockliteState.getInstance().deepseekApiKey.trim().isNotEmpty()

    /** 截图按钮随 API Key / 忙碌状态启用或置灰；未配置 Key 时显示提示文案 */
    private fun updateShotButtons(nowBusy: Boolean) {
        val hasKey = hasApiKey()
        val tip = if (hasKey) null else L10n.biShotNoApiKeyTip
        pickShotBtn.isEnabled = !nowBusy && hasKey
        pasteShotBtn.isEnabled = !nowBusy && hasKey
        pickShotBtn.toolTipText = tip ?: L10n.biShotPickTip
        pasteShotBtn.toolTipText = tip ?: L10n.biShotPasteTip
        shotHintLabel.text = L10n.biShotNoApiKeyTip
        shotHintLabel.isVisible = !hasKey
    }

    private fun requireApiKey(): String? {
        val key = StockliteState.getInstance().deepseekApiKey.trim()
        if (key.isEmpty()) {
            showMessage(L10n.biShotNoApiKeyTip)
            return null
        }
        return key
    }

    private fun chooseScreenshotFile() {
        if (busy.get()) return
        val apiKey = requireApiKey() ?: return
        val chooser = JFileChooser().apply {
            dialogTitle = L10n.biShotPick
            fileSelectionMode = JFileChooser.FILES_ONLY
            isAcceptAllFileFilterUsed = false
            fileFilter = FileNameExtensionFilter("PNG / JPG / GIF / WebP / BMP", "png", "jpg", "jpeg", "gif", "webp", "bmp")
        }
        if (chooser.showOpenDialog(contentPane) != JFileChooser.APPROVE_OPTION) return
        val file: File = chooser.selectedFile ?: return
        recognizeImageAsync(apiKey) { ScreenshotImportService.prepareFromFile(file) }
    }

    private fun importScreenshotFromClipboard(showHint: Boolean) {
        if (busy.get()) return
        val image = readClipboardImage()
        if (image == null) {
            if (showHint) showMessage(L10n.biShotClipboardEmpty)
            return
        }
        val apiKey = requireApiKey() ?: return
        recognizeImageAsync(apiKey) { ScreenshotImportService.prepareFromBufferedImage(image) }
    }

    /** 粘贴框内 Ctrl+V：剪贴板有图片则走截图识别，否则执行普通文本粘贴 */
    private fun installImagePasteShortcut() {
        val mask = try { Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx } catch (_: Exception) { InputEvent.CTRL_DOWN_MASK }
        pasteArea.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_V, mask), "stocklitePasteImageOrText")
        pasteArea.actionMap.put("stocklitePasteImageOrText", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                val image = readClipboardImage()
                if (image == null) {
                    pasteArea.paste()
                    return
                }
                if (busy.get()) return
                val apiKey = requireApiKey() ?: return
                recognizeImageAsync(apiKey) { ScreenshotImportService.prepareFromBufferedImage(image) }
            }
        })
    }

    private fun readClipboardImage(): BufferedImage? = try {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        if (!clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor)) null
        else {
            val img = clipboard.getData(DataFlavor.imageFlavor) as? Image
            img?.let { toBufferedImage(it) }
        }
    } catch (_: Exception) { null }

    private fun toBufferedImage(img: Image): BufferedImage {
        if (img is BufferedImage) return img
        val w = img.getWidth(null).coerceAtLeast(1)
        val h = img.getHeight(null).coerceAtLeast(1)
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        g.drawImage(img, 0, 0, null)
        g.dispose()
        return out
    }

    /**
     * 后台线程：整理图片 → 调 DeepSeek 识别 → 回到 EDT 交给校验流程。
     * busy 在识别阶段由本方法持有，成功后直接转交给 startResolve（busyHeld = true）释放。
     */
    private fun recognizeImageAsync(apiKey: String, prepareImage: () -> PreparedImage?) {
        if (!busy.compareAndSet(false, true)) return
        setBusyUi(true)
        statusLabel.text = L10n.biShotRecognizing
        ApplicationManager.getApplication().executeOnPooledThread {
            val prepared = try { prepareImage() } catch (_: Exception) { null }
            if (prepared == null) {
                SwingUtilities.invokeLater {
                    finishBusy()
                    statusLabel.text = " "
                    showMessage(L10n.biShotBadImage, JOptionPane.WARNING_MESSAGE)
                }
                return@executeOnPooledThread
            }
            val result = ScreenshotImportService.recognize(prepared, apiKey)
            SwingUtilities.invokeLater {
                val err = result.error
                if (err != null) {
                    finishBusy()
                    statusLabel.text = err
                    showMessage(err, JOptionPane.WARNING_MESSAGE)
                    return@invokeLater
                }
                val tokens = ScreenshotImportService.toTokens(result.holdings)
                if (tokens.isEmpty()) {
                    finishBusy()
                    statusLabel.text = L10n.biShotEmpty
                    showMessage(L10n.biShotEmpty)
                    return@invokeLater
                }
                // busy 保持为 true，交给校验流程在完成后统一释放
                startResolve(tokens, busyHeld = true, prefixStatus = L10n.biShotRecognized(tokens.size))
            }
        }
    }

    // ── 解析 + 校验 ───────────────────────────────────────────────────────

    private fun startResolve(tokens: List<ParsedStockToken>, busyHeld: Boolean, prefixStatus: String?) {
        if (!busyHeld && !busy.compareAndSet(false, true)) return
        setBusyUi(true)
        statusLabel.text = "${L10n.biResolving} 0/${tokens.size}"
        ApplicationManager.getApplication().executeOnPooledThread {
            var resolveFailed = false
            val candidates = try {
                MarketDataService.resolveImportCandidates(tokens, existingSet) { done, total ->
                    SwingUtilities.invokeLater { statusLabel.text = "${L10n.biResolving} $done/$total" }
                }
            } catch (_: Exception) {
                resolveFailed = true
                emptyList()
            }
            SwingUtilities.invokeLater {
                if (resolveFailed) {
                    finishBusy()
                    statusLabel.text = L10n.biResolveFailed
                    showMessage(L10n.biResolveFailed, JOptionPane.WARNING_MESSAGE)
                    return@invokeLater
                }
                rows.clear()
                // 可操作（可添加/可覆盖）的排上面，未找到/仅已存在沉底（组内保持原顺序，排序稳定）
                candidates.sortedBy { !isActionable(it) }.forEach { rows.add(Row(it)) }
                tableModel.fireTableDataChanged()
                updateSummary()
                if (prefixStatus != null) statusLabel.text = "$prefixStatus · ${statusLabel.text}"
                if (tokens.size >= StockTextParser.MAX_ENTRIES)
                    statusLabel.text += "  ·  " + L10n.biTooMany.replace("{0}", StockTextParser.MAX_ENTRIES.toString())
                finishBusy()
            }
        }
    }

    private fun setBusyUi(nowBusy: Boolean) {
        parseBtn.isEnabled = !nowBusy
        updateShotButtons(nowBusy)
    }

    private fun finishBusy() {
        busy.set(false)
        setBusyUi(false)
    }

    private fun showMessage(text: String, type: Int = JOptionPane.INFORMATION_MESSAGE) {
        JOptionPane.showMessageDialog(contentPane, text, L10n.dlgBatchImport, type)
    }

    private fun updateSummary() {
        val addable     = rows.count { it.addable }
        val overwriteable = rows.count { it.overwriteable }
        val selected    = rows.count { it.selectable && it.checked }
        statusLabel.text = buildString {
            append("${L10n.biCheckedSummary} $addable")
            if (overwriteable > 0) append(" · ${L10n.biOverwriteSummary} $overwriteable")
            append(" · ${L10n.biSelectedSummary} $selected")
        }
        isOKActionEnabled = selected > 0
    }

    private fun statusText(r: Row): String = when {
        r.overwritten -> L10n.biStOverwritten
        r.overwriteable && r.checked -> L10n.biStExistsOverwrite
        r.cand.status == ImportStatus.OK        -> if (r.cand.nameCorrected) "${L10n.biStOk} · ${L10n.biStNameCorrected}" else L10n.biStOk
        r.cand.status == ImportStatus.NOT_FOUND -> L10n.biStNotFound
        r.cand.status == ImportStatus.EXISTS    -> L10n.biStExists
        else -> L10n.biStAmbiguous
    }

    // ── 确认添加（不关窗：可继续勾选下一批，按"关闭"退出）─────────────────

    override fun doOKAction() {
        val selected = rows.filter { it.selectable && it.checked }
        if (selected.isEmpty()) {
            showMessage(L10n.biNothingChecked)
            return
        }
        val addRows = selected.filter { it.addable }
        var overwriteRows = selected.filter { !it.addable }
        if (overwriteRows.isNotEmpty()) {
            val names = overwriteRows.joinToString("、") { r -> r.cand.name.ifBlank { r.cand.symbol } }
            val choice = JOptionPane.showOptionDialog(
                contentPane,
                L10n.biOverwriteConfirm(overwriteRows.size, names),
                L10n.dlgBatchImport,
                JOptionPane.DEFAULT_OPTION,
                JOptionPane.WARNING_MESSAGE,
                null,
                arrayOf(L10n.biBtnOverwrite, L10n.biBtnSkipExists, L10n.biBtnCancel),
                L10n.biBtnOverwrite
            )
            when (choice) {
                0 -> {}
                1 -> overwriteRows = emptyList()
                else -> return
            }
        }
        val processed = addRows + overwriteRows
        if (processed.isEmpty()) return
        val addItems = ArrayList<BatchImportItem>(addRows.size)
        val overwriteItems = ArrayList<BatchImportItem>(overwriteRows.size)
        for (r in processed) {
            val cost = r.cost.trim().toDoubleOrNull()
            val qty  = r.qty.trim().toDoubleOrNull()
            if (cost == null || qty == null) {
                showMessage(L10n.biBadNumber.replace("{0}", r.cand.name))
                return
            }
            if (cost < 0)  { showMessage(L10n.validationCostPositive()); return }
            if (qty  < 0)  { showMessage(L10n.validationQtyNotNegative()); return }
            val item = BatchImportItem(
                r.cand.symbol, r.cand.name,
                groups.getOrNull(r.groupIndex)?.id ?: defaultGroupId,
                cost, qty
            )
            if (r.addable) addItems.add(item) else overwriteItems.add(item)
        }
        if (addItems.isNotEmpty()) onImport(addItems)
        if (overwriteItems.isNotEmpty()) onOverwrite?.invoke(overwriteItems)
        // 已处理的行标"已存在/已覆盖"并沉底，方便继续勾选其余股票
        processed.forEach { existingSet.add(it.cand.symbol) }
        addRows.forEach {
            it.cand   = it.cand.copy(status = ImportStatus.EXISTS)
            it.checked = false
            it.done    = true
        }
        overwriteRows.forEach {
            it.checked    = false
            it.done       = true
            it.overwritten = true
        }
        rows.sortBy { !it.selectable }
        tableModel.fireTableDataChanged()
        updateSummary()
        val added = addItems.size
        val overwritten = overwriteItems.size
        val resultText = if (overwritten > 0) L10n.biAddedOverwritten(added, overwritten)
                         else L10n.biAdded.replace("{0}", added.toString())
        statusLabel.text = "$resultText · ${statusLabel.text}"
    }
}

private fun formatNumber(v: Double): String {
    if (!v.isFinite()) return "0"
    return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
}
