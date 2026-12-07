package com.halo.expressassistant.ui

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.halo.expressassistant.api.PlatformSessionExpired
import com.halo.expressassistant.data.ExpressItem
import com.halo.expressassistant.data.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** All entries resolve products through the parcel's order platform and share the waybill cache. */
internal object OrderGoodsLookup {
    enum class Status(val message: String) {
        FOUND("已获取商品名称"),
        LOGIN_REQUIRED("登录对应电商平台后可查商品名"),
        NO_ACCESS("当前账号无权查看这件快递的商品明细"),
        NO_MATCH("平台未返回此运单的商品名称"),
        TEMPORARY_FAILURE("暂时无法获取商品名称"),
        UNSUPPORTED("此运单没有可用的电商订单来源")
    }

    private data class Miss(val status: Status, val until: Long)
    private data class RequestKey(val channel: String, val accountId: String, val session: Int, val mailNo: String)

    private val misses = ConcurrentHashMap<RequestKey, Miss>()
    private val locks = Array(32) { Mutex() }
    private val httpSlots = Semaphore(3)
    private val browserSlot = Semaphore(1)

    fun channelOf(item: ExpressItem): String? = when {
        item.source in setOf(Store.CH_TAOBAO, Store.CH_JD, Store.CH_PDD) -> item.source
        item.provider.equals("CaiNiao", true) -> Store.CH_TAOBAO
        item.provider.equals("JingDong", true) -> Store.CH_JD
        item.provider.equals("Pinduoduo", true) -> Store.CH_PDD
        else -> null
    }

    private fun activityOf(context: Context): Activity? = (context as? Activity)
        ?.takeUnless { it.isFinishing || it.isDestroyed }

    fun initialStatus(context: Context, item: ExpressItem): Status? {
        val channel = channelOf(item) ?: return Status.UNSUPPORTED
        val enabled = Store.accounts(context, channel).filter { it.enabled }
        val owner = enabled.firstOrNull { item.source == channel && it.id == item.accountId }
        val candidates = owner?.let(::listOf) ?: enabled
        return if (candidates.none { !it.sessionExpired && Store.cookieOf(it.payload).isNotBlank() }) {
            Status.LOGIN_REQUIRED
        } else null
    }

    suspend fun backfill(context: Context, items: List<ExpressItem>, onFound: (() -> Unit)? = null) {
        val cached = Store.jdGoods(context)
        val candidates = items.distinctBy { it.mailNo }.filter { item ->
            val channel = channelOf(item)
            cached[item.mailNo]?.name.isNullOrBlank() && channel != null &&
                (channel == Store.CH_TAOBAO || activityOf(context) != null) &&
                initialStatus(context, item) == null
        }
        if (candidates.isEmpty()) return
        coroutineScope {
            val statuses = candidates.map { item ->
                async {
                    lookup(context, item).also { if (it == Status.FOUND) onFound?.invoke() }
                }
            }.awaitAll()
            Log.i("OrderGoodsLookup", "商品补查 " + statuses.groupingBy { it.name }.eachCount())
        }
    }

    suspend fun lookup(context: Context, item: ExpressItem, force: Boolean = false): Status =
        locks[Math.floorMod(item.mailNo.hashCode(), locks.size)].withLock {
            if (!Store.jdGoods(context)[item.mailNo]?.name.isNullOrBlank()) return@withLock Status.FOUND
            initialStatus(context, item)?.let { return@withLock it }
            val channel = checkNotNull(channelOf(item))
            val accounts = Store.accounts(context, channel).filter { it.enabled }
            val owner = accounts.firstOrNull { item.source == channel && it.id == item.accountId }
            val eligible = (owner?.let(::listOf) ?: accounts).filter { !it.sessionExpired }
            val now = SystemClock.elapsedRealtime()
            misses.entries.removeIf { now >= it.value.until }
            val results = ArrayList<Status>()
            for (account in eligible) {
                val cookies = Store.cookieOf(account.payload)
                if (cookies.isBlank()) continue
                val key = RequestKey(channel, account.id, account.payload.hashCode(), item.mailNo)
                val previous = misses[key]
                if (!force && previous != null) {
                    results.add(previous.status)
                    continue
                }
                var missing = Status.NO_MATCH
                val goods = try {
                    when (channel) {
                        Store.CH_TAOBAO -> httpSlots.withPermit {
                            val response = CaiNiaoGoodsResolver.fetchGoods(cookies, item.mailNo)
                            if (response?.buyerAccess == false) missing = Status.NO_ACCESS
                            response?.goods
                        }
                        Store.CH_JD -> activityOf(context)?.let { activity ->
                            browserSlot.withPermit {
                                suspendCancellableCoroutine { cont ->
                                    val orderNumber = item.source == Store.CH_JD && item.mailNo == item.id && item.id.all(Char::isDigit)
                                    JdOrderResolver.resolveWith(activity, cookies, item.mailNo, orderNumber) {
                                        if (cont.isActive) cont.resume(it)
                                    }
                                }
                            }
                        }
                        Store.CH_PDD -> activityOf(context)?.let { activity ->
                            browserSlot.withPermit { PddTraceFetcher.resolveGoodsWith(activity, item, cookies) }
                        }
                        else -> null
                    }
                } catch (e: PlatformSessionExpired) {
                    Store.recordAccountSession(context, channel, account, expired = true)
                    missing = Status.LOGIN_REQUIRED
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    missing = Status.TEMPORARY_FAILURE
                    null
                }
                if (goods != null && goods.name.isNotBlank()) {
                    Store.mergeGoods(context, mapOf(item.mailNo to goods))
                    misses.remove(key)
                    return@withLock Status.FOUND
                }
                val delay = if (missing == Status.TEMPORARY_FAILURE) 2 * 60_000L else 30 * 60_000L
                misses[key] = Miss(missing, SystemClock.elapsedRealtime() + delay)
                results.add(missing)
            }
            listOf(Status.NO_ACCESS, Status.TEMPORARY_FAILURE, Status.NO_MATCH)
                .firstOrNull { it in results } ?: Status.LOGIN_REQUIRED
        }
}
