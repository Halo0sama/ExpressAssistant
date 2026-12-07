package com.halo.expressassistant.ui

import android.app.Activity
import android.content.Context
import android.util.Log
import com.halo.expressassistant.api.EtaParser
import com.halo.expressassistant.api.KuaiDi100
import com.halo.expressassistant.api.PlatformSessionExpired
import com.halo.expressassistant.api.TbOrders
import com.halo.expressassistant.api.XiaomiDetail
import com.halo.expressassistant.api.XiaomiSync
import com.halo.expressassistant.data.BoundAccount
import com.halo.expressassistant.data.ExpressDetail
import com.halo.expressassistant.data.ExpressItem
import com.halo.expressassistant.data.JdGoods
import com.halo.expressassistant.data.Store
import com.halo.expressassistant.data.TrackingSnapshot
import com.halo.expressassistant.data.isInTransit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** Each platform publishes its own result as soon as it is ready. */
object SyncEngine {
    private const val TAG = "SyncEngine"
    private val channelLocks = Store.CHANNELS.associateWith { Mutex() }

    data class ChannelStatus(val channel: String, val count: Int, val error: String?)
    data class Report(val statuses: List<ChannelStatus>, val total: Int)

    suspend fun sync(
        act: Context,
        skip: Set<String> = emptySet(),
        onlyAccount: Pair<String, String>? = null,
        retryExpired: Boolean = false,
        onChannelDone: ((ChannelStatus) -> Unit)? = null
    ): Report = withContext(Dispatchers.IO) {
        val statuses = Store.CHANNELS.filter { it !in skip && (onlyAccount == null || it == onlyAccount.first) }
            .map { channel ->
                async {
                    channelLocks.getValue(channel).withLock {
                        val accounts = Store.accounts(act, channel).filter {
                            it.enabled && (onlyAccount == null || it.id == onlyAccount.second)
                        }
                        if (accounts.isEmpty()) return@withLock null
                        val status = syncChannel(act, channel, accounts, retryExpired, onChannelDone)
                        onChannelDone?.let { withContext(Dispatchers.Main) { it(status) } }
                        status
                    }
                }
            }.awaitAll().filterNotNull()
        val total = Store.items(act).size
        Log.i(TAG, "merged total=$total statuses=$statuses")
        Report(statuses, total)
    }

    private data class Orders(
        val items: List<ExpressItem> = emptyList(),
        val goods: Map<String, JdGoods> = emptyMap(),
        val error: String? = null
    )

    private suspend fun syncChannel(
        context: Context,
        channel: String,
        accounts: List<BoundAccount>,
        retryExpired: Boolean,
        onPartial: ((ChannelStatus) -> Unit)?
    ): ChannelStatus {
        var error: String? = null
        for (account in accounts) {
            if (account.sessionExpired && !retryExpired) {
                error = PlatformSessionExpired.MESSAGE
                continue
            }
            try {
                val orders = when (channel) {
                    Store.CH_XIAOMI -> {
                        XiaomiSync.syncAccount(context, account)
                        Orders()
                    }
                    Store.CH_JD -> fetchJd(context, account)
                    Store.CH_TAOBAO -> fetchTb(context, account)
                    Store.CH_PDD -> fetchPdd(context, account) { items, goods ->
                        val active = items.filter(::isInTransit)
                        if (active.isNotEmpty()) {
                            mergeOrders(context, active, goods)
                            onPartial?.invoke(ChannelStatus(channel, active.size, null))
                        }
                    }
                    else -> Orders()
                }
                mergeOrders(context, orders.items, orders.goods)
                if (orders.error != null) error = orders.error
                when (orders.error) {
                    null -> Store.recordAccountSession(context, channel, account, expired = false)
                    PlatformSessionExpired.MESSAGE -> Store.recordAccountSession(context, channel, account, expired = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: PlatformSessionExpired) {
                Store.recordAccountSession(context, channel, account, expired = true)
                error = PlatformSessionExpired.MESSAGE
            } catch (e: Exception) {
                error = e.message ?: "同步失败"
                Log.w(TAG, "$channel sync failed", e)
            }
        }
        return ChannelStatus(channel, Store.items(context).count { it.source == channel }, error)
    }

    private val priority = listOf(Store.CH_XIAOMI, Store.CH_JD, Store.CH_TAOBAO, Store.CH_PDD)

    private fun mergeOrders(context: Context, incoming: List<ExpressItem>, goods: Map<String, JdGoods>) {
        Store.mergeGoods(context, goods)
        if (incoming.isEmpty()) return
        Store.updateItems(context) { current ->
            val merged = current.associateByTo(LinkedHashMap()) { it.mailNo }
            val hidden = Store.xiaomiHidden(context).mapTo(HashSet()) { it.mailNo }
            for (item in incoming) {
                if (item.mailNo in hidden) continue
                val old = merged[item.mailNo]
                if (old != null && priority.indexOf(old.source) < priority.indexOf(item.source)) continue
                val olderTrace = old != null && TrackingSnapshot.isNewerTime(old.latestTime, item.latestTime)
                val keepTrace = old != null &&
                    (olderTrace ||
                        (TrackingSnapshot.isNoiseTrace(item.latestText) && !TrackingSnapshot.isNoiseTrace(old.latestText)) ||
                        item.source == Store.CH_PDD && item.latestText in pddOrderLabels)
                val trace = if (keepTrace) old!!.latestText else item.latestText
                val time = if (keepTrace) old!!.latestTime else item.latestTime
                val carrier = item.carrierName.ifBlank { TrackingSnapshot.carrierFromText(trace) }
                    .ifBlank { old?.carrierName.orEmpty() }
                val eta = item.eta.ifBlank { old?.eta.orEmpty() }
                val base = if (olderTrace && old != null && !isInTransit(old) && isInTransit(item)) {
                    item.copy(state = old.state, stateNum = old.stateNum, stateName = old.stateName)
                } else item
                val changed = old == null ||
                    (time != old.latestTime && TrackingSnapshot.instant(time) != TrackingSnapshot.instant(old.latestTime)) ||
                    TrackingSnapshot.semanticText(trace) != TrackingSnapshot.semanticText(old.latestText) ||
                    base.state != old.state || base.stateNum != old.stateNum || eta != old.eta || carrier != old.carrierName
                merged[item.mailNo] = base.copy(
                    latestText = trace,
                    latestTime = time,
                    carrierName = carrier,
                    eta = eta,
                    tracked = old?.tracked ?: item.tracked,
                    notifiedText = old?.notifiedText.orEmpty(),
                    notifiedTime = old?.notifiedTime.orEmpty(),
                    stateOverride = old?.stateOverride.orEmpty(),
                    partitionOverride = old?.partitionOverride.orEmpty(),
                    addressId = old?.addressId.orEmpty(),
                    aiEta = old?.aiEta.orEmpty(),
                    aiProgress = if (changed) -1 else old!!.aiProgress,
                    aiProgressAt = if (!changed && old!!.aiProgressAt == old.latestTime) time else "",
                    aiPredictionKey = if (changed) "" else old!!.aiPredictionKey,
                    aiPredictionAt = if (changed) 0 else old!!.aiPredictionAt,
                    pickupCode = item.pickupCode.ifBlank { old?.pickupCode.orEmpty() }
                        .ifBlank { GoodsPresentation.pickupCodeFrom(trace).orEmpty() }
                )
            }
            merged.values.toList()
        }
    }

    private val pddOrderLabels = setOf("交易成功", "待评价", "已评价", "待发货", "待收货", "待成团", "待付款", "已取消", "退款成功", "交易关闭")

    /** 统一四源详情查询（供 AI 工具、本地接口复用；结果轨迹统一按时间倒序） */
    suspend fun fetchDetail(context: Context, item: ExpressItem): ExpressDetail {
        val account = Store.accountForItem(context, item)
        val detail = when (item.source) {
            "jd" -> {
                val cached = Store.jdTraces(context, item.mailNo, done = item.state == 3)
                when {
                    cached != null -> ExpressDetail(item.mailNo, item.companyName, item.state, item.state == 3, cached, item.eta)
                    context is Activity -> {
                        val cookies = account?.let { Store.cookieOf(it.payload) } ?: Store.jdCookies(context)
                        JdTrackFetcher.fetchWith(context, item, cookies).also { d ->
                            if (d.data.isNotEmpty()) Store.saveJdTrace(context, item.mailNo, d.data, done = item.state == 3)
                        }
                    }
                    else -> ExpressDetail(item.mailNo, item.companyName, item.state, item.state == 3, emptyList(), item.eta)
                }
            }
            "taobao" -> {
                val cached = Store.tbTraces(context, item.mailNo, done = item.state == 3)
                val traces = cached ?: run {
                    val tbCookies = account?.let { Store.cookieOf(it.payload) } ?: Store.tbCookies(context)
                    val fetched = (if (item.queryChannel.isNotBlank()) TbOrders.fetchSsrTracesWith(tbCookies, item.queryChannel) else null)
                        ?: CaiNiaoGoodsResolver.fetchTracesWith(tbCookies, item.mailNo)
                    fetched?.takeIf { it.isNotEmpty() }?.also {
                        Store.saveTbTrace(context, item.mailNo, it, done = item.state == 3)
                    }
                }
                ExpressDetail(item.mailNo, item.companyName, item.state, item.state == 3, traces.orEmpty(), item.eta)
            }
            "pdd" -> {
                val cached = Store.pddTraces(context, item.mailNo)
                val traces = cached ?: if (context is Activity) {
                    val pddCookies = account?.let { Store.cookieOf(it.payload) } ?: Store.pddCookies(context)
                    PddTraceFetcher.fetchWith(context, item, pddCookies, silent = true)?.also {
                        PddTraceFetcher.applyTraceToItem(context, item, it)
                    }
                } else null
                ExpressDetail(item.mailNo, item.companyName, item.state, item.state == 3, traces.orEmpty(), item.eta)
            }
            else -> {
                val xiaomiCred = account?.let { Store.parseXiaomiCred(it.payload) } ?: Store.xiaomiCred(context)
                val primary = try {
                    if (Store.accounts(context, Store.CH_XIAOMI).any { it.enabled }) {
                        XiaomiDetail.fetchWith(context, item, xiaomiCred)
                    } else {
                        throw IllegalStateException("未登录小米")
                    }
                } catch (e: Throwable) {
                    if (Store.kd100Fallback(context)) KuaiDi100.fetchDetail(context, item) else throw e
                }
                if (primary.data.isEmpty() && Store.kd100Fallback(context)) {
                    KuaiDi100.fetchDetail(context, item)
                } else primary
            }
        }
        return detail.copy(data = TrackingSnapshot.ordered(detail.data))
    }

    /** 后台任务：商品短名批量优化（不阻塞同步）；每小批完成即落库并回调 onBatch（渐进式外显，建议 reload） */
    suspend fun optimizeShortNames(act: Context, onBatch: ((Map<String, JdGoods>) -> Unit)? = null) {
        val v2 = Store.shortOptV2(act)
        val goodsMap = Store.jdGoods(act)
        val need = goodsMap.filter { (_, g) ->
            g.name.length > 12 && (g.shortName.isBlank() || !v2)
        }
        if (need.isEmpty()) return
        GoodsPresentation.batchShorten(act, need.mapValues { it.value.name }) { chunk ->
            chunk.forEach { (mailNo, shortName) ->
                need[mailNo]?.let { Store.saveGoodsShortName(act, mailNo, it.name, shortName) }
            }
            onBatch?.invoke(Store.jdGoods(act))
        }
        Store.setShortOptV2(act, true)
        Log.i(TAG, "shortName optimized need=${need.size}")
    }

    private suspend fun fetchJd(context: Context, account: BoundAccount): Orders =
        suspendCancellableCoroutine { cont ->
            val cancel = JdListFetcher.fetchWith(context, account) { items, goods, error ->
                if (cont.isActive) cont.resume(Orders(items.orEmpty(), goods, error))
            }
            cont.invokeOnCancellation { cancel() }
        }

    private suspend fun fetchTb(context: Context, account: BoundAccount): Orders {
        val session = TbOrders.Session(Store.cookieOf(account.payload))
        val orders = LinkedHashMap<String, TbOrders.TbOrder>()
        for (page in 1..3) {
            val batch = TbOrders.fetchBoughtList(session, page)
            batch.forEach { orders.putIfAbsent(it.orderId, it) }
            if (batch.size < 10) break
        }
        Store.recordAccountSession(context, Store.CH_TAOBAO, account, expired = false, freshCookies = session.cookies)
        val withParcels = orders.values.filter {
            !it.tradeStatus.contains("CLOSED") && it.statusText !in setOf("交易关闭", "交易成功（未发货）")
        }
        val permits = Semaphore(6)
        val parcels = coroutineScope {
            withParcels.map { order ->
                async { permits.withPermit { TbOrders.fetchSsrDetailWith(session.cookies, order.orderId) } }
            }.awaitAll().filterNotNull()
        }
        val goods = parcels.mapNotNull { parcel ->
            parcel.goods?.let { return@mapNotNull parcel.mailNo to it }
            val order = orders[parcel.orderId]?.takeIf { it.goodsName.isNotBlank() } ?: return@mapNotNull null
            parcel.mailNo to JdGoods(name = order.goodsName, imageUrl = order.goodsPic.let {
                if (it.startsWith("//")) "https:$it" else it
            })
        }.toMap()
        return Orders(parcels.mapNotNull { toItem(it, account) }, goods)
    }

    private suspend fun fetchPdd(
        context: Context,
        account: BoundAccount,
        onBatch: (List<ExpressItem>, Map<String, JdGoods>) -> Unit
    ): Orders = suspendCancellableCoroutine { cont ->
        PddListFetcher.fetchStream(context, account, { items, goods ->
            if (cont.isActive) onBatch(items, goods)
        }) { items, goods, error ->
            if (cont.isActive) cont.resume(Orders(items.orEmpty(), goods, error))
        }
    }

    private fun toItem(p: TbOrders.TbParcel, account: com.halo.expressassistant.data.BoundAccount?): ExpressItem? {
        if (p.mailNo.isBlank()) return null
        // 订单列表状态（交易成功 = 已签收等）优先，其次物流节点标题
        val label = p.stateLabel
        val awaitingPickup = (label.contains("待取") || label.contains("快递柜") || label.contains("驿站") ||
            p.latestText.contains("暂存至") || p.latestText.contains("待取件") || p.latestText.contains("已存入")) &&
            !label.contains("签收") && !label.contains("成功")
        val state = when {
            label.contains("签收") || label.contains("成功") -> 3
            awaitingPickup || label.contains("派送") || label.contains("派件") -> 5
            // 揽收 = 快递已取件发出 → 已发货/运输中（原误归「未发货」组）
            label.contains("揽收") || (label.contains("发货") && !label.contains("待发货")) -> 2
            label.contains("下单") || label.contains("待发货") -> 1
            else -> 0
        }
        val stateNum = when {
            state == 3 -> 107
            awaitingPickup -> 106
            state == 5 -> 105
            state == 1 -> 103
            else -> 104
        }
        val eta = EtaParser.extract(p.latestText, p.stateLabel)
        val carrier = TrackingSnapshot.carrierFromText(p.latestText)
        return ExpressItem(
            id = p.mailNo,
            companyCode = "",
            companyName = p.cpName.ifBlank { "淘宝快递" },
            mailNo = p.mailNo,
            latestText = p.latestText,
            latestTime = p.latestTime,
            state = state,
            stateName = p.stateLabel,
            provider = "CaiNiao",
            stateNum = stateNum,
            carrierName = carrier,
            eta = eta,
            queryChannel = p.orderId,
            source = "taobao",
            accountId = account?.id ?: "",
            accountLabel = account?.label ?: ""
        )
    }
}
