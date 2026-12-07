package com.halo.expressassistant.api

import android.content.Context
import com.halo.expressassistant.data.DetailPoint
import com.halo.expressassistant.data.ExpressItem
import com.halo.expressassistant.data.Store
import com.halo.expressassistant.data.TrackingSnapshot
import com.halo.expressassistant.ui.GoodsPresentation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object XiaomiSync {

    suspend fun sync(context: Context): String =
        syncAccount(context, Store.firstEnabledAccount(context, Store.CH_XIAOMI))

    /** 多源绑定：按指定账号同步（credential 全量替换） */
    suspend fun syncAccount(context: Context, account: com.halo.expressassistant.data.BoundAccount?): String = withContext(Dispatchers.IO) {
        val cred = account?.let { Store.parseXiaomiCred(it.payload) } ?: Store.xiaomiCred(context)
        val token = cred.token
        val cUser = cred.cUser
        val accountId = cred.accountId
        if (token.isEmpty() || cUser.isEmpty() || accountId.isEmpty()) {
            throw PlatformSessionExpired()
        }
        val phones = cred.phones
        if (phones.isEmpty()) {
            // 未绑定手机号为「可选功能」：跳过小米渠道，不报错不打扰
            android.util.Log.i("XiaomiSync", "xiaomi 未绑定手机号，跳过该渠道")
            return@withContext ""
        }
        val body = XiaomiApi.getListBody(phones)
        val raw = XiaomiApi.fetchList(
            context,
            token,
            cUser,
            body,
            accountId,
            cred.oaid,
            cred.vaid
        )
        val root = JSONObject(raw)
        if (root.optInt("code") != 0) {
            val message = root.optString("message")
            if (root.optInt("code") in setOf(401, 403) ||
                Regex("未登录|登录.{0,6}(过期|失效)|token.{0,12}(expired|invalid)|unauthorized", RegexOption.IGNORE_CASE)
                    .containsMatchIn(message)) throw PlatformSessionExpired()
            throw IllegalStateException("小米返回错误: $message")
        }
        val dataStr = root.optString("data")
        val data = JSONObject(dataStr)
        val list = data.optJSONArray("expressList") ?: JSONArray()
        val incoming = ArrayList<ExpressItem>()
        for (i in 0 until list.length()) {
            val e = list.getJSONObject(i)
            val details = e.optJSONArray("details")
            val points = ArrayList<DetailPoint>()
            if (details != null) {
                for (j in 0 until details.length()) {
                    val d = details.getJSONObject(j)
                    val desc = d.optString("desc")
                    val time = d.optString("time")
                    if (desc.isNotBlank() || time.isNotBlank()) {
                        points.add(DetailPoint(context = desc, time = time, formattedTime = time))
                    }
                }
            }
            val latest = TrackingSnapshot.latest(points)
            val detailTexts = if (details != null) {
                (details.length() - 1 downTo 0).joinToString("；") { details.getJSONObject(it).optString("desc") }
            } else {
                ""
            }
            val latestText = latest?.context.orEmpty().ifBlank { e.optString("state") }
            val latestTime = latest?.formattedTime?.ifBlank { latest.time }.orEmpty()
            val carrierName = TrackingSnapshot.carrierName(points)
            val pickupCode = GoodsPresentation.pickupCodeFromParts(points.map { it.context } + latestText).orEmpty()
            val eta = TrackingSnapshot.eta(points).ifBlank { EtaParser.extract(detailTexts, e.optString("state")) }
            incoming.add(
                ExpressItem(
                    id = e.optString("mailNo"),
                    companyCode = e.optString("cpCode"),
                    companyName = e.optString("name"),
                    mailNo = e.optString("mailNo"),
                    latestText = latestText,
                    latestTime = latestTime,
                    state = stateToInt(e.optString("state"), e.optInt("stateNum")),
                    stateName = e.optString("state"),
                    phone = e.optString("phone").ifEmpty { null },
                    provider = e.optString("provider"),
                    stateNum = e.optInt("stateNum"),
                    queryChannel = e.optString("queryChannel"),
                    iconUrl = e.optString("iconUrl"),
                    originalName = e.optString("name"),
                    carrierName = carrierName,
                    eta = eta,
                    jumpLinks = e.optString("jumpList"),
                    accountId = account?.id ?: "",
                    accountLabel = account?.label ?: "",
                    pickupCode = pickupCode
                )
            )
        }
        Store.updateItems(context) { current ->
            val hidden = Store.xiaomiHidden(context).map { it.mailNo }.toSet()
            incoming.removeAll { it.mailNo in hidden }
            val existing = current.toMutableList()
            for (item in incoming) {
                val old = existing.firstOrNull { it.mailNo == item.mailNo }
                val merged = if (old != null) {
                    val keepOldTrace = TrackingSnapshot.isNewerTime(old.latestTime, item.latestTime) ||
                        (TrackingSnapshot.isNoiseTrace(item.latestText) && !TrackingSnapshot.isNoiseTrace(old.latestText))
                    val nextText = if (keepOldTrace) old.latestText else item.latestText
                    val nextTime = if (keepOldTrace) old.latestTime else item.latestTime
                    val nextEta = if (item.eta.isBlank() && old.eta.isNotBlank()) old.eta else item.eta
                    val nextCarrier = item.carrierName.ifBlank { old.carrierName }
                    val changed = nextTime != old.latestTime ||
                        TrackingSnapshot.semanticText(nextText) != TrackingSnapshot.semanticText(old.latestText) ||
                        item.state != old.state || item.stateNum != old.stateNum ||
                        nextEta != old.eta || nextCarrier != old.carrierName
                    item.copy(
                        latestText = nextText,
                        latestTime = nextTime,
                        eta = nextEta,
                        tracked = old.tracked,
                        companyName = old.companyName,
                        originalName = old.originalName.ifBlank { item.originalName },
                        notifiedText = old.notifiedText,
                        notifiedTime = old.notifiedTime,
                        stateOverride = old.stateOverride,
                        partitionOverride = old.partitionOverride,
                        aiProgress = if (changed) -1 else old.aiProgress,
                        aiEta = old.aiEta,
                        aiProgressAt = if (changed) "" else old.aiProgressAt,
                        aiPredictionKey = if (changed) "" else old.aiPredictionKey,
                        aiPredictionAt = if (changed) 0L else old.aiPredictionAt,
                        carrierName = nextCarrier,
                        jumpLinks = if (item.jumpLinks.isBlank()) old.jumpLinks else item.jumpLinks,
                        addressId = old.addressId,
                        pickupCode = item.pickupCode.ifBlank { old.pickupCode }
                    )
                } else {
                    item
                }
                val idx = existing.indexOfFirst { it.mailNo == item.mailNo }
                if (idx >= 0) existing[idx] = merged else existing.add(merged)
            }
            existing
        }
        "同步成功，共 ${incoming.size} 个快递"
    }

    private fun stateToInt(state: String, stateNum: Int): Int {
        return when (stateNum) {
            107 -> 3
            105, 106 -> 5
            103 -> 1
            else -> when {
                state.contains("签收") || state.contains("订单完成") || state.contains("已送达") -> 3
                state.contains("派送") || state.contains("配送") -> 5
                state.contains("揽收") || state.contains("揽件") -> 1
                else -> 0
            }
        }
    }
}
