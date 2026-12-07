package com.halo.expressassistant

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.halo.expressassistant.data.Store
import com.halo.expressassistant.data.TrackingSnapshot
import com.halo.expressassistant.data.isInTransit
import com.halo.expressassistant.ui.SyncEngine

/**
 * 全渠道后台轮询（规则版）：
 * - 设置里可配置间隔（分钟）；0=关闭（默认不开启）
 * - 开启跟踪时自动默认 15 分钟
 * - 只轮询「有在途且被跟踪包裹」的平台；跟踪件进入完成/异常（或关闭跟踪）后自动停止该平台轮询
 * - 轮询范围仅覆盖在途快递；变化 → 本地通知
 */
class TrackingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val interval = Store.pollIntervalMin(ctx)
        if (interval <= 0) return Result.success()
        val tracked = Store.items(ctx).filter { it.tracked && isInTransit(it) }
        if (tracked.isEmpty()) return Result.success()
        val platforms = tracked.map { it.source }.filter { it.isNotBlank() }.toSet()
        return try {
            // 只同步在途跟踪件所属平台；京东/淘宝/拼多多 用 WebView 抓取（无窗口环境容错），小米走 API
            val skip = Store.CHANNELS.filter { it !in platforms }.toSet()
            SyncEngine.sync(App.topActivity ?: ctx, skip)
            val items = Store.items(ctx).filter { it.tracked }
            for (item in items) {
                val first = item.notifiedText.isBlank() && item.notifiedTime.isBlank()
                val newer = item.latestTime.isNotEmpty() && TrackingSnapshot.isNewerTime(item.latestTime, item.notifiedTime)
                if (first || newer) {
                    if (!first) TrackingNotifier.notify(ctx, item)
                    Store.updateItem(ctx, item.mailNo) { cur ->
                        cur.copy(notifiedText = cur.latestText, notifiedTime = cur.latestTime)
                    }
                }
            }
            Result.success()
        } catch (e: Throwable) {
            Result.retry()
        }
    }
}
