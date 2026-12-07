package com.halo.expressassistant.data

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** Domestic delivery estimates use Beijing time, independently of the phone's timezone. */
object DeliveryEta {
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    fun now(): ZonedDateTime = ZonedDateTime.now(zone)

    const val PERIOD = "凌晨|早上|上午|中午|下午|傍晚|晚上"
    const val DATE = "(?:\\d{4}[-/年])?\\d{1,2}(?:月|[-/])\\d{1,2}[日号]?|今天|今日|明天|明日|后天|今晚"
    private val datePattern = Regex("(?:(\\d{4})[-/年])?(\\d{1,2})(?:月|[-/])(\\d{1,2})[日号]?")
    private val relativePattern = Regex("今天|今日|明天|明日|后天|今晚")
    private val clock = Regex("(?:($PERIOD)\\s*)?(\\d{1,2})(?:[:：](\\d{2})(?:[:：]\\d{2})?|[点时](?:半|\\d{1,2}分|整)?)")
    private val range = Regex("(?:($PERIOD)\\s*)?(\\d{1,2})(?:[:：](\\d{2})|[点时])?\\s*[-–—~～至到]\\s*(?:($PERIOD)\\s*)?(\\d{1,2})(?:[:：](\\d{2})|[点时])")

    data class Value(
        val date: LocalDate,
        val hour: Int? = null,
        val endHour: Int? = null,
        val before: Boolean = false,
        val approximate: Boolean = false,
        val period: String = ""
    ) {
        val hasHour: Boolean get() = hour != null

        fun lastHour(): LocalDateTime? {
            val start = hour ?: return null
            val end = endHour ?: start
            return date.plusDays(if (end == 24 || endHour != null && end < start) 1 else 0)
                .atTime(end % 24, 0)
        }

        private fun clockText(): String = when {
            endHour != null -> "${hour}–${endHour}时"
            hour != null -> "${hour}时"
            else -> period
        } + when {
            before -> "前"
            approximate && hasHour -> "左右"
            else -> ""
        }

        fun text(): String = "${date.monthValue}月${date.dayOfMonth}日" + clockText()
        fun storage(): String = date.toString() + " " + clockText() + "送达"
        internal fun cardText(past: Boolean): String {
            val label = if (past) "已过" else "预计"
            return "$label ${date.monthValue}月${date.dayOfMonth}日\n${clockText()}"
        }

        /** Numeric dates leave room for the hour even in an eight-column widget. */
        fun compact(narrow: Boolean = false): String = when {
            narrow && endHour != null -> "${date.monthValue}/${date.dayOfMonth}≤${endHour}"
            narrow && hour != null -> "${date.monthValue}/${date.dayOfMonth}${if (before) "<" else " "}${hour}"
            endHour != null -> "${date.monthValue}/${date.dayOfMonth} ${hour}–${endHour}"
            hour != null -> "${date.monthValue}/${date.dayOfMonth} ${hour}时" + if (before) "前" else ""
            else -> "${date.monthValue}/${date.dayOfMonth}"
        }
    }

    fun parse(text: String, reference: ZonedDateTime = now()): Value? {
        val input = text.trim()
        if (input.isBlank() || Regex("发货|出库|揽收|(?<!完成)派送").containsMatchIn(input)) return null
        val offsetTime = Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d+)?)?(?:Z|[+-]\\d{2}:\\d{2})").find(input)
        if (offsetTime != null) {
            val time = runCatching { OffsetDateTime.parse(offsetTime.value).atZoneSameInstant(zone) }.getOrNull() ?: return null
            return Value(time.toLocalDate(), time.hour, approximate = time.minute != 0)
        }
        val ref = reference.withZoneSameInstant(zone)
        val absolute = datePattern.find(input)
        val relative = relativePattern.find(input)
        val useRelative = relative != null && (absolute == null || relative.range.first < absolute.range.first)
        val date: LocalDate
        val endIndex: Int
        try {
            if (useRelative) {
                date = ref.toLocalDate().plusDays(when (relative!!.value) {
                    "明天", "明日" -> 1
                    "后天" -> 2
                    else -> 0
                })
                endIndex = relative.range.last + 1
            } else {
                absolute ?: return null
                val year = absolute.groupValues[1].toIntOrNull()
                val month = absolute.groupValues[2].toInt()
                val day = absolute.groupValues[3].toInt()
                date = if (year != null) LocalDate.of(year, month, day) else
                    (ref.year - 1..ref.year + 1).mapNotNull { y ->
                        runCatching { LocalDate.of(y, month, day) }.getOrNull()
                    }.minByOrNull { abs(ChronoUnit.DAYS.between(ref.toLocalDate(), it)) } ?: return null
                endIndex = absolute.range.last + 1
            }
        } catch (_: RuntimeException) { return null }
        val tail = input.substring(endIndex).replace(Regex("[（(](?:周|星期)[^）)]*[）)]"), "")
        val before = Regex("(?:之前|前)(?!后)").containsMatchIn(tail)
        val period = Regex(PERIOD).find(tail)?.value.orEmpty()
        val r = range.find(tail)
        if (r != null) {
            val from = hour(r.groupValues[2], r.groupValues[1]) ?: return null
            val to = hour(r.groupValues[5], r.groupValues[4].ifBlank { r.groupValues[1] }) ?: return null
            if (!validMinute(r.groupValues[3]) || !validMinute(r.groupValues[6])) return null
            if (from == 24 && r.groupValues[3].ifBlank { "0" }.toInt() != 0 ||
                to == 24 && r.groupValues[6].ifBlank { "0" }.toInt() != 0) return null
            return Value(date, from, to, before = before)
        }
        val c = clock.find(tail)
        if (c != null) {
            val h = hour(c.groupValues[2], c.groupValues[1]) ?: return null
            val minute = c.groupValues[3].ifBlank {
                Regex("[点时](\\d{1,2})分").find(c.value)?.groupValues?.get(1).orEmpty()
            }
            if (!validMinute(minute) || h == 24 && minute.ifBlank { "0" }.toInt() != 0) return null
            // Hour granularity: a platform minute value remains an approximate hour.
            val approximate = minute.ifBlank { "0" }.toInt() != 0 || c.value.endsWith("半") ||
                Regex("左右|前后|大约").containsMatchIn(tail)
            return Value(date, h, before = before, approximate = approximate)
        }
        return Value(date, period = if (relative?.value == "今晚") "晚上" else period)
    }

    private fun hour(value: String, period: String): Int? {
        var h = value.toIntOrNull()?.takeIf { it in 0..24 } ?: return null
        if (period.isNotBlank() && h > 12) return h.takeIf { it < 24 }
        h = when (period) {
            "下午", "傍晚", "晚上" -> if (h < 12) h + 12 else h
            "中午" -> if (h in 1..10) h + 12 else h
            "凌晨" -> if (h == 12) 0 else h
            "早上", "上午" -> h
            else -> h
        }
        return h
    }

    private fun validMinute(value: String): Boolean = value.isBlank() || value.toIntOrNull() in 0..59

    /** Only an absolute, future/current-hour timestamp counts as an hourly AI estimate. */
    fun normalizeAi(text: String, reference: ZonedDateTime = now()): String {
        val value = text.trim()
        if (!Regex("\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}(?::\\d{2})?(?:Z|[+-]\\d{2}:\\d{2})?").matches(value)) return ""
        val iso = value.replace(' ', 'T')
        val dt = runCatching {
            if (Regex("(?:Z|[+-]\\d{2}:\\d{2})$").containsMatchIn(iso))
                OffsetDateTime.parse(iso).atZoneSameInstant(zone).toLocalDateTime()
            else LocalDateTime.parse(iso)
        }.getOrNull()?.truncatedTo(ChronoUnit.HOURS) ?: return ""
        if (dt < reference.withZoneSameInstant(zone).toLocalDateTime().truncatedTo(ChronoUnit.HOURS)) return ""
        return dt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
    }

    const val PAST_SUFFIX = "（已过预计时间）"

    fun selected(item: ExpressItem, reference: ZonedDateTime = now()): Value? {
        if (!isInTransit(item) || isAwaitingPickup(item)) return null
        return parse(item.aiEta, reference)?.takeIf { it.hasHour }?.copy(approximate = true)
    }

    fun text(item: ExpressItem, reference: ZonedDateTime = now()): String {
        val estimate = selected(item, reference) ?: return ""
        val currentHour = reference.withZoneSameInstant(zone).toLocalDateTime().truncatedTo(ChronoUnit.HOURS)
        val suffix = if (estimate.lastHour()!! < currentHour) PAST_SUFFIX else ""
        return estimate.text() + suffix
    }

    fun cardText(item: ExpressItem, reference: ZonedDateTime = now()): String {
        if (isAwaitingPickup(item)) return "待取件"
        val estimate = selected(item, reference) ?: return ""
        val currentHour = reference.withZoneSameInstant(zone).toLocalDateTime().truncatedTo(ChronoUnit.HOURS)
        return estimate.cardText(past = estimate.lastHour()!! < currentHour)
    }

    fun compact(item: ExpressItem, reference: ZonedDateTime = now(), narrow: Boolean = false): String {
        if (isAwaitingPickup(item)) {
            return item.pickupCode.takeIf { it.isNotBlank() && it.length <= if (narrow) 6 else 8 } ?: "待取件"
        }
        return selected(item, reference)?.compact(narrow)
            ?: item.latestTime.takeIf { it.length >= 10 && it[4] == '-' }?.substring(5, 10)
            ?: Regex("^(\\d{2}-\\d{2})\\b").find(item.latestTime.trim())?.groupValues?.get(1).orEmpty()
    }
}

fun ExpressItem.arrivalText(): String = DeliveryEta.text(this)
