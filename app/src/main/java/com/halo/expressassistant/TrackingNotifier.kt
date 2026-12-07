package com.halo.expressassistant

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.halo.expressassistant.data.ExpressItem
import com.halo.expressassistant.data.Store
import com.halo.expressassistant.ui.DetailActivity

object TrackingNotifier {
    const val CHANNEL = "express_tracking"

    fun notify(context: Context, item: ExpressItem) {
        Log.d("ExpressTracking", "notify ${item.mailNo} ${item.latestText}")
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "快递跟踪", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val pi = PendingIntent.getActivity(
            context,
            item.mailNo.hashCode(),
            Intent(context, DetailActivity::class.java).putExtra("mailNo", item.mailNo),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val goods = Store.jdGoods(context)[item.mailNo]
        val title = goods?.shortName?.ifBlank { goods.name }.orEmpty().ifBlank { item.companyName }
        val pickupPrefix = if (item.pickupCode.isNotBlank()) "取件码 ${item.pickupCode} · " else ""
        val text = pickupPrefix + item.latestText.ifBlank { "快递状态已更新" }
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("$title 有新动态")
            .setContentText(text.take(80))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(item.mailNo.hashCode(), n)
    }
}
