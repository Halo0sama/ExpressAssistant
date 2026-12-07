package com.halo.expressassistant.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.halo.expressassistant.data.DetailPoint
import com.halo.expressassistant.data.ExpressItem
import com.halo.expressassistant.data.Store
import com.halo.expressassistant.ai.TransportPrediction
import com.halo.expressassistant.data.DeliveryEta
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PredictionFailureUiTest {
    @Test fun latePredictionPreservesNewerTrackingAndOtherParcels() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "snapshot-test-" + java.util.UUID.randomUUID()
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(key: String, mode: Int) = base.getSharedPreferences(name, mode)
        }
        try {
            val item = ExpressItem("one", "test", "测试快递", "SNAPSHOT_ONE", state = 0, stateNum = 104,
                latestTime = "2026-10-30 14:49:16", latestText = "离开营业点")
            val other = item.copy(id = "two", mailNo = "SNAPSHOT_TWO")
            Store.saveItems(context, listOf(item, other))
            val result = TransportPrediction.parse("{\"progress\":15,\"eta\":\"2099-11-01 15:00\"}", item, "测试城市", DeliveryEta.now())
            Store.updateItem(context, item.mailNo) { it.copy(latestTime = "2026-10-30 17:45:33", latestText = "到达枢纽") }
            Store.updateItem(context, item.mailNo) { result.applyTo(it, "测试城市") }
            val saved = Store.items(context)
            assertEquals(2, saved.size)
            assertEquals("到达枢纽", saved.first().latestText)
            assertEquals("", saved.first().aiEta)
            assertEquals(other, saved.last())
        } finally { base.deleteSharedPreferences(name) }
    }

    private fun restore(prefs: SharedPreferences, values: Map<String, *>) {
        val edit = prefs.edit().clear()
        for ((key, value) in values) when (value) {
            is String -> edit.putString(key, value)
            is Boolean -> edit.putBoolean(key, value)
            is Int -> edit.putInt(key, value)
            is Long -> edit.putLong(key, value)
            is Float -> edit.putFloat(key, value)
            is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
        }
        edit.commit()
    }

    @Test fun missingHubDoesNotEraseAlreadyLoadedRealTracking() {
        // This test mutates fixture preferences. Never run it on a personal phone.
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish") || Build.PRODUCT.startsWith("sdk_"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(runCatching { context.packageManager.getPackageInfo("com.halo.skylark", 0) }.isFailure)
        val store = context.getSharedPreferences("express_store", Context.MODE_PRIVATE)
        val link = context.getSharedPreferences("skylark_link", Context.MODE_PRIVATE)
        val savedStore = store.all.toMap()
        val savedLink = link.all.toMap()
        val aiCopy=context.getSharedPreferences("skylark_ai_copy",0)
        val savedCopy=aiCopy.all.toMap()
        var activity: Activity? = null
        try {
            aiCopy.edit().clear().commit()
            com.halo.skylark.sdk.HubClient.setFollowAi(true)
            store.edit().clear().commit()
            link.edit().putBoolean("enabled", true).putString("hub_digest", "fixture-pin").commit()
            val item = ExpressItem("failure-fixture", "JDKD", "聚合快递", "ETA_FAILURE_FIXTURE",
                state = 0, stateNum = 104, source = "jd", eta = "2026-11-01 送达")
            Store.saveItems(context, listOf(item))
            Store.saveJdTrace(context, item.mailNo, listOf(
                DetailPoint("快件到达【东莞陆运转运枢纽】", "2026-10-30 17:45:33"),
                DetailPoint("顺丰速运 已收取快件", "2026-10-30 13:08:35")
            ), done = false)
            activity = instrumentation.startActivitySync(Intent(context, DetailActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("mailNo", item.mailNo))
            var contents = ""
            fun collect(view: View): String = when (view) {
                is TextView -> view.text.toString()
                is ViewGroup -> (0 until view.childCount).joinToString("\n") { collect(view.getChildAt(it)) }
                else -> ""
            }
            repeat(60) {
                instrumentation.runOnMainSync { contents = collect(activity!!.window.decorView) }
                if (contents.contains("AI 配置暂不可用")) return@repeat
                Thread.sleep(100)
            }
            assertTrue(contents, contents.contains("AI 配置暂不可用"))
            assertTrue(contents, contents.contains("快件到达【东莞陆运转运枢纽】"))
            assertFalse(contents, contents.contains("预计送达：11月1日"))
            assertTrue(contents, contents.contains("承运商：顺丰速运"))
            assertFalse(contents, contents.contains("加载失败"))
        } finally {
            instrumentation.runOnMainSync { activity?.finish() }
            restore(store, savedStore)
            restore(link, savedLink)
            restore(aiCopy,savedCopy)
            com.halo.skylark.sdk.HubClient.setFollowAi(savedLink["follow_ai"]==true)
        }
    }
}
