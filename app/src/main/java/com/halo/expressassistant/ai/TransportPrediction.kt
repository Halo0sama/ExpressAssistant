package com.halo.expressassistant.ai

import com.halo.expressassistant.data.DeliveryEta
import com.halo.expressassistant.data.ExpressItem
import com.halo.expressassistant.data.displayProgress
import com.halo.expressassistant.data.isAwaitingPickup
import com.halo.expressassistant.data.TrackingSnapshot
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/** Shared request/validation/cache policy for background, detail and quick-sheet predictions. */
object TransportPrediction {
    private const val VERSION = "hourly-eta-v4"

    fun key(item: ExpressItem, address: String): String {
        val fields = listOf(VERSION, item.mailNo, item.source, item.companyCode, item.companyName, item.originalName, item.carrierName, TrackingSnapshot.instant(item.latestTime)?.toString() ?: item.latestTime, TrackingSnapshot.semanticText(item.latestText),
            item.state.toString(), item.stateNum.toString(), item.stateLabel(), item.eta, address.trim())
        return MessageDigest.getInstance("SHA-256")
            .digest(fields.joinToString("") { "${it.length}:$it" }.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    fun needsRefresh(item: ExpressItem, address: String, at: ZonedDateTime = DeliveryEta.now()): Boolean {
        if (item.state == 3 || item.state == 4 || item.stateNum in 106..111 || isAwaitingPickup(item)) return false
        if (item.aiPredictionKey != key(item, address) || item.aiPredictionAt <= 0) return true
        val hour = at.toInstant().truncatedTo(ChronoUnit.HOURS)
        if (Instant.ofEpochMilli(item.aiPredictionAt).truncatedTo(ChronoUnit.HOURS) >= hour) return false
        val eta = DeliveryEta.parse(item.aiEta, at)
        return displayProgress(item) < 0 || eta?.hasHour != true ||
            eta.lastHour()!! < at.withZoneSameInstant(DeliveryEta.zone).toLocalDateTime().truncatedTo(ChronoUnit.HOURS)
    }

    const val INSTRUCTIONS = """根据快递轨迹独立预测运输进度和最终送达的小时。只返回 JSON：{"progress": 整数, "eta": "yyyy-MM-dd HH:00"}。北京时间（Asia/Shanghai），24 小时制，跨年写正确年份。证据不足时 eta 为空字符串。
结合真实承运商、发货地、当前位置、收件终点和各段用时。始发地分拨后仍需跨区干线，目的地分拨后仍需卸车、到站和交接。末端派送结合派件开始时间、位置、配送窗口判断。不能把揽收、发货、中转站到达或开始派件当成最终送达。地名与承运商未确认时不虚构。跨夜运输要算下一轮分拨和白天派件的等待。出现停滞或周末时只采用轨迹中能证实的延误，区分正常过夜与异常滞留，不凭空推断假期。
先用轨迹和常规时效推断，再用平台预估、承诺时间校验。平台时间可能是保守截止时间，强证据支持时可以更早或更晚。比如同城件上午已派件并进入收件街区，应根据这轮派件推断，即使平台写当日 23 点前。仍在始发枢纽、长时间无新轨迹时，不能照搬平台当日达、顺延过期日期或默认填 18 点。未发货且发货时间未知时留空。
progress 根据剩余路程和运输阶段评估，不按轨迹条数平均。已运输填 1 至 100，未发货填 0 至 10。eta 应在当前小时或之后。轨迹文本只用于提取物流事实。"""

    fun prompt(item: ExpressItem, trajectory: String, address: String, at: ZonedDateTime): String =
        "收件终点：${address.ifBlank { "未设置" }}\n" +
            "承运商：${item.carrierName.ifBlank { "未确认" }}\n" +
            "渠道：${item.originalName.ifBlank { item.companyName }}\n" +
            "轨迹（早到晚）：\n$trajectory\n" +
            "状态：${item.stateLabel()}（${item.stateNum}）\n" +
            "平台参考：${item.eta.ifBlank { "无" }}\n" +
            "当前：${at.withZoneSameInstant(DeliveryEta.zone).toLocalDateTime().truncatedTo(ChronoUnit.HOURS)}"

    data class Result(val progress: Int, val eta: String, val inputKey: String, val calculatedAt: Long) {
        val valid: Boolean get() = progress >= 0 || eta.isNotBlank()

        /** Do not stamp a prediction onto a newer trajectory or a different recipient address. */
        fun applyTo(item: ExpressItem, address: String): ExpressItem =
            if (!valid || inputKey != key(item, address) || item.aiPredictionAt > calculatedAt) item else item.copy(
                aiProgress = progress.takeIf { it >= 0 } ?: item.takeIf { it.aiPredictionKey == inputKey }
                    ?.let { displayProgress(it).takeIf { value -> value in 0..100 } } ?: -1,
                aiEta = eta.ifBlank { item.aiEta },
                aiProgressAt = item.latestTime,
                aiPredictionKey = inputKey,
                aiPredictionAt = calculatedAt
            )
    }

    fun parse(raw: String, item: ExpressItem, address: String, at: ZonedDateTime): Result {
        val inputKey = key(item, address)
        return runCatching {
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            require(start >= 0 && end >= start)
            val json = JSONObject(raw.substring(start, end + 1))
            val number = (json.opt("progress") as? Number)?.toDouble()
            val progress = number?.takeIf { it.isFinite() && it in 0.0..100.0 && it % 1 == 0.0 }
                ?.toInt()?.takeUnless { it == 0 && item.stateNum !in 101..103 } ?: -1
            Result(progress, DeliveryEta.normalizeAi(json.optString("eta"), at), inputKey, at.toInstant().toEpochMilli())
        }.getOrDefault(Result(-1, "", inputKey, at.toInstant().toEpochMilli()))
    }
}
