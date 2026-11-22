package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.stocklite.plugin.util.L10n
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea

/**
 * 聊天室协议与风险提示：开启聊天室或远程协议版本更新后必须重新同意。
 *
 * 文案优先取远程配置（notice_text），取不到用内置版本；
 * 对话框只是合规动作，不构成任何法律豁免，规则由服务端过滤与封禁兜底。
 */
class ChatAgreementDialog(
    private val version: String,
    private val noticeText: String
) : DialogWrapper(null, true) {

    private val agreeBox = JBCheckBox(L10n.chatAgreeCheckbox)

    init {
        title = L10n.chatNoticeTitle
        init()
        setOKButtonText(L10n.chatAgreeAndEnable)
        setCancelButtonText(L10n.btnClose)
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, 8)).apply {
            border = BorderFactory.createEmptyBorder(4, 8, 0, 8)
            preferredSize = Dimension(540, 470)
        }

        val text = JTextArea(noticeText).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
            caretPosition = 0
        }
        root.add(JBScrollPane(text).apply {
            border = BorderFactory.createLineBorder(com.intellij.ui.JBColor(
                java.awt.Color(0xD0D4DA), java.awt.Color(0x4A4D51)))
        }, BorderLayout.CENTER)

        val footer = JPanel(BorderLayout()).apply {
            add(agreeBox, BorderLayout.NORTH)
            add(JLabel("<html><font color='gray' size='2'>${L10n.chatNoticeVersionLabel}: $version</font></html>"),
                BorderLayout.SOUTH)
        }
        root.add(footer, BorderLayout.SOUTH)

        agreeBox.addActionListener {
            setErrorText(null)
            // 首次校验失败后平台会禁用 OK，且只在"校验结果变化"时恢复；
            // setErrorText(null) 已把结果置空，后续轮询不会再触发恢复，需在此手动启用
            if (agreeBox.isSelected) setOKActionEnabled(true)
        }
        return root
    }

    override fun doValidate(): com.intellij.openapi.ui.ValidationInfo? {
        return if (!agreeBox.isSelected) {
            com.intellij.openapi.ui.ValidationInfo(L10n.chatAgreeRequired)
        } else null
    }
}
