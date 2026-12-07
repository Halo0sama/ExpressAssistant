package com.halo.expressassistant.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.halo.expressassistant.data.arrivalText
import com.halo.expressassistant.data.isAwaitingPickup
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.halo.expressassistant.R
import com.halo.expressassistant.ai.AiClient
import com.halo.expressassistant.ai.TransportPrediction
import com.halo.expressassistant.ai.PredictionFailure
import com.halo.expressassistant.data.TrackingSnapshot
import com.halo.expressassistant.api.KuaiDi100
import com.halo.expressassistant.api.EtaParser
import com.halo.expressassistant.api.XiaomiDetail
import com.halo.expressassistant.data.ExpressDetail
import com.halo.expressassistant.data.ExpressItem
import com.halo.expressassistant.data.Store
import com.halo.expressassistant.databinding.ActivityDetailBinding
import com.halo.expressassistant.data.progressFor
import com.halo.expressassistant.data.displayProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString

class DetailActivity : AppCompatActivity() {
    private var headerProgressText: TextView? = null
    private var sourceCookies: String = ""
    private var sourceAccountId: String = ""
    private var headerProgressBar: com.google.android.material.progressindicator.LinearProgressIndicator? = null
    private var headerEtaText: TextView? = null
    private var predictionStatus: TextView? = null
    private var goodsHolder: LinearLayout? = null
    private val resolveAttempted = HashSet<String>()
    private var resolving = false
    private var goodsItem: ExpressItem? = null
    private var goodsStatus: OrderGoodsLookup.Status? = null

    override fun onResume() {
        super.onResume()
        goodsItem?.let {
            resolveAttempted.remove(it.mailNo)
            goodsStatus = null
            refreshGoods(it)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Themes.apply(this)
        super.onCreate(savedInstanceState)
        val binding = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        EdgeToEdge.apply(this, binding.root)
        Paper.apply(this, binding.root, binding.toolbar)
        binding.toolbar.setNavigationOnClickListener { finish() }
        val rawItem = intent.getStringExtra("item")
        val mailNo = intent.getStringExtra("mailNo")
        val item = try {
            if (rawItem != null) {
                Store.json.decodeFromString<ExpressItem>(rawItem)
            } else if (mailNo != null) {
                Store.items(this).firstOrNull { it.mailNo == mailNo }
            } else {
                null
            }
        } catch (e: Throwable) {
            null
        }
        if (item == null) {
            binding.container.addView(text("数据错误"))
            return
        }
        binding.toolbar.inflateMenu(R.menu.detail_menu)
        val traceView = binding.toolbar.menu.findItem(R.id.action_trace).actionView
        if (traceView != null) {
            // 右移边距：按钮右边缘与下方卡片右边缘（屏幕右 12dp）齐平
            val container = traceView.parent as? ViewGroup
            (container?.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
                it.marginEnd = dp(12)
                container.layoutParams = it
            }
            val bg = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorPrimary, Color.BLUE))
            }
            traceView.background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x2EFFFFFF),
                bg,
                null
            )
            (traceView as? TextView)?.setTextColor(
                MaterialColors.getColor(this@DetailActivity, com.google.android.material.R.attr.colorOnPrimary, Color.WHITE)
            )
            traceView.setOnClickListener { onTraceClicked(item) }
        } else {
            binding.toolbar.setOnMenuItemClickListener { mi ->
                if (mi.itemId == R.id.action_trace) {
                    onTraceClicked(item)
                    true
                } else {
                    false
                }
            }
        }
        binding.container.addView(text("加载详情中…"))
        lifecycleScope.launch {
            try {
                // 轨迹按数据来源路由：京东件→京东物流页；淘宝件→菜鸟轨迹；拼多多件→H5 订单详情；小米件→小米详情
                // 多源绑定：按件归属账号取凭证（找不到回退该平台第一个启用账号）
                val account = Store.accountForItem(this@DetailActivity, item)
                val pddCookies = if (item.source == "pdd") account?.let { Store.cookieOf(it.payload) } ?: Store.pddCookies(this@DetailActivity) else ""
                val tbCookies = if (item.source == "taobao") account?.let { Store.cookieOf(it.payload) } ?: Store.tbCookies(this@DetailActivity) else ""
                val xiaomiCred = account?.let { Store.parseXiaomiCred(it.payload) } ?: Store.xiaomiCred(this@DetailActivity)
                // 当前件的渠道 Cookie 快照：跳转「原平台订单页」时注入应用内 WebView（登录态直达）
                sourceCookies = when (item.source) {
                    "jd" -> account?.let { Store.cookieOf(it.payload) } ?: Store.jdCookies(this@DetailActivity)
                    "taobao" -> account?.let { Store.cookieOf(it.payload) } ?: Store.tbCookies(this@DetailActivity)
                    "pdd" -> account?.let { Store.cookieOf(it.payload) } ?: Store.pddCookies(this@DetailActivity)
                    else -> ""
                }
                sourceAccountId = account?.id ?: ""
                // 首屏即时渲染：头部卡片数据全在本地，先上屏；轨迹区先占位——
                // 缓存命中下一刻即填，未命中后台抓取（京东/拼多多 WebView 要数秒）也不再白屏干等
                binding.container.removeAllViews()
                addHeader(binding.container, item)
                binding.container.addView(text("正在加载物流轨迹…"))
                var detail = when (item.source) {
                    "jd" -> {
                        // 京东轨迹缓存：有效期内直接显示（秒开），无缓存才走 WebView 抓取并回存
                        val cached = Store.jdTraces(this@DetailActivity, item.mailNo, done = item.state == 3)
                        if (cached != null) {
                            ExpressDetail(
                                mailNo = item.mailNo,
                                companyName = item.companyName,
                                state = item.state,
                                isReceived = item.state == 3,
                                data = cached,
                                eta = item.eta
                            )
                        } else {
                            val d = JdTrackFetcher.fetchWith(
                                this@DetailActivity, item,
                                account?.let { Store.cookieOf(it.payload) } ?: Store.jdCookies(this@DetailActivity)
                            )
                            if (d.data.isNotEmpty()) {
                                Store.saveJdTrace(this@DetailActivity, item.mailNo, d.data, done = item.state == 3)
                            }
                            d
                        }
                    }
                    "taobao" -> {
                        // 淘宝（菜鸟）轨迹缓存：有效期内直接显示（秒开），无缓存才抓取并回存
                        val cached = Store.tbTraces(this@DetailActivity, item.mailNo, done = item.state == 3)
                        if (cached != null) {
                            ExpressDetail(
                                mailNo = item.mailNo,
                                companyName = item.companyName,
                                state = item.state,
                                isReceived = item.state == 3,
                                data = cached,
                                eta = item.eta
                            )
                        } else {
                            val traces = if (item.queryChannel.isNotBlank()) {
                                com.halo.expressassistant.api.TbOrders.fetchSsrTracesWith(tbCookies, item.queryChannel)
                            } else {
                                null
                            } ?: CaiNiaoGoodsResolver.fetchTracesWith(tbCookies, item.mailNo)
                            val tracesOrEmpty = traces ?: emptyList()
                            if (tracesOrEmpty.isNotEmpty()) {
                                Store.saveTbTrace(this@DetailActivity, item.mailNo, tracesOrEmpty, done = item.state == 3)
                            }
                            ExpressDetail(
                                mailNo = item.mailNo,
                                companyName = item.companyName,
                                state = item.state,
                                isReceived = item.state == 3,
                                data = traces ?: emptyList(),
                                eta = item.eta
                            )
                        }
                    }
                    "pdd" -> {
                        // 轨迹缓存：3 小时内直接显示，不重新走 WebView 流程
                        val cached = Store.pddTraces(this@DetailActivity, item.mailNo)
                        val traces = cached ?: PddTraceFetcher.fetchWith(this@DetailActivity, item, pddCookies).also { r ->
                            if (r != null) PddTraceFetcher.applyTraceToItem(this@DetailActivity, item, r)
                        }
                        ExpressDetail(
                            mailNo = item.mailNo,
                            companyName = item.companyName,
                            state = item.state,
                            isReceived = item.state == 3,
                            data = traces ?: emptyList(),
                            eta = item.eta
                        )
                    }
                    else -> try {
                        if (Store.accounts(this@DetailActivity, Store.CH_XIAOMI).any { it.enabled }) {
                            XiaomiDetail.fetchWith(this@DetailActivity, item, xiaomiCred)
                        } else {
                            throw IllegalStateException("no xiaomi login")
                        }
                    } catch (e: Throwable) {
                        if (Store.kd100Fallback(this@DetailActivity)) {
                            KuaiDi100.fetchDetail(this@DetailActivity, item)
                        } else {
                            throw e
                        }
                    }
                }
                if (detail.data.isEmpty() && Store.kd100Fallback(this@DetailActivity) && item.source == "xiaomi") {
                    detail = KuaiDi100.fetchDetail(this@DetailActivity, item)
                }
                binding.container.removeAllViews()
                // 从完整轨迹解析取件码（列表文本里可能没有），并与轨迹快照原子合并
                val extractedPickup = GoodsPresentation.pickupCodeFromParts(
                    detail.data.map { it.context } + item.latestText
                ).orEmpty()
                val currentItem = Store.updateItem(this@DetailActivity, item.mailNo) { cur ->
                    val merged = TrackingSnapshot.merge(cur, detail)
                    if (merged.pickupCode.isBlank() && extractedPickup.isNotBlank()) {
                        merged.copy(pickupCode = extractedPickup)
                    } else merged
                } ?: TrackingSnapshot.merge(item, detail).let { merged ->
                    if (merged.pickupCode.isBlank() && extractedPickup.isNotBlank()) {
                        merged.copy(pickupCode = extractedPickup)
                    } else merged
                }
                addHeader(binding.container, currentItem)
                if (detail.data.isEmpty()) {
                    binding.container.addView(text("暂无物流轨迹"))
                } else {
                    addTimeline(binding.container, detail)
                    when {
                        // 已完成：进度即 100%，不再调用 AI 计算（省 2~5s 时延与 token）
                        currentItem.state == 3 || currentItem.stateNum == 107 -> {
                            headerProgressText?.text = "运输进度：100%"
                            headerProgressBar?.isIndeterminate = false
                            headerProgressBar?.setProgressCompat(100, true)
                        }
                        // 待取件（快递柜/驿站）：已送达待自提，无需重复预测未来送达时间
                        isAwaitingPickup(currentItem) -> {
                            headerProgressText?.text = "运输进度：95%"
                            headerProgressBar?.isIndeterminate = false
                            headerProgressBar?.setProgressCompat(95, true)
                        }
                        // 已终止/异常：维持「已终止」文案，无需进度
                        currentItem.state == 4 || currentItem.stateNum in 108..111 -> {}
                        TransportPrediction.needsRefresh(currentItem, Store.addressForItem(this@DetailActivity, currentItem)) -> computeAiProgress(
                            currentItem,
                            AiClient.formatTrajectory(detail.data)
                        )
                    }
                }
            } catch (e: Throwable) {
                binding.container.removeAllViews()
                binding.container.addView(text("加载失败：${e.message}"))
            }
        }
    }

    private fun addHeader(container: LinearLayout, item: ExpressItem) {
        headerEtaText = null
        predictionStatus = null
        val card = MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            radius = dp(20).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorBackground, Color.TRANSPARENT))
        }
        Paper.styleCard(this, card)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val links = try {
            org.json.JSONArray(item.jumpLinks)
        } catch (e: Throwable) {
            null
        }
        var appLink: String? = null
        var h5Link: String? = null
        if (links != null) {
            for (i in 0 until links.length()) {
                val o = links.optJSONObject(i)
                val link = o?.optString("link")
                when (o?.optString("type")) {
                    "app" -> if (appLink == null) appLink = link
                    "h5" -> if (h5Link == null) h5Link = link
                }
            }
        }
        // 全平台跳转兜底：jumpLinks 只有小米件自带；京东/淘宝/拼多多件按来源合成订单页链接，
        // 否则这些渠道的详情页从来没有「回原平台」入口
        if (appLink.isNullOrBlank() && h5Link.isNullOrBlank()) {
            when (item.source) {
                "jd" -> {
                    // 直达单页（deal_wuliu）实测会被京东侧间歇性弹「Hi~欢迎逛京东」空态（机制在京东侧无法突破），
                    // 按用户决定回退到**订单列表页**：登录态下稳定可用（trade.m.jd.com 直连，与抓取器同域）
                    h5Link = "https://trade.m.jd.com/orderlist_jdm.shtml"
                }
                "taobao" -> h5Link = if (item.queryChannel.isNotBlank()) {
                    "https://main.m.taobao.com/order/orderDetail.html?orderId=${item.queryChannel}"
                } else {
                    "https://main.m.taobao.com/order/orderList.htm"
                }
                "pdd" -> h5Link = "https://mobile.yangkeduo.com/order.html" +
                    if (item.queryChannel.isNotBlank()) "?order_id=${item.queryChannel}" else ""
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        val icon = ParcelThumbnail(this).apply {
            val size = resources.getDimensionPixelSize(R.dimen.parcel_thumbnail_size)
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(12) }
            bind(item.iconUrl)
        }
        row.addView(icon)
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = item.companyName
            textSize = 20f
            setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.textColorPrimary, Color.BLACK))
        })
        texts.addView(TextView(this).apply {
            text = item.mailNo
            textSize = 13f
            setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.textColorSecondary, Color.GRAY))
            setPadding(0, dp(4), 0, 0)
            isClickable = true
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("快递单号", item.mailNo))
                Toast.makeText(this@DetailActivity, "已复制单号 ${item.mailNo}", Toast.LENGTH_SHORT).show()
            }
        })
        if (item.pickupCode.isNotBlank()) {
            texts.addView(TextView(this).apply {
                text = "取件码：${item.pickupCode}（点击复制）"
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorPrimary, Color.BLUE))
                setPadding(0, dp(4), 0, 0)
                isClickable = true
                setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("取件码", item.pickupCode))
                    Toast.makeText(this@DetailActivity, "已复制取件码 ${item.pickupCode}", Toast.LENGTH_SHORT).show()
                }
            })
        }
        if (item.carrierName.isNotBlank()) {
            texts.addView(TextView(this).apply {
                text = "承运商：${item.carrierName}"
                textSize = 12f
                setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.textColorSecondary, Color.GRAY))
            })
        }
        if (item.accountLabel.isNotBlank()) {
            texts.addView(TextView(this).apply {
                text = "来自绑定：${item.accountLabel}"
                textSize = 12f
                setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.textColorSecondary, Color.GRAY))
                setPadding(0, dp(2), 0, 0)
            })
        }
        val addrLabel = Store.addressLabelForItem(this, item)
        if (!addrLabel.isNullOrBlank()) {
            texts.addView(TextView(this).apply {
                text = "收件地址：$addrLabel" + if (item.addressId.isNotBlank()) "（已指定）" else "（全局默认）"
                textSize = 12f
                setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.textColorSecondary, Color.GRAY))
                setPadding(0, dp(2), 0, 0)
            })
        }
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (appLink != null || h5Link != null) {
            row.addView(ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(4) }
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(9), dp(9), dp(9), dp(9))
                setImageResource(R.drawable.ic_widget_open)
                setColorFilter(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorPrimary, Color.BLUE))
                contentDescription = "这是什么快递 · 查看来源"
                setBackgroundResource(selectableItemBackground())
                isClickable = true
                isFocusable = true
                setOnClickListener { openSource(item, appLink, h5Link) }
            })
        }
        content.addView(row)
        val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        goodsHolder = holder
        goodsItem = item
        content.addView(holder)
        refreshGoods(item)

        val progress = displayProgress(item)
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        statusRow.addView(TextView(this).apply {
            text = item.stateLabel()
            textSize = 15f
            setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorPrimary, Color.BLUE))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val progressText = TextView(this).apply {
            text = if (item.stateNum in 108..111) "已终止"
            else if (progress >= 0) "运输进度：$progress%"
            else "运输进度：计算中…"
            textSize = 14f
            setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorPrimary, Color.BLUE))
        }
        headerProgressText = progressText
        statusRow.addView(progressText)
        content.addView(statusRow)
        if (item.stateNum !in 108..111) {
            val bar = com.google.android.material.progressindicator.LinearProgressIndicator(this).apply {
                max = 100
                isIndeterminate = progress < 0
                if (progress >= 0) setProgressCompat(progress, true)
                trackThickness = dp(6)
                setIndicatorColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorPrimary, Color.BLUE))
                setTrackColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorControlNormal, Color.LTGRAY))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    leftMargin = dp(18)
                    rightMargin = dp(18)
                    bottomMargin = dp(18)
                }
            }
            headerProgressBar = bar
            content.addView(bar)
            val eta = item.arrivalText()
            val etaText = TextView(this).apply {
                text = "预计送达：$eta"
                visibility = if (eta.isBlank()) View.GONE else View.VISIBLE
                textSize = 14f
                setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorPrimary, Color.BLUE))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    leftMargin = dp(18)
                    rightMargin = dp(18)
                    bottomMargin = dp(18)
                }
            }
            headerEtaText = etaText
            content.addView(etaText)
            predictionStatus = TextView(this).apply {
                visibility = View.GONE
                textSize = 12f
                setPadding(dp(18), 0, dp(18), dp(12))
                setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.textColorSecondary, Color.GRAY))
            }.also { content.addView(it) }
        } else {
            content.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)).apply {
                    leftMargin = dp(18)
                    rightMargin = dp(18)
                    bottomMargin = dp(18)
                }
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    setColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorControlNormal, Color.LTGRAY))
                }
            })
        }
        card.addView(content)
        container.addView(card)
    }

    private fun refreshGoods(item: ExpressItem) {
        val holder = goodsHolder ?: return
        holder.removeAllViews()
        val cached = Store.jdGoods(this)[item.mailNo]
        if (cached != null && cached.name.isNotBlank()) {
            holder.addView(goodsRow(cached))
            return
        }
        val initial = OrderGoodsLookup.initialStatus(this, item)
        val status = initial ?: goodsStatus
        val message = when {
            status == OrderGoodsLookup.Status.LOGIN_REQUIRED -> "商品名待同步 · 去平台登录"
            status == OrderGoodsLookup.Status.NO_ACCESS -> status.message
            else -> null
        }
        if (message != null) {
            holder.addView(TextView(this).apply {
                text = message
                textSize = 13f
                setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.textColorSecondary, Color.GRAY))
                setPadding(dp(18), 0, dp(18), dp(8))
                if (status == OrderGoodsLookup.Status.LOGIN_REQUIRED) {
                    isFocusable = true
                    setOnClickListener { openGoodsPlatform(item) }
                }
            })
        }
        if (initial == null && resolveAttempted.add(item.mailNo)) startResolve(item, silent = true)
    }

    private fun startResolve(item: ExpressItem, silent: Boolean = false) {
        if (resolving) return
        resolving = true
        resolveAttempted.add(item.mailNo)
        lifecycleScope.launch {
            try {
                val status = OrderGoodsLookup.lookup(this@DetailActivity, item, force = !silent)
                goodsStatus = status
                if (!silent) {
                    if (status == OrderGoodsLookup.Status.LOGIN_REQUIRED) {
                        openGoodsPlatform(item)
                    } else {
                        Toast.makeText(this@DetailActivity, status.message, Toast.LENGTH_SHORT).show()
                    }
                }
                if (status == OrderGoodsLookup.Status.FOUND) {
                    val goods = Store.jdGoods(this@DetailActivity)[item.mailNo]
                    if (goods != null && goods.shortName.isBlank() && goods.name.length > 12) {
                        lifecycleScope.launch { GoodsPresentation.shortNameOf(this@DetailActivity, item.mailNo, goods.name) }
                    }
                }
                if (!isFinishing) refreshGoods(item)
            } finally {
                resolving = false
            }
        }
    }

    private fun openGoodsPlatform(item: ExpressItem) {
        startActivity(Intent(this, SettingsActivity::class.java)
            .putExtra(SettingsActivity.EXTRA_PLATFORM, OrderGoodsLookup.channelOf(item)))
    }

    private fun onTraceClicked(item: ExpressItem) {
        val cached = Store.jdGoods(this)[item.mailNo]
        if (cached != null && cached.name.isNotBlank()) {
            showGoodsSheet(item, cached)
        } else {
            startResolve(item)
        }
    }

    private fun showGoodsSheet(item: ExpressItem, goods: com.halo.expressassistant.data.JdGoods) {
        val (sheet, container) = Sheets.create(this, "商品溯源")
        container.addView(
            TextView(this).apply {
                text = "商品信息来自电商平台订单数据（京东 / 菜鸟 / 拼多多），已缓存在本地。"
                textSize = 13f
                setTextColor(MaterialColors.getColor(this@DetailActivity, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY))
                setPadding(0, 0, 0, dp(10))
            }
        )
        container.addView(goodsRow(goods))
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        buttons.addView(
            MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "重新解析"
                setOnClickListener {
                    sheet.dismiss()
                    startResolve(item)
                }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) }
        )
        buttons.addView(
            MaterialButton(this).apply {
                text = "好的"
                setOnClickListener { sheet.dismiss() }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        container.addView(buttons)
        sheet.show()
    }

    private fun goodsRow(goods: com.halo.expressassistant.data.JdGoods): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(2), dp(18), dp(12))
        }
        row.addView(ParcelThumbnail(this).apply {
            val size = resources.getDimensionPixelSize(R.dimen.parcel_thumbnail_size)
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(12) }
            bind(goods.imageUrl)
        })
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = goods.name
            textSize = 15f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.textColorPrimary, Color.BLACK))
        })
        if (goods.count.isNotBlank()) {
            texts.addView(TextView(this).apply {
                text = goods.count
                textSize = 12f
                setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.textColorSecondary, Color.GRAY))
                setPadding(0, dp(2), 0, 0)
            })
        }
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun selectableItemBackground(): Int {
        val typed = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, typed, true)
        return typed.resourceId
    }

    private fun openSource(item: ExpressItem, appLink: String?, h5Link: String?) {
        // 京东/淘宝/拼多多：走应用内 WebView 并注入登录态 Cookie——外部浏览器没有我们的会话，
        // 直接外跳只会到平台登录页；注入后 H5 订单页登录态直达
        if (item.source in setOf("jd", "taobao", "pdd") && !h5Link.isNullOrBlank()) {
            startActivity(
                android.content.Intent(this, SourceWebActivity::class.java)
                    .putExtra(SourceWebActivity.EXTRA_URL, h5Link)
                    .putExtra(SourceWebActivity.EXTRA_SOURCE, item.source)
                    .putExtra(SourceWebActivity.EXTRA_COOKIES, sourceCookies)
                    .putExtra(SourceWebActivity.EXTRA_ACCOUNT_ID, sourceAccountId)
                    .putExtra(
                        SourceWebActivity.EXTRA_TITLE,
                        when (item.source) {
                            "jd" -> "京东订单页"
                            "taobao" -> "淘宝订单页"
                            else -> "拼多多订单页"
                        }
                    )
            )
            return
        }
        fun tryOpen(link: String?): Boolean {
            if (link.isNullOrBlank()) return false
            return try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
                true
            } catch (e: Throwable) {
                false
            }
        }
        if (!tryOpen(appLink) && !tryOpen(h5Link)) {
            Toast.makeText(this, "没有可打开的来源应用", Toast.LENGTH_SHORT).show()
        }
    }

    private fun addTimeline(container: LinearLayout, detail: ExpressDetail) {
        val points = TrackingSnapshot.ordered(detail.data)
        for (i in points.indices) {
            val p = points[i]
            val isLast = i == points.size - 1
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(2) }
            }
            val rail = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.MATCH_PARENT)
            }
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).apply {
                    topMargin = dp(6)
                }
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorPrimary, Color.BLUE))
                }
            }
            rail.addView(dot)
            if (!isLast) {
                rail.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(2), 0, 1f)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                        setColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorControlNormal, Color.LTGRAY))
                    }
                })
            }
            row.addView(rail)
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, dp(8), dp(20))
            }
            content.addView(TextView(this).apply {
                text = p.time
                textSize = 14f
                setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.colorPrimary, Color.BLUE))
            })
            content.addView(TextView(this).apply {
                text = p.context
                textSize = 16f
                setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.textColorPrimary, Color.BLACK))
                setLineSpacing(dp(4).toFloat(), 1f)
                setPadding(0, dp(6), 0, 0)
            })
            row.addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            container.addView(row)
        }
    }

    private fun text(content: String): TextView = TextView(this).apply {
        text = content
        setPadding(dp(12), dp(12), dp(12), dp(12))
        textSize = 15f
        setTextColor(MaterialColors.getColor(this@DetailActivity, android.R.attr.textColorSecondary, Color.GRAY))
    }

    private suspend fun computeAiProgress(item: ExpressItem, trajectory: String) {
        try {
            val prediction = AiClient.computeProgress(this, item, trajectory, Store.addressForItem(this, item))
            if (!prediction.valid) {
                showPredictionFailure(item, trajectory, "本次未获得可靠的 AI 预测，点击重试")
                return
            }
            val saved = Store.updateItem(this, item.mailNo) {
                prediction.applyTo(it, Store.addressForItem(this, it))
            } ?: item
            val progress = displayProgress(saved)
            headerProgressText?.text = if (progress >= 0) "运输进度：$progress%" else "运输进度：暂无预测"
            headerProgressBar?.isIndeterminate = false
            if (progress >= 0) headerProgressBar?.setProgressCompat(progress, true)
            val eta = saved.arrivalText()
            headerEtaText?.text = "预计送达：$eta"
            headerEtaText?.visibility = if (eta.isBlank()) View.GONE else View.VISIBLE
            predictionStatus?.visibility = View.GONE
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Prediction is optional: its failure must never erase real tracking data.
            showPredictionFailure(item, trajectory, PredictionFailure.message(e))
        }
    }

    private fun showPredictionFailure(item: ExpressItem, trajectory: String, message: String) {
        val current = Store.items(this).firstOrNull { it.mailNo == item.mailNo } ?: item
        val progress = displayProgress(current)
        headerProgressText?.text = if (progress >= 0) "运输进度：$progress%" else "运输进度：暂无预测"
        headerProgressBar?.isIndeterminate = false
        predictionStatus?.apply {
            text = message
            visibility = View.VISIBLE
            isClickable = true
            setOnClickListener {
                text = "正在重新预测…"
                isClickable = false
                lifecycleScope.launch {
                    val fresh = Store.items(this@DetailActivity).firstOrNull { it.mailNo == item.mailNo } ?: item
                    computeAiProgress(fresh, trajectory)
                }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

}
