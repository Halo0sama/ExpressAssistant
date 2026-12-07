package com.halo.expressassistant.ui

import android.app.Activity
import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.halo.expressassistant.data.JdGoods

/** Read a product from the authenticated JD order search after verifying the result's identifier. */
object JdOrderResolver {

    private const val TAG = "JdResolver"
    private const val ORDER_CENTER = "https://wqs.jd.com/order/orderlist_merge.shtml"

    private data class QEntry(
        val act: Activity,
        val cookies: String,
        val mailNo: String,
        val orderNumber: Boolean,
        val cb: (JdGoods?) -> Unit
    )

    private val handler = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var busy = false
    private var started = false
    private var searchScraped = false
    private val queue = ArrayDeque<QEntry>()

    fun resolveWith(act: Activity, jdCookies: String, mailNo: String, orderNumber: Boolean, callback: (JdGoods?) -> Unit) {
        handler.post {
            queue.add(QEntry(act, jdCookies, mailNo, orderNumber, callback))
            next()
        }
    }

    private fun next() {
        if (busy || queue.isEmpty()) return
        val e = queue.removeAt(0)
        busy = true
        start(e.act, e.cookies, e.mailNo, e.orderNumber, e.cb)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun start(act: Activity, jdCookies: String, mailNo: String, orderNumber: Boolean, cb: (JdGoods?) -> Unit) {
        if (act.isFinishing || act.isDestroyed) {
            busy = false
            cb(null)
            next()
            return
        }
        val w = WebView(act)
        web = w
        WebView.setWebContentsDebuggingEnabled(true)
        w.setBackgroundColor(0x00000000)
        w.alpha = 0.01f
        w.importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = "Mozilla/5.0 (Linux; Android 16; 25102RKBEC Build/BP2A.250605.031.A3) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        }
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(w, true)
        for (part in jdCookies.split(";")) {
            val kv = part.trim().split("=", limit = 2)
            if (kv.size == 2 && kv[0].isNotBlank()) {
                cm.setCookie("https://www.jd.com", "${kv[0]}=${kv[1]}")
                cm.setCookie("https://wqs.jd.com", "${kv[0]}=${kv[1]}")
                cm.setCookie("https://trade.m.jd.com", "${kv[0]}=${kv[1]}")
                cm.setCookie("https://api.m.jd.com", "${kv[0]}=${kv[1]}")
                cm.setCookie("https://jingfen.jd.com", "${kv[0]}=${kv[1]}")
            }
        }
        cm.flush()
        // 隐藏挂载到 decor 底部：拿到真实布局尺寸，但不遮挡界面、不抢触摸
        try {
            val decor = act.window.decorView as? ViewGroup
            decor?.addView(
                w, 0,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        } catch (e: Throwable) {
            Log.w(TAG, "attach fail: $e")
        }

        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (web !== w) return
                val page = Uri.parse(url)
                if (page.host == "plogin.m.jd.com") {
                    finish(cb, null)
                    return
                }
                if (page.host in setOf("trade.m.jd.com", "o.m.jd.com") && page.getQueryParameter("orderType") == "search") {
                    if (searchScraped) return
                    searchScraped = true
                    handler.postDelayed({ if (web === w) scrapeResult(view, mailNo, orderNumber, cb) }, 3000)
                    return
                }
                if (started) return
                val orderList = page.host in setOf("wqs.jd.com", "trade.m.jd.com", "o.m.jd.com") &&
                    (page.path.orEmpty().contains("/orderlist") || page.path == "/list")
                if (orderList) {
                    started = true
                    // 直接导航到搜索页，用 URL 参数带单号，跳过输入框交互
                    handler.postDelayed({
                        val searchUrl = "https://trade.m.jd.com/order/orderlist_jdm.shtml?orderType=search&searchKey=${Uri.encode(mailNo)}&sceneval="
                        if (web === w) view.loadUrl(searchUrl)
                    }, 1500)
                }
            }
        }
        w.loadUrl(ORDER_CENTER)
        handler.postDelayed({ if (web === w) finish(cb, null) }, 12_000)
    }

    private fun scrapeResult(w: WebView, mailNo: String, orderNumber: Boolean, cb: (JdGoods?) -> Unit) {
        w.evaluateJavascript(
            """(function(){
                var imgs=[].slice.call(document.querySelectorAll('img')).map(function(i){return i.src;}).filter(function(s){return s.indexOf('360buyimg')>=0;});
                var lines=document.body.innerText.split('\n').map(function(s){return s.trim();}).filter(function(s){return s.length>0;});
                return JSON.stringify({url:location.href,imgs:imgs,lines:lines});
            })()"""
        ) { value ->
            if (web === w) finish(cb, parseGoods(value, mailNo, orderNumber))
        }
    }

    private fun jsJson(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length - 1)
            s = s.replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", "\n")
        }
        return s
    }

    private fun parseGoods(raw: String, mailNo: String, orderNumber: Boolean): JdGoods? {
        return try {
            val root = org.json.JSONObject(jsJson(raw))
            val url = root.optString("url")
            if (Uri.parse(url).getQueryParameter("searchKey") != mailNo) return null
            val lines = root.optJSONArray("lines") ?: return null
            val imgs = root.optJSONArray("imgs") ?: return null
            // 第一张订单卡：以第一个“实付”行为界，卡内最长行为商品名，xN 为数量
            var priceIdx = -1
            for (i in 0 until lines.length()) {
                if (lines.getString(i).contains("实付")) {
                    priceIdx = i
                    break
                }
            }
            if (priceIdx < 0) return null
            val label = if (orderNumber) "订单(?:编号|号)" else "(?:运单|物流单|快递单)(?:编号|号)?"
            val identifier = Regex("$label\\s*[:：]?\\s*${Regex.escape(mailNo)}(?![a-zA-Z0-9])", RegexOption.IGNORE_CASE)
            if ((0..priceIdx).none { identifier.containsMatchIn(lines.optString(it)) }) return null
            var name = ""
            var count = ""
            for (i in 0..priceIdx) {
                val line = lines.getString(i).trim()
                if (line.matches(Regex("x\\d+")) && count.isEmpty()) {
                    count = line
                    continue
                }
                if (line.length in 6..120 && line.length > name.length &&
                    !line.contains(mailNo, ignoreCase = true) && !line.contains("实付") &&
                    !line.contains("¥") && !line.contains("￥")
                ) {
                    name = line
                }
            }
            val imgList = (0 until imgs.length()).map { imgs.getString(it) }
            val img = imgList.firstOrNull { it.contains("/n0/") || it.contains("/n1/") || it.contains("/n2/") }
                ?: imgList.firstOrNull { it.length > 40 && !it.contains("storage.") }
                ?: ""
            if (name.isBlank()) null else JdGoods(name = name, imageUrl = img, count = count)
        } catch (e: Throwable) {
            Log.w(TAG, "parse fail: $e")
            null
        }
    }





    private fun finish(cb: (JdGoods?) -> Unit, goods: JdGoods?) {
        val closed = web ?: return
        web = null
        try {
            (closed.parent as? ViewGroup)?.removeView(closed)
            closed.destroy()
        } catch (e: Exception) {
            Log.w(TAG, "WebView cleanup failed", e)
        }
        busy = false
        started = false
        searchScraped = false
        cb(goods)
        next()
    }
}
