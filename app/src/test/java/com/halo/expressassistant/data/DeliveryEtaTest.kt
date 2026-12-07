package com.halo.expressassistant.data

import com.halo.expressassistant.api.EtaParser
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZonedDateTime

class DeliveryEtaTest {
    private val now = ZonedDateTime.parse("2026-10-22T09:40:00+08:00[Asia/Shanghai]")
    private fun item(eta: String = "", ai: String = "") =
        ExpressItem("sample", "test", "测试快递", "ETA_TEST", eta = eta, aiEta = ai)

    @Test fun platformHoursAndDeadlineSurviveExtraction() {
        val text = EtaParser.extractAt(now, "预计【10月22日】（周四）18点前送达")
        val value = DeliveryEta.parse(text, now)!!
        assertEquals(LocalDate.of(2026, 10, 22), value.date)
        assertEquals(18, value.hour)
        assertTrue(value.before)
        assertEquals("10月22日18时前", value.text())
    }

    @Test fun relativeDateIsAnchoredWhenFetched() {
        val eta = EtaParser.extractAt(now, "预计明天下午3点送达")
        assertEquals("10月23日15时", DeliveryEta.parse(eta, now.plusDays(5))!!.text())
    }

    @Test fun platformWindowRetainsBothHours() {
        val eta = EtaParser.extractAt(now, "预计10月22日18:00-20:00送达")
        assertEquals("10月22日18–20时", DeliveryEta.parse(eta, now)!!.text())
    }

    @Test fun numericPlatformDatetimeDoesNotLoseItsHour() {
        val eta = DeliveryEta.parse("2026-10-22 18:30:00", now)!!
        assertEquals(18, eta.hour)
        assertEquals("10月22日18时左右", eta.text())
    }

    @Test fun dateOnlyOrPeriodOnlyDoesNotGetAnInventedHour() {
        for (text in listOf("预计今天送达", "预计10月23日下午送达")) {
            val value = DeliveryEta.parse(EtaParser.extractAt(now, text), now)!!
            assertFalse(value.hasHour)
        }
        assertEquals("", DeliveryEta.text(item("预计10月23日下午送达"), now))
    }

    @Test fun historicalHubAndShippingPromisesAreNotDeliveryEstimates() {
        for (text in listOf("10月22日18点到达上海转运中心", "预计10月23日前发货", "2026-10-22 08:00 已揽收")) {
            assertEquals(text, "", EtaParser.extractAt(now, text))
        }
        assertEquals("", DeliveryEta.text(item("10月23日前发货"), now))
    }

    @Test fun invalidDateHourAndMinuteAreRejected() {
        for (text in listOf("2026-02-30 18:00", "10月22日25点送达", "10月22日18:99送达")) {
            assertNull(text, DeliveryEta.parse(text, now))
        }
    }

    @Test fun aiHourRefinesPlatformDateInsteadOfBeingHidden() {
        val source = item("10月22日送达", "2026-10-22 18:00")
        assertEquals("10月22日18时左右", DeliveryEta.text(source, now))
    }

    @Test fun aiForecastTakesPriorityOverFuturePlatformWindow() {
        val source = item("预计10月22日18-20点送达", "2026-10-22 16:00")
        assertEquals("10月22日16时左右", DeliveryEta.text(source, now))
    }

    @Test fun expiredPlatformHourCanUseFreshAiEstimate() {
        val source = item("2026-10-22 08:00", "2026-10-22 18:00")
        assertEquals("10月22日18时左右", DeliveryEta.text(source, now))
    }

    @Test fun expiredAiForecastStaysVisibleUntilTheParcelStopsMoving() {
        val source = item("10月23日送达", "2026-10-22 08:00")
        assertEquals("10月22日8时左右（已过预计时间）", DeliveryEta.text(source, now))
        assertEquals("", DeliveryEta.text(source.copy(state = 3), now))
    }

    @Test fun cardUsesTwoLinesForAiAndPreservesPickupLabel() {
        val source = item("预计10月22日20点送达", "2026-10-22 18:00")
        assertEquals("预计 10月22日\n18时左右", DeliveryEta.cardText(source, now))
        assertEquals("已过 10月22日\n18时左右", DeliveryEta.cardText(source, now.plusHours(10)))
        assertEquals("待取件", DeliveryEta.cardText(source.copy(stateNum = 106), now))
        assertEquals("", DeliveryEta.cardText(source.copy(aiEta = ""), now))
    }

    @Test fun newYearAndLeapDayRemainUnambiguous() {
        val december = ZonedDateTime.parse("2026-12-31T23:00:00+08:00[Asia/Shanghai]")
        assertEquals(LocalDate.of(2027, 1, 1), DeliveryEta.parse("明天18点送达", december)!!.date)
        assertEquals(LocalDate.of(2027, 1, 2), DeliveryEta.parse("1月2日18点送达", december)!!.date)
        assertEquals(LocalDate.of(2028, 2, 29), DeliveryEta.parse("2028-02-29 12:00", december)!!.date)
    }

    @Test fun aiRequiresAnAbsoluteNonPastHourAndNormalizesTimezone() {
        assertEquals("2026-10-22 18:00", DeliveryEta.normalizeAi("2026-10-22T10:30:00Z", now))
        assertEquals("", DeliveryEta.normalizeAi("10月22日18点送达", now))
        assertEquals("", DeliveryEta.normalizeAi("2026-10-22", now))
        assertEquals("", DeliveryEta.normalizeAi("2026-10-22 08:00", now))
    }

    @Test fun widgetUsesOnlyAiForecastForTheHour() {
        assertEquals("10/22 18时", DeliveryEta.compact(item(ai = "2026-10-22 18:00"), now))
        assertEquals("", DeliveryEta.compact(item("10月22日18-20点送达"), now))
    }

    @Test fun narrowWidgetUsesOnlyAiForecastForTheHour() {
        assertEquals("10/22 18", DeliveryEta.compact(item(ai = "2026-10-22 18:00"), now, narrow = true))
        assertEquals("", DeliveryEta.compact(item("10月22日18点前送达"), now, narrow = true))
        assertEquals("", DeliveryEta.compact(item("10月22日18-20点送达"), now, narrow = true))
    }

    @Test fun approximatePhraseIsNotMistakenForABeforeDeadline() {
        assertEquals("10月22日18时左右", DeliveryEta.parse("预计10月22日18点前后送达", now)!!.text())
    }

    @Test fun invalidChineseMinuteAndMidnightRangeAreRejected() {
        assertNull(DeliveryEta.parse("10月22日18点99分送达", now))
        assertNull(DeliveryEta.parse("10月22日23:00-24:30送达", now))
        assertEquals("10月22日18时左右", DeliveryEta.parse("10月22日18点30分送达", now)!!.text())
    }

    @Test fun platformOffsetDatetimeUsesBeijingHour() {
        assertEquals("10月22日18时", DeliveryEta.parse("2026-10-22T10:00:00Z", now)!!.text())
    }

    @Test fun shippingPromiseBeforeAnArrivalPromiseDoesNotWin() {
        val eta = EtaParser.extractAt(now, "预计10月22日前发货，预计10月24日18点前送达")
        assertEquals("10月24日18时前", DeliveryEta.parse(eta, now)!!.text())
    }

    @Test fun dispatchStartIsNotFinalDeliveryButCompletionCanBe() {
        assertEquals("", EtaParser.extractAt(now, "预计今天18点派送"))
        assertEquals("", DeliveryEta.text(item("今天18点派送"), now))
        val eta = EtaParser.extractAt(now, "预计今天18点完成派送")
        assertEquals("10月22日18时", DeliveryEta.parse(eta, now)!!.text())
    }

    @Test fun predictedIntermediateHubArrivalIsNotFinalDelivery() {
        assertEquals("", EtaParser.extractAt(now, "预计明天18点到达杭州转运中心"))
        val eta = EtaParser.extractAt(now, "预计明天18点到达驿站")
        assertEquals("10月23日18时", DeliveryEta.parse(eta, now)!!.text())
    }
}
