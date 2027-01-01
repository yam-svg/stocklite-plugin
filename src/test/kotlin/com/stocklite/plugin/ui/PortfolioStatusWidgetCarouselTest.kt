package com.stocklite.plugin.ui

import com.intellij.util.xmlb.XmlSerializer
import com.stocklite.plugin.state.StatusBarCarouselData
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.common.Fmt
import org.junit.Assert.assertEquals
import org.junit.Test

class PortfolioStatusWidgetCarouselTest {

    @Test
    fun normalizeCarouselIndexWrapsNegativeAndOverflow() {
        assertEquals(0, PortfolioStatusWidget.normalizeCarouselIndex(0, 0))
        assertEquals(0, PortfolioStatusWidget.normalizeCarouselIndex(3, 0))
        assertEquals(2, PortfolioStatusWidget.normalizeCarouselIndex(-1, 3))
        assertEquals(2, PortfolioStatusWidget.normalizeCarouselIndex(5, 3))
        assertEquals(1, PortfolioStatusWidget.normalizeCarouselIndex(-5, 3))
        assertEquals(0, PortfolioStatusWidget.normalizeCarouselIndex(-6, 3))
    }

    @Test
    fun formatCarouselRowWithQuote() {
        val row = PortfolioStatusWidget.CarouselRow(
            kind = StatusBarCarouselData.KIND_STOCK,
            symbol = "sh600519",
            name = "贵州茅台",
            price = 1523.4,
            changePct = 1.23,
            hasQuote = true
        )
        assertEquals(
            "贵州茅台 ${Fmt.price(1523.4)} ${Fmt.pct(1.23)}",
            PortfolioStatusWidget.formatCarouselRow(row)
        )
    }

    @Test
    fun formatCarouselRowMissingQuoteFallsBackToPlaceholder() {
        val noQuote = PortfolioStatusWidget.CarouselRow(
            kind = StatusBarCarouselData.KIND_FUTURE,
            symbol = "hf_NQ",
            name = "纳斯达克100",
            price = 0.0,
            changePct = 0.0,
            hasQuote = false
        )
        assertEquals("纳斯达克100 --", PortfolioStatusWidget.formatCarouselRow(noQuote))

        val zeroPriceWithBlankName = PortfolioStatusWidget.CarouselRow(
            kind = StatusBarCarouselData.KIND_GLOBAL,
            symbol = "GLOBAL_DJI",
            name = "  ",
            price = 0.0,
            changePct = 0.0,
            hasQuote = true
        )
        assertEquals("GLOBAL_DJI --", PortfolioStatusWidget.formatCarouselRow(zeroPriceWithBlankName))
    }

    @Test
    fun carouselItemsRoundTripThroughXmlSerializer() {
        val state = StockliteState()
        state.statusBarCarouselItems.add(StatusBarCarouselData().apply {
            kind = StatusBarCarouselData.KIND_STOCK
            symbol = "sh600519"
            createdAt = 111L
        })
        state.statusBarCarouselItems.add(StatusBarCarouselData().apply {
            kind = StatusBarCarouselData.KIND_FUTURE
            symbol = "hf_NQ"
            createdAt = 222L
        })
        state.statusBarCarouselItems.add(StatusBarCarouselData().apply {
            kind = StatusBarCarouselData.KIND_GLOBAL
            symbol = "GLOBAL_DJI"
            createdAt = 333L
        })

        val restored = XmlSerializer.deserialize(
            XmlSerializer.serialize(state),
            StockliteState::class.java
        )

        assertEquals(
            listOf(
                StatusBarCarouselData.KIND_STOCK to "sh600519",
                StatusBarCarouselData.KIND_FUTURE to "hf_NQ",
                StatusBarCarouselData.KIND_GLOBAL to "GLOBAL_DJI"
            ),
            restored.statusBarCarouselItems.map { it.kind to it.symbol }
        )
        assertEquals(listOf(111L, 222L, 333L), restored.statusBarCarouselItems.map { it.createdAt })
    }

    @Test
    fun carouselIntervalDefaultsToFiveSecondsAndClampsToMinimumThree() {
        val state = StockliteState()
        assertEquals(5, state.statusBarCarouselIntervalSec)
        assertEquals(5, state.effectiveCarouselIntervalSec())

        state.statusBarCarouselIntervalSec = 1
        assertEquals(3, state.effectiveCarouselIntervalSec())
        state.statusBarCarouselIntervalSec = 0
        assertEquals(3, state.effectiveCarouselIntervalSec())
        state.statusBarCarouselIntervalSec = 12
        assertEquals(12, state.effectiveCarouselIntervalSec())
        state.statusBarCarouselIntervalSec = 999
        assertEquals(60, state.effectiveCarouselIntervalSec())
    }

    @Test
    fun carouselIntervalRoundTripThroughXmlSerializer() {
        val state = StockliteState()
        state.statusBarCarouselIntervalSec = 9

        val restored = XmlSerializer.deserialize(
            XmlSerializer.serialize(state),
            StockliteState::class.java
        )
        assertEquals(9, restored.statusBarCarouselIntervalSec)
        assertEquals(9, restored.effectiveCarouselIntervalSec())
    }
}
