package com.halo.expressassistant.data

import com.halo.expressassistant.api.EtaParser
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** Platforms disagree on trace order; a forecast must use the newest physical snapshot. */
object TrackingSnapshot {
    private const val CARRIERS = "顺丰速运|顺丰快运|京东物流|京东快递|中通快递|圆通速递|申通快递|韵达快递|极兔速递|中国邮政|邮政EMS|德邦快递|菜鸟速递|丹鸟物流|百世快递|跨越速运"
    private val pickupCarrier = Regex("($CARRIERS)\\s*(?:已经|已)?(?:收取快件|收取|收件|揽收|揽件|承运)")
    private val explicitCarrier = Regex("($CARRIERS)")
    private val carrierAliases = listOf(
        Regex("兔兔快递员|极兔快递") to "极兔速递",
        Regex("中通快递员") to "中通快递",
        Regex("圆通快递员|圆通快递") to "圆通速递",
        Regex("韵达快递员|韵达速递") to "韵达快递",
        Regex("申通快递员|申通速递") to "申通快递",
        Regex("顺丰小哥|顺丰快递") to "顺丰速运",
        Regex("EMS邮政|中国邮政速递") to "邮政EMS"
    )
    private val shortDateTime = Regex("^(\\d{1,2})[-/](\\d{1,2})\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?$")
    private val fullDateTime = Regex("^(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?$")

    /** List feeds add a city prefix which the same event's detail feed omits. */
    fun semanticText(text: String): String = text.trim()
        .replace(Regex("^\\[[^\\]]+\\]\\s*"), "").replace(Regex("\\s+"), "")

    fun instant(value: String, reference: ZonedDateTime = DeliveryEta.now()): Instant? {
        val text = value.trim()
        if (text.isEmpty()) return null
        text.toLongOrNull()?.let { return runCatching {
            if (text.length >= 13) Instant.ofEpochMilli(it) else Instant.ofEpochSecond(it)
        }.getOrNull() }
        runCatching { OffsetDateTime.parse(text.replace(' ', 'T')).toInstant() }.getOrNull()?.let { return it }
        runCatching { LocalDateTime.parse(text.replace(' ', 'T')).atZone(DeliveryEta.zone).toInstant() }.getOrNull()?.let { return it }
        fullDateTime.matchEntire(text)?.let { m ->
            return runCatching {
                LocalDateTime.of(
                    m.groupValues[1].toInt(),
                    m.groupValues[2].toInt(),
                    m.groupValues[3].toInt(),
                    m.groupValues[4].toInt(),
                    m.groupValues[5].toInt(),
                    m.groupValues[6].ifBlank { "0" }.toInt()
                ).atZone(DeliveryEta.zone).toInstant()
            }.getOrNull()
        }
        // Taobao SSR traces use MM-dd HH:mm without year; anchor to the nearest plausible year.
        shortDateTime.matchEntire(text)?.let { m ->
            val ref = reference.withZoneSameInstant(DeliveryEta.zone)
            val month = m.groupValues[1].toInt()
            val day = m.groupValues[2].toInt()
            val hour = m.groupValues[3].toInt()
            val minute = m.groupValues[4].toInt()
            val second = m.groupValues[5].ifBlank { "0" }.toInt()
            val candidates = (ref.year - 1..ref.year + 1).mapNotNull { y ->
                runCatching {
                    LocalDateTime.of(LocalDate.of(y, month, day), java.time.LocalTime.of(hour, minute, second))
                        .atZone(DeliveryEta.zone)
                }.getOrNull()
            }
            val best = candidates.filter { !it.isAfter(ref.plusDays(7)) }.maxByOrNull { it.toInstant() }
                ?: candidates.minByOrNull { abs(ChronoUnit.DAYS.between(ref.toLocalDate(), it.toLocalDate())) }
            return best?.toInstant()
        }
        return null
    }

    fun isNewerTime(candidate: String, baseline: String, reference: ZonedDateTime = DeliveryEta.now()): Boolean {
        if (candidate.isBlank()) return false
        if (baseline.isBlank()) return true
        val c = instant(candidate, reference)
        val b = instant(baseline, reference)
        return if (c != null && b != null) c > b else candidate > baseline
    }

    fun isNoiseTrace(text: String): Boolean {
        val t = text.trim()
        if (t.isBlank()) return true
        if (t.startsWith("预计")) return true
        if (t in setOf("完成", "已完成", "交易成功", "快递状态已更新，点击查看>>", "快递状态已更新")) return true
        if (t.contains("开荒有赏") || t.contains("首评双倍送京豆") || t.contains("评价赢京豆")) return true
        return false
    }

    private fun time(point: DetailPoint): String = point.formattedTime.ifBlank { point.time }

    fun ordered(points: List<DetailPoint>): List<DetailPoint> = points.sortedByDescending {
        instant(time(it)) ?: Instant.MIN
    }

    fun latest(points: List<DetailPoint>): DetailPoint? {
        val sorted = ordered(points)
        return sorted.firstOrNull { !isNoiseTrace(it.context) }
            ?: sorted.firstOrNull { it.context.isNotBlank() }
    }

    fun carrierFromText(text: String): String {
        if (text.isBlank()) return ""
        pickupCarrier.find(text)?.groupValues?.get(1)?.let { return it }
        explicitCarrier.find(text)?.groupValues?.get(1)?.let { return it }
        for ((re, name) in carrierAliases) {
            if (re.containsMatchIn(text)) return name
        }
        return ""
    }

    fun carrierName(points: List<DetailPoint>): String {
        val sorted = ordered(points)
        sorted.firstNotNullOfOrNull { pickupCarrier.find(it.context)?.groupValues?.get(1) }?.let { return it }
        return sorted.firstNotNullOfOrNull { carrierFromText(it.context).takeIf(String::isNotBlank) }.orEmpty()
    }

    fun eta(points: List<DetailPoint>): String {
        for (point in ordered(points)) {
            // "明天" in a saved promise refers to the day of that trace, not today.
            val at = instant(time(point))?.atZone(DeliveryEta.zone) ?: DeliveryEta.now()
            EtaParser.extractAt(at, point.context).takeIf { it.isNotBlank() }?.let { return it }
        }
        return ""
    }

    fun merge(item: ExpressItem, detail: ExpressDetail): ExpressItem {
        if (item.mailNo != detail.mailNo) return item
        val latest = latest(detail.data)
        val incomingTime = latest?.let { instant(time(it)) }
        val savedTime = instant(item.latestTime)
        val fresh = incomingTime != null && (savedTime == null || incomingTime >= savedTime)
        val first = item.latestTime.isBlank() && item.latestText.isBlank()
        val update = fresh || first
        val state = if (update && detail.state >= 0) detail.state else item.state
        val carrier = carrierName(detail.data).takeIf { update || item.carrierName.isBlank() }.orEmpty()
        val eta = eta(detail.data).ifBlank { detail.eta }
        val merged = item.copy(
            latestTime = if (update && latest != null) time(latest).ifBlank { item.latestTime } else item.latestTime,
            latestText = if (update && latest != null) latest.context else item.latestText,
            state = state,
            stateNum = if (update && (detail.isReceived || state == 3)) 107 else item.stateNum,
            stateName = if (state == item.state) item.stateName else "",
            eta = eta.takeIf { update || item.eta.isBlank() }?.ifBlank { item.eta } ?: item.eta,
            carrierName = carrier.ifBlank { item.carrierName }
        )
        return if (merged.latestTime != item.latestTime || semanticText(merged.latestText) != semanticText(item.latestText) ||
            merged.state != item.state || merged.stateNum != item.stateNum ||
            merged.eta != item.eta || merged.carrierName != item.carrierName) {
            merged.copy(aiProgress = -1, aiProgressAt = "", aiPredictionKey = "", aiPredictionAt = 0L)
        } else merged
    }
}
