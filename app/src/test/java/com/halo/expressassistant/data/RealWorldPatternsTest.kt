package com.halo.expressassistant.data

import com.halo.expressassistant.ai.TransportPrediction
import com.halo.expressassistant.ui.GoodsPresentation
import com.halo.expressassistant.ui.JdTrackFetcher
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

/** Redacted regression suite covering real-world parcel patterns (synthetic IDs, no PII). */
class RealWorldPatternsTest {

    private val now = ZonedDateTime.parse("2026-11-25T02:00:00+08:00[Asia/Shanghai]")

    @Test fun lockerStoredState106StaysInTransitAndAwaitsPickup() {
        val locker = ExpressItem(
            id = "case-106",
            companyCode = "JDKD",
            companyName = "京东商品快递",
            mailNo = "TEST_LOCKER_106",
            state = 5,
            stateNum = 106,
            stateName = "快递柜存放",
            latestTime = "2026-11-24 10:37:32",
            latestText = "[测试市]【代收点】您的快件已暂存至测试驿站，请及时领取签收",
            eta = "2026-11-24 24时前送达",
            aiEta = "2026-11-25 10:00",
            aiProgress = 98,
            aiProgressAt = "2026-11-24 10:37:32"
        )
        assertEquals("delivering", sectionKeyOf(locker))
        assertTrue(isInTransit(locker))
        assertTrue(isAwaitingPickup(locker))
        assertEquals(95, displayProgress(locker))
        assertFalse(TransportPrediction.needsRefresh(locker, "测试地址", now))
        assertEquals("", DeliveryEta.text(locker, now))
        assertEquals("待取件", DeliveryEta.compact(locker, now, narrow = true))

        val withCode = locker.copy(pickupCode = "6-2-3018")
        assertEquals("6-2-3018", DeliveryEta.compact(withCode, now, narrow = false))
        assertEquals("待取件", DeliveryEta.compact(withCode, now, narrow = true))
    }

    @Test fun completedAndCancelledStatesFollowUnifiedPartitionRules() {
        val signed = ExpressItem("s", "YTO", "圆通速递", "TEST_107", state = 3, stateNum = 107, stateName = "已签收")
        assertEquals("done", sectionKeyOf(signed))
        assertFalse(isInTransit(signed))
        assertFalse(isAwaitingPickup(signed))
        assertEquals(100, displayProgress(signed))

        val cancelled = ExpressItem("c", "JDKD", "京东商品快递", "TEST_111", state = 0, stateNum = 111, stateName = "取消")
        assertEquals("abnormal", sectionKeyOf(cancelled))
        assertFalse(isInTransit(cancelled))

        val overridden = signed.copy(partitionOverride = "delivering")
        assertEquals("delivering", sectionKeyOf(overridden))
        assertTrue(isInTransit(overridden))
    }

    @Test fun taobaoShortTimestampsParseSortAndCompareAcrossNewYear() {
        val ref = ZonedDateTime.parse("2026-01-02T10:00:00+08:00[Asia/Shanghai]")
        val dec = TrackingSnapshot.instant("12-31 23:10", ref)
        val jan = TrackingSnapshot.instant("01-01 08:30", ref)
        assertNotNull(dec)
        assertNotNull(jan)
        assertTrue(jan!! > dec!!)
        assertTrue(TrackingSnapshot.isNewerTime("01-01 08:30", "12-31 23:10", ref))
        assertFalse(TrackingSnapshot.isNewerTime("12-31 23:10", "01-01 08:30", ref))

        val item = ExpressItem(
            id = "tb", companyCode = "", companyName = "极兔速递", mailNo = "TEST_TB",
            source = "taobao", state = 0, stateNum = 104,
            latestTime = "08-07 18:31", latestText = "到达测试分拨中心"
        )
        val detail = ExpressDetail(
            mailNo = "TEST_TB", companyName = "极兔速递", state = 3, isReceived = true,
            data = listOf(
                DetailPoint("到达测试分拨中心", "08-07 18:31", "08-07 18:31"),
                DetailPoint("包裹已签收！签收人是【家门口】。有事请联系兔兔快递员", "08-08 18:24", "08-08 18:24")
            )
        )
        val merged = TrackingSnapshot.merge(item, detail)
        assertEquals("08-08 18:24", merged.latestTime)
        assertEquals(3, merged.state)
        assertEquals(107, merged.stateNum)
        assertEquals("极兔速递", merged.carrierName)
        assertEquals("08-08", DeliveryEta.compact(merged.copy(state = 0, stateNum = 104), now))
    }

    @Test fun carrierDetectionCoversBrandSignaturesWithoutMatchingAggregator() {
        assertEquals("", TrackingSnapshot.carrierFromText("京东商品快递 订单已提交"))
        assertEquals(
            "韵达快递",
            TrackingSnapshot.carrierFromText("[廊坊市]已离开 北京分拨交付中心；关注“韵达快递”官方微信公众号获取实时物流信息")
        )
        assertEquals(
            "中通快递",
            TrackingSnapshot.carrierFromText("您的快件已在代收点取出签收，感谢使用中通快递，期待再次为您服务！")
        )
        assertEquals(
            "京东物流",
            TrackingSnapshot.carrierFromText("您的快件已送达，感谢您使用京东物流，期待再次为您服务。")
        )
        assertEquals(
            "极兔速递",
            TrackingSnapshot.carrierFromText("包裹已签收！有事请联系兔兔快递员")
        )
    }

    @Test fun noiseAndPromoTracesDoNotHideRealPhysicalTrace() {
        val points = listOf(
            DetailPoint("开荒有赏！首评双倍送京豆，快来给你的评论区松松土吧～～", "2026-11-23 10:11:52"),
            DetailPoint("快递状态已更新，点击查看>>", "2026-11-22 18:00:00"),
            DetailPoint("您的快件已送达，感谢您使用京东物流", "2026-11-22 16:41:24")
        )
        val latest = TrackingSnapshot.latest(points)
        assertNotNull(latest)
        assertEquals("2026-11-22 16:41:24", latest!!.time)
        assertTrue(latest.context.contains("您的快件已送达"))
    }

    @Test fun jdTrackParserHandlesSingleAndDoubleEncodedJsWithoutTrailingBackslashes() {
        val pageText = listOf(
            "已签收",
            "签",
            "温馨提示：您的订单预计8月7日24:00前送达，请您做好收货安排",
            "2026-08-07 08:52:09",
            "配送站",
            "您的订单正在配送途中，请您耐心等待。",
            "打赏Ta",
            "2026-08-07 09:30:00",
            "1件",
            "【测试市】快件已由【家门口】签收，感谢使用中通快递",
            "2026-08-07 10:34:22"
        ).joinToString("\n")
        val item = ExpressItem("jd", "JDKD", "京东商品快递", "TEST_JD", source = "jd", state = 3, stateNum = 107)

        val singleEncoded = JSONObject.quote(pageText)
        val doubleEncoded = JSONObject.quote(singleEncoded)
        for (raw in listOf(singleEncoded, doubleEncoded)) {
            val detail = JdTrackFetcher.parseDetail(raw, item)
            assertEquals(3, detail.data.size)
            for (pt in detail.data) {
                assertFalse("no trailing backslash: ${pt.context}", pt.context.contains("\\"))
                assertFalse("no noise prefix: ${pt.context}", pt.context.startsWith("已签收"))
                assertFalse("no tip noise: ${pt.context}", pt.context.contains("打赏Ta"))
                assertFalse("no count noise: ${pt.context}", pt.context.contains("1件"))
            }
            assertEquals("2026-08-07 24时前送达", detail.eta)
            assertEquals("中通快递", TrackingSnapshot.carrierName(detail.data))
        }
    }

    @Test fun pickupCodeExtractionMatchesRealCodesAndRejectsNoise() {
        assertEquals("12-3-4567", GoodsPresentation.pickupCodeFrom("快件已存入测试驿站，取件码为 12-3-4567，请及时领取"))
        assertEquals("A8342", GoodsPresentation.pickupCodeFrom("您的包裹已到柜，凭取件码【A8342】领取"))
        assertEquals("6-2-3018", GoodsPresentation.pickupCodeFrom("请凭【6-2-3018】取件，地址测试驿站"))
        assertEquals("881024", GoodsPresentation.pickupCodeFrom("取货码：881024"))

        // Redacted trace wording with a synthetic phone number.
        assertNull(GoodsPresentation.pickupCodeFrom("收件人凭取件码在【测试驿站丰巢柜6号柜】领取"))
        assertNull(GoodsPresentation.pickupCodeFrom("如有取件码问题或找不到包裹等问题，请电联驿站电话：10000000000"))
        assertNull(GoodsPresentation.pickupCodeFrom("取件码：10000000000"))
    }
}
