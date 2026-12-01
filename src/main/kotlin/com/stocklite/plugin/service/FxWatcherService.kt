package com.stocklite.plugin.service

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.CurrencyUtil
import com.stocklite.plugin.util.PortfolioCalc
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * 汇率后台轮询：仅当存在非人民币持仓且启用实时汇率时拉取，避免纯 A 股用户产生无谓请求。
 * 交互实时性由 FxRateService 的按需刷新兜底，本服务只负责跨面板/状态栏的持续更新。
 */
class FxWatcherService : Disposable {

    private val pollTimer = Timer(0) { poll() }.also { it.isRepeats = false }

    init {
        // 与持仓状态栏轮询错开：启动后 25 秒首次拉取
        Timer(25_000) { poll() }.also { it.isRepeats = false; it.start() }
    }

    private fun poll() {
        runCatching {
            val st = StockliteState.getInstance()
            if (!needsRates(st) || FxRateService.isFresh()) {
                scheduleNext()
                return
            }
            ApplicationManager.getApplication().executeOnPooledThread {
                runCatching { FxRateService.refreshNow() }
                SwingUtilities.invokeLater { scheduleNext() }
            }
        }.onFailure { scheduleNext() }
    }

    private fun needsRates(st: StockliteState): Boolean =
        st.fxEnabled && st.fxMode != "MANUAL" &&
            st.stocks.any { it.quantity > 0 && CurrencyUtil.isNonCny(PortfolioCalc.currencyOf(it.symbol)) }

    private fun scheduleNext() {
        val st = StockliteState.getInstance()
        // 无非人民币持仓时放宽到 5 分钟，仍保留恢复能力（新增港股/美股后自动提速）
        pollTimer.initialDelay = if (needsRates(st)) 60_000 else 300_000
        pollTimer.restart()
    }

    override fun dispose() {
        pollTimer.stop()
    }

    companion object {
        fun getInstance(): FxWatcherService =
            ApplicationManager.getApplication().getService(FxWatcherService::class.java)
    }
}
