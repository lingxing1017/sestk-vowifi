package com.furwolf.openvowifi.ui.screens

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object RelativeTimeFormatter {
    private val timeOnly = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val monthDayTime = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)

    fun format(
        timestampMs: Long,
        todayPrefix: String = "",
        zone: ZoneId = ZoneId.systemDefault(),
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val target = Instant.ofEpochMilli(timestampMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return if (target.toLocalDate() == today) {
            "$todayPrefix${timeOnly.format(target)}"
        } else {
            monthDayTime.format(target)
        }
    }
}
