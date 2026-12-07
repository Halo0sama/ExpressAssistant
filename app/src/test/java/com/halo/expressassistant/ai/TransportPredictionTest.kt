package com.halo.expressassistant.ai

import com.halo.expressassistant.data.DeliveryEta
import com.halo.expressassistant.data.ExpressItem
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class TransportPredictionTest {
    private val now = ZonedDateTime.parse("2026-10-22T09:40:00+08:00[Asia/Shanghai]")
    private val address = "测试收件城市"
    private val item = ExpressItem("sample", "test", "测试快递", "ETA_TEST", state = 0, stateNum = 104,
        latestTime = "2026-10-22 08:00:00", latestText = "快件正在前往目的地", eta = "10月22日送达")
    private fun prediction(eta: String = "2026-10-22 18:00") =
        TransportPrediction.parse("""{"progress":65,"eta":"$eta"}""", item, address, now)

    @Test fun oldSerializedItemsLoadAndRecalculateOnce() {
        val old = Json.decodeFromString<ExpressItem>("""{"id":"sample","companyCode":"test","companyName":"测试","mailNo":"ETA_TEST","state":0,"aiProgress":60,"aiEta":"10月22日送达","aiProgressAt":"2026-10-22 08:00:00"}""")
        assertEquals(0, old.aiPredictionAt)
        assertTrue(TransportPrediction.needsRefresh(old, address, now))
        val saved = prediction().applyTo(item, address)
        assertFalse(TransportPrediction.needsRefresh(saved, address, now))
    }

    @Test fun newHourResultIsStoredWithItsInputAndCalculationTime() {
        val saved = prediction().applyTo(item, address)
        assertEquals("2026-10-22 18:00", saved.aiEta)
        assertEquals(65, saved.aiProgress)
        assertEquals(item.latestTime, saved.aiProgressAt)
        assertEquals(now.toInstant().toEpochMilli(), saved.aiPredictionAt)
        assertEquals("10月22日18时左右", DeliveryEta.text(saved, now))
    }

    @Test fun invalidOrMissingProgressDoesNotBecomeZero() {
        for (json in listOf("{}", "{\"progress\":-1}", "{\"progress\":101}", "{\"progress\":0}", "network failed")) {
            val result = TransportPrediction.parse(json, item, address, now)
            assertEquals(json, -1, result.progress)
            assertFalse(json, result.valid)
        }
    }

    @Test fun validEtaCanBeSavedEvenWhenProgressIsInvalid() {
        val result = TransportPrediction.parse("""{"eta":"2026-10-22 18:00"}""", item, address, now)
        assertTrue(result.valid)
        assertEquals(-1, result.progress)
        assertEquals("2026-10-22 18:00", result.applyTo(item, address).aiEta)
    }

    @Test fun etaOnlyResponseDoesNotStampOldProgressOnNewTracking() {
        val stale = item.copy(aiProgress = 40, aiProgressAt = "2026-10-21 08:00:00")
        val result = TransportPrediction.parse("""{"eta":"2026-10-22 18:00"}""", stale, address, now)
        assertEquals(-1, result.applyTo(stale, address).aiProgress)
    }

    @Test fun dateOnlyAiOutputIsNotTreatedAsHourly() {
        val result = prediction("10月22日送达")
        assertEquals("", result.eta)
        val saved = result.applyTo(item, address)
        assertFalse(TransportPrediction.needsRefresh(saved, address, now.plusMinutes(5)))
        assertTrue(TransportPrediction.needsRefresh(saved, address, now.plusHours(1)))
    }

    @Test fun progressOnlyResponsePreservesLastSuccessfulEta() {
        val saved = prediction().applyTo(item, address)
        val refreshed = TransportPrediction.parse("""{"progress":75,"eta":""}""", saved, address, now.plusHours(1))
            .applyTo(saved, address)
        assertEquals(75, refreshed.aiProgress)
        assertEquals(saved.aiEta, refreshed.aiEta)
    }

    @Test fun passedPredictionRefreshesOnceInTheNextHour() {
        val saved = prediction("2026-10-22 10:00").applyTo(item, address)
        assertFalse(TransportPrediction.needsRefresh(saved, address, now.plusHours(1)))
        assertTrue(TransportPrediction.needsRefresh(saved, address, now.plusHours(2)))
    }

    @Test fun trajectoryStateAndPlatformEtaChangesInvalidateCache() {
        val saved = prediction().applyTo(item, address)
        for (changed in listOf(saved.copy(latestText = "正在派送"), saved.copy(latestTime = "2026-10-22 09:00:00"),
            saved.copy(state = 5), saved.copy(eta = "10月23日送达"))) {
            assertTrue(TransportPrediction.needsRefresh(changed, address, now))
        }
    }

    @Test fun addressChangesInvalidateAndRejectInFlightOldResult() {
        val result = prediction()
        val saved = result.applyTo(item, address)
        assertTrue(TransportPrediction.needsRefresh(saved, "另一测试城市", now))
        assertEquals(item, result.applyTo(item, "另一测试城市"))
    }

    @Test fun oldInFlightResultCannotOverwriteNewerTracking() {
        val changed = item.copy(latestText = "新轨迹", latestTime = "2026-10-22 10:00:00")
        assertEquals(changed, prediction().applyTo(changed, address))
    }

    @Test fun completedAndAbnormalItemsDoNotRequestPredictions() {
        assertFalse(TransportPrediction.needsRefresh(item.copy(state = 3), address, now))
        assertFalse(TransportPrediction.needsRefresh(item.copy(state = 4), address, now))
        assertFalse(TransportPrediction.needsRefresh(item.copy(stateNum = 108), address, now))
    }

    @Test fun requestContainsClockTimezoneAddressAndHourlyContract() {
        val prompt = TransportPrediction.prompt(item, "测试轨迹", address, now)
        assertTrue(prompt.endsWith("2026-10-22T09:00"))
        assertTrue(TransportPrediction.INSTRUCTIONS.contains("Asia/Shanghai"))
        assertTrue(TransportPrediction.INSTRUCTIONS.contains("yyyy-MM-dd HH:00"))
        assertTrue(prompt.contains(address))
        assertTrue(prompt.contains("测试轨迹"))
    }
}
