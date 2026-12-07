package com.halo.expressassistant.ui

import android.view.ContextThemeWrapper
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.halo.expressassistant.R
import com.halo.expressassistant.data.DeliveryEta
import com.halo.expressassistant.data.ExpressItem
import com.halo.expressassistant.data.JdGoods
import com.halo.expressassistant.data.Store
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HourlyEtaUiTest {
    @Test fun listCardLeavesRoomForProductNameBesideTwoLineEta() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, R.style.Theme_ExpressAssistant)
            val tomorrow = DeliveryEta.now().toLocalDate().plusDays(1)
            val item = ExpressItem("sample", "test", "测试快递", "ETA_UI_TEST", state = 0,
                eta = "$tomorrow 23时前送达", aiEta = "$tomorrow 18:00")
            val product = "多功能桌面充电器支持多设备快速充电"
            val savedGoods = Store.jdGoods(context)
            try {
                Store.mergeGoods(context, mapOf(item.mailNo to JdGoods(name = product)))
                val adapter = ExpressAdapter({}, {})
                adapter.submit(listOf(item))
                val position = adapter.itemCount - 1
                val holder = adapter.onCreateViewHolder(FrameLayout(context), adapter.getItemViewType(position))
                adapter.onBindViewHolder(holder, position)
                val name = holder.itemView.findViewById<TextView>(R.id.company)
                val time = holder.itemView.findViewById<TextView>(R.id.eta)
                val width = (360 * context.resources.displayMetrics.density).toInt()
                holder.itemView.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                holder.itemView.layout(0, 0, width, holder.itemView.measuredHeight)
                assertEquals(product, name.text.toString())
                assertEquals(0, name.layout.getEllipsisCount(name.lineCount - 1))
                assertEquals(View.VISIBLE, time.visibility)
                assertEquals(2, time.lineCount)
                assertEquals("预计 ${tomorrow.monthValue}月${tomorrow.dayOfMonth}日\n18时左右", time.text.toString())
                assertTrue(name.width > time.width)
            } finally {
                Store.saveJdGoods(context, savedGoods)
            }
        }
    }

    @Test fun widgetAiHourFitsEightColumnsWithoutEllipsis() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val dp = context.resources.displayMetrics.density
            fun id(name: String) = context.resources.getIdentifier(name, "id", context.packageName)
            val layouts = listOf(R.layout.widget_express_list, R.layout.widget_express_list_lark,
                R.layout.widget_express_list_compact, R.layout.widget_express_list_lark_compact)
            val samples = listOf("2099-12-31 23:00", "2099-10-20 18:00", "2099-11-22 09:00")
            for (layout in layouts) {
                val remote = RemoteViews(context.packageName, layout)
                for (row in 1..4) remote.setViewVisibility(id("widget_row_$row"), View.VISIBLE)
                for (cell in 1..32) {
                    remote.setViewVisibility(id("widget_cell_$cell"), View.VISIBLE)
                    remote.setTextViewText(id("widget_cell_${cell}_avatar"), "测试")
                    remote.setTextViewText(id("widget_cell_${cell}_state"), "运输中")
                    val source = ExpressItem("sample", "test", "测试快递", "ETA_WIDGET_TEST", state = 0, aiEta = samples[(cell - 1) % samples.size])
                    remote.setTextViewText(id("widget_cell_${cell}_time"), DeliveryEta.compact(source, narrow = true))
                }
                val root = remote.apply(context, FrameLayout(context))
                val width = (350 * dp).toInt()
                val height = (350 * dp).toInt()
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                for (cell in 1..32) {
                    val time = root.findViewById<TextView>(id("widget_cell_${cell}_time"))
                    assertTrue("cell $cell has a time line", time.height > 0 && time.text.isNotBlank())
                    assertEquals("layout=$layout cell=$cell text=${time.text} width=${time.width}", 0, time.layout.getEllipsisCount(0))
                }
            }
        }
    }
}
