package com.halo.expressassistant.data

import com.halo.expressassistant.ai.TransportPrediction
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

/** Redacted reproduction: real ordering/text, with a synthetic waybill and no recipient data. */
class RealParcelRegressionTest {
    private val item = ExpressItem("case", "JDKD", "京东商品快递", "REAL_ETA_CASE", source = "xiaomi",
        state = 0, stateNum = 104, latestTime = "2026-10-30 14:49:04", latestText = "快件离开营业点，发往东莞枢纽",
        eta = "2026-11-01 送达", aiProgress = 5, aiProgressAt = "2026-10-18 04:11:52", aiEta = "2026-11-01 15:00")
    private val points = listOf(
        DetailPoint("快件到达【东莞陆运转运枢纽】", "2026-10-30 17:45:33"),
        DetailPoint("快件离开营业点，发往东莞枢纽", "2026-10-30 14:49:16"),
        DetailPoint("预计11月1日(周日)送达", "2026-10-30 13:14:02"),
        DetailPoint("顺丰速运 已收取快件，您的期待，我们定竭诚守护", "2026-10-30 13:08:35")
    )
    private fun detail(trace: List<DetailPoint> = points) = ExpressDetail(item.mailNo, item.companyName, 0, false, trace)

    @Test fun actualCarrierComesFromTraceInsteadOfAggregatorTitle() {
        val merged = TrackingSnapshot.merge(item, detail())
        assertEquals("顺丰速运", merged.carrierName)
        assertEquals("京东商品快递", merged.companyName)
        val prompt = TransportPrediction.prompt(merged, points.joinToString { it.context }, "测试目的城市", DeliveryEta.now())
        assertTrue(prompt.contains("承运商：顺丰速运"))
        assertTrue(TransportPrediction.INSTRUCTIONS.contains("不按轨迹条数平均"))
    }

    @Test fun newestPhysicalTraceWinsForEitherPlatformOrder() {
        for (trace in listOf(points, points.asReversed())) {
            val merged = TrackingSnapshot.merge(item, detail(trace))
            assertEquals("2026-10-30 17:45:33", merged.latestTime)
            assertEquals("快件到达【东莞陆运转运枢纽】", merged.latestText)
        }
    }

    @Test fun olderFetchCannotMoveTrackingBackwards() {
        val current = item.copy(latestTime = "2026-10-30 19:00:00", latestText = "已离开始发枢纽", carrierName = "顺丰速运")
        val merged = TrackingSnapshot.merge(current, detail())
        assertEquals(current.latestTime, merged.latestTime)
        assertEquals(current.latestText, merged.latestText)
    }

    @Test fun staleProgressIsHiddenWhileRecentAiEtaStaysVisible() {
        assertEquals(-1, displayProgress(item))
        val now = ZonedDateTime.parse("2026-10-30T18:00:00+08:00[Asia/Shanghai]")
        assertEquals("11月1日15时左右", DeliveryEta.text(item, now))
    }

    @Test fun newPhysicalSnapshotSchedulesRefreshWithoutErasingForecast() {
        val merged = TrackingSnapshot.merge(item, detail())
        assertEquals(-1, merged.aiProgress)
        assertEquals(item.aiEta, merged.aiEta)
        assertEquals("", merged.aiPredictionKey)
        assertEquals("2026-11-01 送达", merged.eta)
        assertTrue(TransportPrediction.needsRefresh(merged, "测试目的城市"))
    }

    @Test fun relativePromiseIsAnchoredToItsTraceTime() {
        val eta = TrackingSnapshot.eta(listOf(DetailPoint("预计明天18点前送达", "2026-10-30 13:00:00")))
        assertEquals("2026-10-31 18时前送达", eta)
    }

    @Test fun promiseOnlyPointDoesNotReplacePhysicalLatestTrace() {
        val trace = listOf(DetailPoint("预计明天送达", "2026-10-30 18:00:00")) + points
        assertEquals("2026-10-30 17:45:33", TrackingSnapshot.latest(trace)!!.time)
    }

    @Test fun wrongWaybillResponseIsIgnored() {
        assertEquals(item, TrackingSnapshot.merge(item, detail().copy(mailNo = "OTHER_CASE")))
    }

    @Test fun timestampedSignatureEndsPrediction() {
        val signed = ExpressDetail(item.mailNo, item.companyName, 3, true,
            listOf(DetailPoint("已签收", "2026-11-01 15:10:00")))
        val merged = TrackingSnapshot.merge(item, signed)
        assertEquals(3, merged.state)
        assertEquals(107, merged.stateNum)
        assertEquals(100, displayProgress(merged))
        assertFalse(TransportPrediction.needsRefresh(merged, "测试目的城市"))
    }

    @Test fun cosmeticCityPrefixDoesNotTriggerAnotherPaidPrediction() {
        val snapshot = TrackingSnapshot.merge(item, detail())
        val cityVersion = snapshot.copy(latestText = "[东莞市] 快件到达 【东莞陆运转运枢纽】")
        val at = ZonedDateTime.parse("2026-10-30T18:00:00+08:00[Asia/Shanghai]")
        val cached = TransportPrediction.parse("{\"progress\":15,\"eta\":\"2026-11-01 15:00\"}", cityVersion, "测试城市", at)
            .applyTo(cityVersion, "测试城市")
        val merged = TrackingSnapshot.merge(cached, detail())
        assertEquals(cached.aiPredictionKey, TransportPrediction.key(merged, "测试城市"))
        assertEquals(cached.aiEta, merged.aiEta)
        assertFalse(TransportPrediction.needsRefresh(merged, "测试城市", at))
    }
}
