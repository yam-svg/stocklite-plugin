package com.stocklite.plugin.util

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * 交易日期/时间的解析与格式化，统一按北京时间。
 * 交易时间可选：留空表示只精确到日（tradeAt 为当天 0 点，兼容旧记录），
 * 填写后 tradeAt 携带具体时刻，供分时图 B/S 标记精确定位。
 */
object TradeTimeUtil {

    val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")

    private val DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")
    private val DATETIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun today(): LocalDate = LocalDate.now(SHANGHAI)

    fun now(): ZonedDateTime = ZonedDateTime.now(SHANGHAI)

    fun parseDate(text: String): LocalDate? = try {
        LocalDate.parse(text.trim(), DATE_FMT)
    } catch (_: Exception) {
        null
    }

    /**
     * 解析可选交易时间，空白视为 00:00（只精确到日）。
     * 兼容 "9:30" / "09:30" / "930" / "0930" 与全角冒号；非法输入返回 null。
     */
    fun parseTime(text: String): LocalTime? {
        val t = text.trim().replace('：', ':')
        if (t.isEmpty()) return LocalTime.MIDNIGHT
        return try {
            if (':' in t) {
                val parts = t.split(':')
                if (parts.size != 2) null
                else LocalTime.of(parts[0].toInt(), parts[1].toInt())
            } else {
                if (t.length !in 3..4 || t.any { !it.isDigit() }) null
                else {
                    val v = t.toInt()
                    LocalTime.of(v / 100, v % 100)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun toEpochMs(date: LocalDate, time: LocalTime): Long =
        date.atTime(time).atZone(SHANGHAI).toInstant().toEpochMilli()

    /** 记录是否带具体成交时刻（非当天 0 点） */
    fun hasTimeOfDay(ms: Long): Boolean =
        ms > 0 && Instant.ofEpochMilli(ms).atZone(SHANGHAI).toLocalTime() != LocalTime.MIDNIGHT

    fun formatDate(ms: Long): String = DATE_FMT.format(Instant.ofEpochMilli(ms).atZone(SHANGHAI))

    fun formatDate(date: LocalDate): String = DATE_FMT.format(date)

    fun formatTime(ms: Long): String = TIME_FMT.format(Instant.ofEpochMilli(ms).atZone(SHANGHAI))

    fun formatTime(time: LocalTime): String = TIME_FMT.format(time)

    /** 带时刻显示 "yyyy-MM-dd HH:mm"，否则只显示日期 */
    fun formatDateTime(ms: Long): String {
        val zdt = Instant.ofEpochMilli(ms).atZone(SHANGHAI)
        return if (hasTimeOfDay(ms)) DATETIME_FMT.format(zdt) else DATE_FMT.format(zdt)
    }
}
