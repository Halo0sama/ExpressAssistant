package com.halo.expressassistant.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.halo.expressassistant.api.EtaParser
import com.halo.expressassistant.api.PlatformSessionExpired
import com.halo.expressassistant.data.PddSession
import com.halo.expressassistant.data.ExpressItem
import com.halo.expressassistant.data.JdGoods
import com.halo.expressassistant.data.Store
import com.halo.expressassistant.data.TrackingSnapshot
import org.json.JSONObject

/**
 * 京东包裹列表（无需小米登录）：隐藏 WebView 加载京东订单中心，
 * 网络层拦截 order_list_m 响应（页面 SDK 自动签名，绕开 h5st），
 * 滚动触发翻页，把订单转成 ExpressItem（source=jd）。
 */
object JdListFetcher {

    private const val TAG = "JdListFetcher"
    private const val ORDER_CENTER = "https://trade.m.jd.com/order/orderlist_jdm.shtml?orderType=all&source=m_outer_jx_order"

    private const val HOOK_JS = """
        (function(){
          function pushCap(s){
            try {
              var arr = [];
              if (window.name && window.name.charAt(0) === '[') { try { arr = JSON.parse(window.name); } catch(e){ arr = []; } }
              arr.push(s);
              window.name = JSON.stringify(arr);
            } catch(e) {}
          }
          window.__jdcb = function(data){ try{ pushCap(JSON.stringify(data)); }catch(e){} };
          function rewrite(v){ if (v && /callback=/.test(String(v))) { return String(v).replace(/callback=[a-zA-Z0-9_]+/, 'callback=__jdcb'); } return v; }
          var origCreate = document.createElement.bind(document);
          document.createElement = function(tag){
            var el = origCreate(tag);
            if (String(tag).toLowerCase() === 'script') {
              var origSet = el.setAttribute.bind(el);
              el.setAttribute = function(k, v){ if (k === 'src') { v = rewrite(v); } return origSet(k, v); };
            }
            return el;
          };
          try {
            var desc = Object.getOwnPropertyDescriptor(HTMLScriptElement.prototype, 'src');
            Object.defineProperty(HTMLScriptElement.prototype, 'src', {
              get: function(){ return desc.get.call(this); },
              set: function(v){ return desc.set.call(this, rewrite(v)); },
              configurable: true
            });
          } catch(e) {}
          var oo = XMLHttpRequest.prototype.open; var os = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.open = function(m,u){ this.__u=u; return oo.apply(this,arguments); };
          XMLHttpRequest.prototype.send = function(){ var self=this; this.addEventListener('load', function(){ try{ pushCap(self.responseText); }catch(e){} }); return os.apply(this,arguments); };
          var of = window.fetch; if (of) { window.fetch = function(input,init){ var p=of.apply(this,arguments); if(p&&p.then){p.then(function(r){try{ r.clone().text().then(function(t){ pushCap(t); }); }catch(e){}});} return p; }; }
        })();
    """

    private val handler = Handler(Looper.getMainLooper())
    private val jdHosts = listOf(ORDER_CENTER, "https://www.jd.com", "https://wqs.jd.com",
        "https://api.m.jd.com", "https://plogin.m.jd.com")
    fun fetch(
        act: Context,
        onDone: (List<ExpressItem>?, Map<String, JdGoods>, String?) -> Unit
    ) = fetchWith(act, Store.firstEnabledAccount(act, Store.CH_JD), onDone)

    /** 多源绑定：按指定京东账号凭证抓列表 */
    fun fetchWith(
        act: Context,
        account: com.halo.expressassistant.data.BoundAccount?,
        onDone: (List<ExpressItem>?, Map<String, JdGoods>, String?) -> Unit
    ): () -> Unit {
        var cancel: (() -> Unit)? = null
        val begin = Runnable { cancel = start(act, account, onDone) }
        handler.post(begin)
        return {
            handler.removeCallbacks(begin)
            handler.post { cancel?.invoke() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun start(
        act: Context,
        account: com.halo.expressassistant.data.BoundAccount?,
        onDone: (List<ExpressItem>?, Map<String, JdGoods>, String?) -> Unit
    ): () -> Unit {
        if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            onDone(null, emptyMap(), "京东订单同步需要更新系统 WebView")
            return {}
        }
        if (act is Activity && (act.isFinishing || act.isDestroyed)) {
            onDone(null, emptyMap(), "京东同步窗口已关闭")
            return {}
        }
        val captures = ArrayList<String>()
        var finished = false
        var scrollStarted = false
        val w = WebView(act)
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
        val jdCookies = account?.let { Store.cookieOf(it.payload) } ?: Store.jdCookies(act)
        val stored = PddSession.cookies(jdCookies)
        val pin = stored["pt_pin"]
        val live = PddSession.cookies(cm.getCookie(ORDER_CENTER).orEmpty())
        val storedKey = stored["pt_key"]
        val liveKey = live["pt_key"]
        if (!pin.isNullOrBlank() && !storedKey.isNullOrBlank() && (live["pt_pin"] != pin || liveKey != storedKey)) {
            // Use the same domain for both auth cookies to avoid sending stale duplicates.
            for (host in jdHosts) {
                for (key in listOf("pt_key", "pt_pin")) {
                    cm.setCookie(host, "$key=; Max-Age=0; Path=/")
                }
            }
            for ((key, value) in stored) {
                if (key in setOf("pt_key", "pt_pin")) {
                    cm.setCookie(ORDER_CENTER, "$key=$value; Domain=.jd.com; Path=/; Secure")
                } else if (key !in live || live["pt_pin"] != pin) {
                    cm.setCookie(ORDER_CENTER, "$key=$value; Path=/; Secure")
                }
            }
        }
        cm.flush()
        try {
            val decor = (act as? Activity)?.window?.decorView as? ViewGroup
            decor?.addView(w, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        } catch (e: Throwable) {
            Log.w(TAG, "attach fail: $e")
        }

        fun finish(result: List<ExpressItem>?, error: String?, cancelled: Boolean = false) {
            if (finished) return
            finished = true
            val (items, goods) = convert(captures, account)
            if (!cancelled && captures.isNotEmpty() && error != PlatformSessionExpired.MESSAGE && account != null) {
                val fresh = PddSession.cookies(cm.getCookie(ORDER_CENTER).orEmpty())
                if (pin != null && fresh["pt_pin"] == pin && !fresh["pt_key"].isNullOrBlank()) {
                    val cookie = (stored + fresh).entries.joinToString("; ") { "${it.key}=${it.value}" }
                    Store.recordAccountSession(act, Store.CH_JD, account, expired = false, freshCookies = cookie)
                    cm.flush()
                }
            }
            (w.parent as? ViewGroup)?.removeView(w)
            w.destroy()
            if (!cancelled) onDone(result ?: items, goods, error)
        }

        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (finished) return
                val uri = android.net.Uri.parse(url)
                Log.i(TAG, "page host=${uri.host} path=${uri.path}")
                if (uri.host == "plogin.m.jd.com" || uri.path.orEmpty().contains("nopasswordcmcc")) {
                    // A login redirect can briefly pass through passport while a valid session resumes.
                    handler.postDelayed({
                        if (!finished && w.url == url) finish(null, PlatformSessionExpired.MESSAGE)
                    }, 2_000)
                    return
                }
                val orderPage = (uri.host == "trade.m.jd.com" && uri.path.orEmpty().endsWith("orderlist_jdm.shtml")) ||
                    (uri.host == "o.m.jd.com" && uri.path.orEmpty().startsWith("/list"))
                if (orderPage && uri.getQueryParameter("orderType") != "search" && !scrollStarted) {
                    scrollStarted = true
                    handler.postDelayed({
                        if (!finished) scrollAndCollect(w, captures, account, { finished }) { items, error ->
                            finish(items, error)
                        }
                    }, 1_000)
                }
            }

            override fun onReceivedError(
                view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError
            ) {
                if (request.isForMainFrame) finish(null, "京东网页加载失败")
            }

        }
        // JS 级捕获钩子：改写 JSONP 回调，不动网络层
        androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
            w, HOOK_JS,
            setOf("https://trade.m.jd.com", "https://wqs.jd.com", "https://o.m.jd.com")
        )
        w.loadUrl(ORDER_CENTER)
        // 兜底超时
        handler.postDelayed({
            if (!finished) {
                Log.w(TAG, "timeout, finalize with ${captures.size} captures")
                finish(null, "京东列表超时（已用部分数据）")
            }
        }, 35_000)
        return { finish(null, null, cancelled = true) }
    }

    private fun scrollAndCollect(
        w: WebView,
        captures: ArrayList<String>,
        account: com.halo.expressassistant.data.BoundAccount?,
        finished: () -> Boolean,
        finish: (List<ExpressItem>?, String?) -> Unit
    ) {
        var rounds = 0
        var idleRounds = 0
        val runnable = object : Runnable {
            override fun run() {
                if (finished()) return
                rounds++
                w.evaluateJavascript("(window.name || '[]')") { value ->
                    if (finished()) return@evaluateJavascript
                    val size = captures.size
                    runCatching {
                        val arr = org.json.JSONArray(org.json.JSONTokener(value).nextValue() as String)
                        for (i in 0 until arr.length()) {
                            val body = arr.getString(i)
                            val orders = JSONObject(body).optJSONObject("body")?.optJSONArray("orderList")
                            if (orders != null && body !in captures) captures.add(body)
                        }
                    }
                    idleRounds = if (size == captures.size) idleRounds + 1 else 0
                    val (orders, _) = convert(captures, account)
                    val total = totalNum(captures)
                    val complete = captures.isNotEmpty() && (total == 0 || orders.size >= total || idleRounds >= 3)
                    if (complete || rounds >= 12 || (captures.isEmpty() && rounds >= 5)) {
                        val error = if (captures.isEmpty()) "京东订单页未返回数据" else null
                        finish(orders, error)
                    } else {
                        swipeUp(w)
                        handler.postDelayed(this, 1_900)
                    }
                }
            }
        }
        handler.post(runnable)
    }

    private fun swipeUp(w: WebView) {
        val width = w.width.toFloat()
        val height = w.height.toFloat()
        val x = width / 2f
        val downTime = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, height * 0.9f, 0)
        w.dispatchTouchEvent(down)
        var t = downTime
        for (i in 1..8) {
            t += 30
            val move = MotionEvent.obtain(downTime, t, MotionEvent.ACTION_MOVE,
                x, height * 0.9f - height * 0.11f * i, 0)
            w.dispatchTouchEvent(move)
            move.recycle()
        }
        val up = MotionEvent.obtain(downTime, t + 30, MotionEvent.ACTION_UP,
            x, height * 0.08f, 0)
        w.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    private fun totalNum(captures: List<String>): Int {
        for (body in captures) {
            runCatching {
                val total = JSONObject(body).getJSONObject("body").optInt("totalNum", 0)
                if (total > 0) return total
            }
        }
        return 0
    }

    private fun convert(
        captures: List<String>,
        account: com.halo.expressassistant.data.BoundAccount?
    ): Pair<List<ExpressItem>, Map<String, JdGoods>> {
        val byId = LinkedHashMap<String, ExpressItem>()
        val goodsMap = HashMap<String, JdGoods>()
        synchronized(captures) {
            for (body in captures) {
                runCatching {
                    val ol = JSONObject(body).getJSONObject("body").optJSONArray("orderList") ?: return@runCatching
                    for (i in 0 until ol.length()) {
                        val o = ol.getJSONObject(i)
                        val orderId = o.optString("orderId")
                        if (orderId.isBlank()) continue
                        val status = o.optJSONObject("orderStatusInfo")
                        val statusName = status?.optString("orderStatusName") ?: ""
                        if (statusName.contains("取消") || statusName.contains("关闭") ||
                            statusName.contains("退款") || statusName.contains("售后") ||
                            statusName.contains("待付款") || statusName.contains("未支付")) {
                            continue
                        }
                        val prog = o.optJSONObject("progressInfo")
                        val latestText = (prog?.optString("content") ?: "")
                            .ifBlank { o.optJSONObject("orderStatusInfo")?.optString("stateTip") ?: "" }
                            .ifBlank { statusName }
                        // 物流页完整参数（无 progressLink 的订单用订单字段拼装）
                        val trackLink = (prog?.optString("progressLink") ?: "").ifBlank {
                            val skuId = o.optJSONArray("wareInfoList")?.optJSONObject(0)?.optString("skuId") ?: ""
                            val shopId = o.optJSONObject("shopInfo")?.optString("shopId") ?: ""
                            val dealState = o.optJSONObject("orderStatusInfo")?.optString("originOrderStatus") ?: ""
                            "https://trade.m.jd.com/order/deal_wuliu_jdm.shtml?from=orderdetail" +
                                    "&dealState=$dealState&dealId=$orderId&orderType=${o.optString("orderType")}" +
                                    "&skuid=$skuId&shopid=$shopId&source=m_inner_orderList.track_orderTrack"
                        }
                        val latestTime = prog?.optString("tip") ?: ""
                        val awaitingPickup = !statusName.contains("完成") && !statusName.contains("签收") &&
                            (latestText.contains("暂存") || latestText.contains("快递柜") || latestText.contains("代收点") ||
                                latestText.contains("自提柜") || latestText.contains("待取"))
                        val outForDelivery = !statusName.contains("完成") && !statusName.contains("签收") &&
                            (latestText.contains("派送") || latestText.contains("派件") || latestText.contains("配送途中") ||
                                latestText.contains("正在为您") || latestText.contains("配送员"))
                        val state = when {
                            statusName.contains("完成") || statusName.contains("签收") -> 3
                            awaitingPickup || outForDelivery -> 5
                            statusName.contains("待发货") || statusName.contains("出库") -> 1
                            else -> 0
                        }
                        val stateNum = when {
                            state == 3 -> 107
                            awaitingPickup -> 106
                            state == 5 -> 105
                            state == 1 -> 103
                            else -> 104
                        }
                        val waybill = sequenceOf(prog, o).filterNotNull()
                            .flatMap { fields -> sequenceOf("waybillNo", "waybillCode", "mailNo", "trackingNo").map(fields::optString) }
                            .firstOrNull { it.matches(Regex("[A-Za-z0-9]{8,40}")) }
                        val mailNo = waybill ?: orderId
                        val item = ExpressItem(
                            id = orderId,
                            companyCode = "JDKD",
                            companyName = "京东商品快递",
                            mailNo = orderId,
                            latestText = latestText,
                            latestTime = latestTime,
                            state = state,
                            stateName = statusName,
                            provider = "JingDong",
                            stateNum = stateNum,
                            carrierName = TrackingSnapshot.carrierFromText(latestText),
                            eta = EtaParser.extract(latestText),
                            queryChannel = trackLink,
                            source = "jd",
                            accountId = account?.id ?: "",
                            accountLabel = account?.label ?: ""
                        )
                        byId[orderId] = item
                        val wares = o.optJSONArray("wareInfoList") ?: continue
                        val named = (0 until wares.length()).asSequence().mapNotNull(wares::optJSONObject)
                            .firstOrNull { (it.opt("wareName") as? String)?.isNotBlank() == true } ?: continue
                        val image = (named.opt("imageUrl") as? String).orEmpty()
                        val goods = JdGoods(
                            name = named.getString("wareName").trim(),
                            imageUrl = if (image.startsWith("//")) "https:$image" else image,
                            count = "x" + named.optInt("num", 1)
                        )
                        goodsMap[orderId] = goods
                        // A physical waybill from an order with several items may only cover part of the order.
                        if (wares.length() == 1) goodsMap[mailNo] = goods
                    }
                }
            }
        }
        return byId.values.toList() to goodsMap
    }
}
