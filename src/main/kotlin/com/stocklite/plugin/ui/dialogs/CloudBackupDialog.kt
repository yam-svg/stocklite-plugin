package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.stocklite.plugin.service.BackupPayloadCodec
import com.stocklite.plugin.service.BackupPayloadCodec.BackupFormatException
import com.stocklite.plugin.service.BackupPayloadCodec.Reason
import com.stocklite.plugin.service.BackupService
import com.stocklite.plugin.service.BackupService.BackupInfo
import com.stocklite.plugin.service.BackupService.Outcome
import com.stocklite.plugin.service.FxRateService
import com.stocklite.plugin.state.StockliteDataStore
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.EnvInfo
import com.stocklite.plugin.util.L10n
import org.json.JSONObject
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * 云端备份 / 恢复对话框。
 *
 * - 备份：按大项勾选编码后上传到 feedback-relay（设备号识别，单槽覆盖），成功后展示备份码；
 * - 恢复：输入备份码拉取 payload，确认后整块覆盖本机对应大项并刷新全部界面；
 *   恢复前把本机全量大项快照写入数据目录 `restore-undo.json`，支持一键撤销；
 * - 所有网络请求在后台线程执行，EDT 只做 UI 更新；关闭对话框后不再回写 UI。
 */
class CloudBackupDialog : DialogWrapper(true) {

    private val sectionChecks = LinkedHashMap<String, JBCheckBox>()
    private val codeField = JBTextField()
    private val copyBtn = JButton(L10n.cloudBtnCopy)
    private val viewCodeBtn = JButton(L10n.cloudBtnViewCode)
    private val backupBtn = JButton(L10n.cloudBtnBackup)
    private val deleteBtn = JButton(L10n.cloudBtnDelete)
    private val restoreField = JBTextField()
    private val restoreBtn = JButton(L10n.cloudBtnRestore)
    private val undoBtn = JButton(L10n.cloudUndoBtn)
    // 用空格占位：空 JLabel 首选高度为 0，内容出现后增高会挤占中央面板导致底部被裁切
    private val metaLabel = JLabel(" ")
    private val statusLabel = JLabel(" ")

    private var busy = false
    private var currentCode = ""
    private var undoAvailable = false
    @Volatile private var closed = false

    init {
        title = L10n.cloudBackupTitle
        init()
        setOKButtonText(L10n.btnClose)
    }

    override fun dispose() {
        closed = true
        super.dispose()
    }

    override fun createActions() = arrayOf(okAction)

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, 8)).apply {
            border = BorderFactory.createEmptyBorder(8, 12, 4, 12)
        }

        val form = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            alignmentX = Component.LEFT_ALIGNMENT
        }

        val checksPanel = JPanel(GridLayout(0, 2, 8, 4)).apply {
            border = BorderFactory.createTitledBorder(L10n.cloudSectionsTitle)
        }
        // 与设置页标题一一对应的大项；勾选即整块同步，无需再单独勾选小项
        val sectionDefs = listOf(
            Triple(BackupPayloadCodec.SECTION_HOLDINGS, L10n.cloudSecHoldings, L10n.cloudSecHoldingsTip),
            Triple(BackupPayloadCodec.SECTION_LANGUAGE, L10n.cloudSecLanguage, L10n.cloudSecLanguageTip),
            Triple(BackupPayloadCodec.SECTION_COLORS, L10n.cloudSecColors, L10n.cloudSecColorsTip),
            Triple(BackupPayloadCodec.SECTION_REFRESH, L10n.cloudSecRefresh, L10n.cloudSecRefreshTip),
            Triple(BackupPayloadCodec.SECTION_FEATURES, L10n.cloudSecFeatures, L10n.cloudSecFeaturesTip),
            Triple(BackupPayloadCodec.SECTION_CAROUSEL, L10n.cloudSecCarousel, L10n.cloudSecCarouselTip),
            Triple(BackupPayloadCodec.SECTION_AI, L10n.cloudSecAi, L10n.cloudSecAiTip),
            Triple(BackupPayloadCodec.SECTION_AI_ENHANCE, L10n.cloudSecAiEnhance, L10n.cloudSecAiEnhanceTip),
            Triple(BackupPayloadCodec.SECTION_STOCK_COLUMNS, L10n.cloudSecStockCols, L10n.cloudSecStockColsTip),
            Triple(BackupPayloadCodec.SECTION_FUND_COLUMNS, L10n.cloudSecFundCols, L10n.cloudSecFundColsTip),
            Triple(BackupPayloadCodec.SECTION_FX, L10n.cloudSecFx, L10n.cloudSecFxTip),
            Triple(BackupPayloadCodec.SECTION_COST_BASIS, L10n.cloudSecCostBasis, L10n.cloudSecCostBasisTip),
            Triple(BackupPayloadCodec.SECTION_TRADE_FEE, L10n.cloudSecTradeFee, L10n.cloudSecTradeFeeTip),
            Triple(BackupPayloadCodec.SECTION_MARKET, L10n.cloudSecMarket, L10n.cloudSecMarketTip),
            Triple(BackupPayloadCodec.SECTION_OTHER, L10n.cloudSecOther, L10n.cloudSecOtherTip),
        )
        for ((key, label, tip) in sectionDefs) {
            val cb = JBCheckBox(label).apply {
                isSelected = true
                toolTipText = tip
                addActionListener { updateUi() }
            }
            sectionChecks[key] = cb
            checksPanel.add(cb)
        }
        form.add(stretch(checksPanel))
        form.add(Box.createVerticalStrut(8))

        // ── 备份区 ──
        val codePanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createTitledBorder(L10n.cloudBackupSection)
        }
        codeField.apply {
            isEditable = false
            columns = 20
            font = Font(Font.MONOSPACED, Font.BOLD, 14)
            horizontalAlignment = JTextField.CENTER
        }
        codePanel.add(row(JLabel(L10n.cloudCodeLabel), codeField, copyBtn, viewCodeBtn))
        metaLabel.foreground = JBColor.GRAY
        codePanel.add(row(metaLabel))
        codePanel.add(row(backupBtn, deleteBtn))
        form.add(stretch(codePanel))
        form.add(Box.createVerticalStrut(8))

        // ── 恢复区 ──
        val restorePanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createTitledBorder(L10n.cloudRestoreSection)
        }
        restoreField.apply {
            columns = 20
            font = Font(Font.MONOSPACED, Font.PLAIN, 13)
            emptyText.text = L10n.cloudRestorePlaceholder
            document.addDocumentListener(object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent?) = updateUi()
                override fun removeUpdate(e: DocumentEvent?) = updateUi()
                override fun changedUpdate(e: DocumentEvent?) = updateUi()
            })
        }
        restorePanel.add(row(JLabel(L10n.cloudRestoreCodeLabel), restoreField, restoreBtn))
        val undoHint = JLabel(L10n.cloudUndoHint).apply {
            foreground = JBColor.GRAY
            font = font.deriveFont(font.size2D - 1f)
        }
        restorePanel.add(row(undoBtn, undoHint))
        form.add(stretch(restorePanel))

        root.add(form, BorderLayout.CENTER)

        statusLabel.foreground = JBColor.GRAY
        root.add(JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(0, 2, 0, 2)
            add(statusLabel, BorderLayout.WEST)
        }, BorderLayout.SOUTH)

        backupBtn.addActionListener { doBackup() }
        deleteBtn.addActionListener { doDelete() }
        copyBtn.addActionListener { copyCode() }
        viewCodeBtn.addActionListener { loadInfo(initial = false) }
        restoreBtn.addActionListener { doRestore() }
        restoreField.addActionListener { doRestore() }
        undoBtn.addActionListener { doUndo() }

        undoAvailable = try { Files.isRegularFile(undoFile()) } catch (_: Throwable) { false }
        updateUi()
        // 只固定宽度，高度按预留好单行文字后的内容自适应，避免底部裁切或大片空白
        root.preferredSize = Dimension(680, root.preferredSize.height)
        SwingUtilities.invokeLater { if (!closed) loadInfo(initial = true) }
        return root
    }

    // ── UI 工具 ──

    private fun row(vararg comps: Component): JPanel =
        JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).also { p ->
            comps.forEach { p.add(it) }
        }

    /** BoxLayout(Y) 默认按首选宽度摆放子面板，这里放宽最大宽度让面板铺满对话框 */
    private fun stretch(panel: JPanel): JPanel {
        panel.alignmentX = Component.LEFT_ALIGNMENT
        panel.maximumSize = Dimension(Int.MAX_VALUE, panel.preferredSize.height)
        return panel
    }

    private fun setStatus(text: String, error: Boolean) {
        statusLabel.text = text.ifEmpty { " " }
        statusLabel.foreground = if (error) JBColor.RED else JBColor.GRAY
        statusLabel.toolTipText = text.ifEmpty { null }
    }

    private fun updateUi() {
        val hasCode = currentCode.isNotBlank()
        backupBtn.isEnabled = !busy && sectionChecks.values.any { it.isSelected }
        deleteBtn.isEnabled = !busy && hasCode
        copyBtn.isEnabled = !busy && hasCode
        viewCodeBtn.isEnabled = !busy
        restoreBtn.isEnabled = !busy && restoreField.text.isNotBlank()
        undoBtn.isEnabled = !busy && undoAvailable
        sectionChecks.values.forEach { it.isEnabled = !busy }
        restoreField.isEnabled = !busy
    }

    private fun showCode(code: String) {
        currentCode = code
        codeField.text = code
        updateUi()
    }

    private fun showMeta(info: BackupInfo) {
        val parts = ArrayList<String>()
        val time = formatTime(info.updatedAt.ifBlank { info.createdAt })
        if (time.isNotBlank()) parts.add(time)
        if (info.pluginVersion.isNotBlank()) parts.add("v" + info.pluginVersion)
        val sections = info.sections.mapNotNull { sectionLabel(it) }.joinToString(L10n.cloudListSep)
        if (sections.isNotBlank()) parts.add(sections)
        val full = L10n.cloudMetaPrefix + parts.joinToString(" · ")
        metaLabel.text = if (full.length <= 52) full else full.take(51) + "…"
        metaLabel.toolTipText = full
    }

    private fun sectionLabel(key: String): String? = when (key) {
        BackupPayloadCodec.SECTION_HOLDINGS -> L10n.cloudSecHoldings
        BackupPayloadCodec.SECTION_LANGUAGE -> L10n.cloudSecLanguage
        BackupPayloadCodec.SECTION_COLORS -> L10n.cloudSecColors
        BackupPayloadCodec.SECTION_REFRESH -> L10n.cloudSecRefresh
        BackupPayloadCodec.SECTION_FEATURES -> L10n.cloudSecFeatures
        BackupPayloadCodec.SECTION_CAROUSEL -> L10n.cloudSecCarousel
        BackupPayloadCodec.SECTION_AI -> L10n.cloudSecAi
        BackupPayloadCodec.SECTION_AI_ENHANCE -> L10n.cloudSecAiEnhance
        BackupPayloadCodec.SECTION_STOCK_COLUMNS -> L10n.cloudSecStockCols
        BackupPayloadCodec.SECTION_FUND_COLUMNS -> L10n.cloudSecFundCols
        BackupPayloadCodec.SECTION_FX -> L10n.cloudSecFx
        BackupPayloadCodec.SECTION_COST_BASIS -> L10n.cloudSecCostBasis
        BackupPayloadCodec.SECTION_TRADE_FEE -> L10n.cloudSecTradeFee
        BackupPayloadCodec.SECTION_MARKET -> L10n.cloudSecMarket
        BackupPayloadCodec.SECTION_OTHER -> L10n.cloudSecOther
        else -> null
    }

    private fun formatTime(raw: String): String {
        if (raw.isBlank()) return ""
        return try {
            val inst = Instant.parse(raw)
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(inst)
        } catch (_: Exception) {
            raw.take(16).replace('T', ' ')
        }
    }

    // ── 异步执行 ──

    private fun <T> launch(
        working: String,
        onFailureMessage: String = L10n.cloudNetError,
        task: () -> T,
        finish: (T) -> Unit
    ) {
        if (busy || closed) return
        busy = true
        if (working.isNotEmpty()) setStatus(working, false)
        updateUi()
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching(task)
            // 必须用 SwingUtilities 投递回 EDT：ApplicationManager.invokeLater 默认按 NON_MODAL
            // 排队，模态对话框打开期间会被阻塞，直到关闭后回调又被丢弃，导致结果永远不显示。
            SwingUtilities.invokeLater {
                if (closed) return@invokeLater
                busy = false
                result.fold(
                    onSuccess = { value ->
                        try {
                            finish(value)
                        } catch (e: Throwable) {
                            setStatus(L10n.cloudRequestFailed + " " + e.message.orEmpty(), true)
                        }
                    },
                    onFailure = { err ->
                        setStatus((onFailureMessage + " " + err.message.orEmpty()).trim(), true)
                    }
                )
                updateUi()
            }
        }
    }

    private fun errorText(f: Outcome.Failure): String = when {
        f.status == -1 -> L10n.cloudNetError
        f.status == 429 -> L10n.cloudRateLimited
        f.status == 413 || f.error == "payload_too_large" -> L10n.cloudPayloadTooLarge
        f.status == 404 || f.error == "invalid_code" -> L10n.cloudRestoreNotFound
        else -> L10n.cloudRequestFailed + " (${f.status}${if (f.error.isNotBlank()) " ${f.error}" else ""})"
    }

    // ── 备份 ──

    private fun doBackup() {
        val selected = BackupPayloadCodec.SECTION_KEYS.filter { sectionChecks[it]?.isSelected == true }
        if (selected.isEmpty()) {
            setStatus(L10n.cloudNoSectionSelected, true)
            return
        }
        launch(L10n.cloudUploading, task = {
            val state = StockliteState.getInstance()
            val payload = state.mutation {
                BackupPayloadCodec.encode(state, selected, EnvInfo.pluginVersion())
            }
            BackupService.upload(payload, selected)
        }) { outcome ->
            when (outcome) {
                is Outcome.Success -> {
                    showCode(outcome.value.code)
                    showMeta(outcome.value)
                    setStatus(L10n.cloudBackupSuccess, false)
                    codeField.requestFocusInWindow()
                    codeField.selectAll()
                }
                is Outcome.Failure -> setStatus(errorText(outcome), true)
            }
        }
    }

    private fun loadInfo(initial: Boolean) {
        launch(if (initial) "" else L10n.cloudLoading, task = { BackupService.fetchInfo() }) { outcome ->
            when (outcome) {
                is Outcome.Success -> {
                    val info = outcome.value
                    if (info == null) {
                        showCode("")
                        metaLabel.text = L10n.cloudNoBackup
                        metaLabel.toolTipText = null
                        if (!initial) setStatus(L10n.cloudNoBackup, false)
                    } else {
                        showCode(info.code)
                        showMeta(info)
                        if (!initial) setStatus(L10n.cloudViewSuccess, false)
                    }
                }
                is Outcome.Failure -> if (!initial) setStatus(errorText(outcome), true)
            }
        }
    }

    private fun copyCode() {
        val code = currentCode.ifBlank { codeField.text }
        if (code.isBlank()) return
        try {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(code), null)
            setStatus(L10n.cloudCodeCopied, false)
        } catch (_: Throwable) {
        }
    }

    private fun doDelete() {
        if (currentCode.isBlank()) return
        val ok = Messages.showYesNoDialog(
            contentPanel, L10n.cloudDeleteConfirmText, L10n.cloudDeleteConfirmTitle, Messages.getWarningIcon()
        ) == Messages.YES
        if (!ok) return
        launch(L10n.cloudDeleting, task = { BackupService.deleteCloud() }) { outcome ->
            when (outcome) {
                is Outcome.Success -> {
                    showCode("")
                    metaLabel.text = L10n.cloudNoBackup
                    metaLabel.toolTipText = null
                    setStatus(L10n.cloudDeleted, false)
                }
                is Outcome.Failure -> setStatus(errorText(outcome), true)
            }
        }
    }

    // ── 恢复 ──

    private fun doRestore() {
        val raw = restoreField.text.trim()
        if (raw.isEmpty()) {
            setStatus(L10n.cloudRestoreCodeRequired, true)
            return
        }
        launch(L10n.cloudRestoring, task = { BackupService.restore(raw) }) { outcome ->
            when (outcome) {
                is Outcome.Failure -> setStatus(errorText(outcome), true)
                is Outcome.Success -> confirmAndApply(outcome.value, isUndo = false)
            }
        }
    }

    private fun confirmAndApply(data: BackupService.RestoreData, isUndo: Boolean) {
        val payload = data.payload
        try {
            BackupPayloadCodec.validate(payload)
        } catch (e: BackupFormatException) {
            setStatus(
                when (e.reason) {
                    Reason.UNSUPPORTED_VERSION -> L10n.cloudRestoreUnsupported
                    Reason.INVALID_FORMAT -> L10n.cloudRestoreInvalid
                },
                true
            )
            return
        }
        val keys = BackupPayloadCodec.presentSections(payload)
        val sectionNames = keys.mapNotNull { sectionLabel(it) }.joinToString(L10n.cloudListSep)
        val info = data.info
        val time = formatTime(info.updatedAt.ifBlank { info.createdAt })
        val message = if (isUndo) {
            L10n.cloudUndoConfirmMsg(sectionNames)
        } else {
            L10n.cloudRestoreConfirmMsg(time, info.pluginVersion, sectionNames)
        }
        val title = if (isUndo) L10n.cloudUndoConfirmTitle else L10n.cloudRestoreConfirmTitle
        val ok = Messages.showYesNoDialog(contentPanel, message, title, Messages.getQuestionIcon()) == Messages.YES
        if (!ok) {
            setStatus(L10n.cloudRestoreCancelled, false)
            return
        }
        // 恢复前保存本机全量大项快照（仅非撤销操作；快照在后台线程落盘）
        val snapshot = if (isUndo) null else buildUndoSnapshot()
        launch(
            L10n.cloudRestoring,
            onFailureMessage = L10n.cloudRestoreFailed,
            task = {
                if (snapshot != null) writeUndoSnapshot(snapshot)
                val state = StockliteState.getInstance()
                val applied = state.mutation {
                    val keysApplied = BackupPayloadCodec.applyTo(state, payload)
                    if (BackupPayloadCodec.SECTION_HOLDINGS in keysApplied ||
                        BackupPayloadCodec.SECTION_TRADE_FEE in keysApplied
                    ) {
                        state.recalcAllFromTradeRecords()
                    }
                    keysApplied
                }
                // 广播全部变更（语言/列/开关/隐秘模式/数据等）；即使对话框已关闭也要刷新
                // 主界面，故直接投递到 EDT（SwingUtilities 不受模态弹窗阻塞），不依赖对话框存活
                SwingUtilities.invokeLater {
                    if (BackupPayloadCodec.SECTION_FX in applied) {
                        runCatching { FxRateService.onSettingsChanged() }
                    }
                    state.notifyAllChanged()
                }
                applied
            }
        ) { _ ->
            if (isUndo) {
                deleteUndoSnapshot()
                undoAvailable = false
                setStatus(L10n.cloudUndoSucceeded, false)
            } else {
                undoAvailable = true
                setStatus("", false)
                restoreField.text = ""
                Messages.showInfoMessage(contentPanel, L10n.cloudRestoreSuccess, L10n.cloudRestoreSuccessTitle)
                return@launch
            }
            restoreField.text = ""
        }
    }

    private fun doUndo() {
        val file = undoFile()
        if (!Files.isRegularFile(file)) {
            undoAvailable = false
            setStatus(L10n.cloudUndoUnavailable, true)
            return
        }
        val payload = try {
            JSONObject(Files.readString(file, StandardCharsets.UTF_8))
        } catch (_: Throwable) {
            null
        }
        if (payload == null) {
            setStatus(L10n.cloudUndoUnavailable, true)
            return
        }
        confirmAndApply(BackupService.RestoreData(payload, BackupInfo()), isUndo = true)
    }

    // ── 恢复前快照 ──

    private fun undoFile(): Path =
        StockliteDataStore.getInstance().dataDirPath().resolve("restore-undo.json")

    private fun buildUndoSnapshot(): String? = try {
        val state = StockliteState.getInstance()
        state.mutation {
            BackupPayloadCodec.encode(state, BackupPayloadCodec.SECTION_KEYS, EnvInfo.pluginVersion()).toString()
        }
    } catch (_: Throwable) {
        null
    }

    private fun writeUndoSnapshot(text: String) {
        try {
            val file = undoFile()
            Files.createDirectories(file.parent)
            Files.writeString(file, text, StandardCharsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    private fun deleteUndoSnapshot() {
        try {
            Files.deleteIfExists(undoFile())
        } catch (_: Throwable) {
        }
    }
}
