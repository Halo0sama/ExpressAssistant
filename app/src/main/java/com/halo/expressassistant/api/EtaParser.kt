package com.halo.expressassistant.api

import com.halo.expressassistant.data.DeliveryEta
import java.time.ZonedDateTime

object EtaParser {

    private const val PERIOD = "(?:${DeliveryEta.PERIOD})"
    private const val CLOCK = "(?:$PERIOD\\s*)?\\d{1,2}(?::\\d{2}(?::\\d{2})?|[点时](?:半|\\d{1,2}分|整)?)"
    private const val RANGE = "(?:$PERIOD\\s*)?\\d{1,2}(?::\\d{2}|[点时])?\\s*[-–—~～至到]\\s*$CLOCK"
    private val prediction = Regex(
        "(预计(?:于|在)?\\s*[【\\[]?\\s*)?(${DeliveryEta.DATE})" +
            "(\\s*[】\\]]?\\s*(?:[（(](?:周|星期)[^）)]*[）)])?\\s*(?:$RANGE|$CLOCK|$PERIOD)?\\s*(?:之前|前|左右|前后)?)" +
            "\\s*(送达|送抵|到达|完成派送|派送)?"
    )

    fun extract(vararg texts: String?): String {
        return extractAt(DeliveryEta.now(), *texts)
    }

    /** Anchor today/tomorrow when fetched, rather than reinterpreting them on every display. */
    fun extractAt(reference: ZonedDateTime, vararg texts: String?): String {
        for (text in texts.filterNotNull()) {
            for (match in prediction.findAll(text)) {
                val forecast = match.groupValues[1].isNotBlank()
                val verb = match.groupValues[4]
                if (verb == "派送") continue
                if (!forecast && verb !in setOf("送达", "送抵")) continue
                val rest = text.substring(match.range.last + 1).trimStart()
                if (verb == "到达" && Regex("中转|转运|分拨|集散|处理中心|机场|航空港|车站")
                        .containsMatchIn(rest.takeWhile { it !in "，,。；;\n" }.take(24))) continue
                if (rest.startsWith("发货") || rest.startsWith("出库") || rest.startsWith("揽收")) continue
                if (verb.isBlank() && rest.isNotBlank() && rest.first() !in "，,。;；、！？!?\n）)]") continue
                val parsed = DeliveryEta.parse(match.value, reference) ?: continue
                return parsed.storage().trim()
            }
        }
        return ""
    }
}
