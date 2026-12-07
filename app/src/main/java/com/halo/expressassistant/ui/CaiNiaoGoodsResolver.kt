package com.halo.expressassistant.ui

import android.content.Context
import android.util.Log
import com.halo.expressassistant.data.JdGoods
import com.halo.expressassistant.data.Store
import com.halo.expressassistant.api.PlatformSessionExpired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * 菜鸟商品溯源（淘宝系快递，需淘宝登录态）：
 * 调用 mtop 接口 queryalltrace（appKey=12574478，wapSign=md5(token&t&appKey&data)），
 * 从响应 data.result[0].packageItems 提取商品名称/图片/数量。
 * 无需 WebView，纯 OkHttp 实现。
 */
object CaiNiaoGoodsResolver {

    private const val TAG = "CaiNiaoResolver"
    private const val APPKEY = "12574478"
    private const val BASE =
        "https://acs.m.taobao.com/h5/mtop.taobao.logisticstracedetailservice.queryalltrace/1.0/"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 12; M2102K1C) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/105.0.0.0 Mobile Safari/537.36 EdgA/105.0.1343.48"

    private val client = OkHttpClient.Builder().callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build()

    internal data class GoodsResult(val goods: JdGoods?, val buyerAccess: Boolean?)

    internal suspend fun fetchGoods(cookies: String, mailNo: String): GoodsResult? =
        queryResultWith(cookies, mailNo, reportAuthFailure = true)?.let(::parseGoodsFromResult)

    /** 轨迹（供详情页时间线使用）——旧接口 */
    suspend fun fetchTraces(context: Context, mailNo: String): List<com.halo.expressassistant.data.DetailPoint>? =
        fetchTracesWith(Store.tbCookies(context), mailNo)

    /** 多源绑定：按指定淘宝账号凭证取轨迹 */
    suspend fun fetchTracesWith(cookies: String, mailNo: String): List<com.halo.expressassistant.data.DetailPoint>? =
        withContext(Dispatchers.IO) {
            val result = queryResultWith(cookies, mailNo) ?: return@withContext null
            try {
                val traces = result.optJSONArray("fullTraceDetail") ?: return@withContext null
                val points = ArrayList<com.halo.expressassistant.data.DetailPoint>()
                for (i in traces.length() - 1 downTo 0) {
                    val t = traces.getJSONObject(i)
                    points.add(
                        com.halo.expressassistant.data.DetailPoint(
                            context = t.optString("desc"),
                            time = t.optString("time"),
                            formattedTime = t.optString("time")
                        )
                    )
                }
                points
            } catch (e: Throwable) {
                Log.w(TAG, "fetchTraces parse fail: $e")
                null
            }
        }

    private suspend fun queryResultWith(
        tbCookies: String,
        mailNo: String,
        reportAuthFailure: Boolean = false
    ): JSONObject? = withContext(Dispatchers.IO) {
        if (tbCookies.isBlank()) return@withContext null
        try {
            // 1) 刷新 mtop token（从 Set-Cookie 拿新的 _m_h5_tk，手动管理 Cookie，避免 CookieJar 合并出双值）
            val jar = com.halo.expressassistant.data.PddSession.cookies(tbCookies).toMutableMap()
            runCatching {
                val (_, setCookies) = call("${BASE}?appKey=$APPKEY", tbCookies)
                for (header in setCookies.lineSequence()) {
                    val tokenCookie = header.substringBefore(';').split('=', limit = 2)
                    if (tokenCookie.size == 2 && tokenCookie[0] in setOf("_m_h5_tk", "_m_h5_tk_enc") && tokenCookie[1].isNotBlank()) {
                        jar[tokenCookie[0]] = tokenCookie[1]
                    }
                }
            }
            val cookiesToSend = jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
            val token = Regex("_m_h5_tk=([^;]+)").find(cookiesToSend)
                ?.groupValues?.get(1)?.substringBefore("_")
            if (token.isNullOrBlank()) {
                Log.w(TAG, "no _m_h5_tk token")
                return@withContext null
            }
            // 2) 组装 data + wapSign
            val dataObj = JSONObject()
                .put("mailNo", mailNo)
                .put("appName", "GUOGUO")
                .put("actor", "RECEIVER")
                .put("isAccoutOut", true)
                .put("isShowConsignDetail", true)
                .put("ignoreInvalidNode", true)
                .put("isUnique", true)
                .put("isStandard", true)
                .put("isShowItem", true)
                .put("isShowTemporalityService", true)
                .put("isShowCommonService", true)
                .put("isStandardActionCode", true)
                .put("isOrderByAction", true)
                .put("isShowExpressMan", true)
                .put("isShowProgressbar", true)
                .put("isShowLastOneService", true)
                .put("isShowServiceProvider", true)
                .put("isShowDeliveryProgress", true)
            val dataRaw = dataObj.toString()
            val t = System.currentTimeMillis().toString()
            val sign = md5("$token&$t&$APPKEY&$dataRaw")
            val url = BASE + "?jsv=2.3.18&appKey=$APPKEY&t=$t&sign=$sign" +
                    "&type=originaljson&data=" + URLEncoder.encode(dataRaw, "UTF-8")
            val (body, _) = call(url, cookiesToSend)
            selectParcel(JSONObject(body), mailNo)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PlatformSessionExpired) {
            if (reportAuthFailure) throw e else null
        } catch (e: Exception) {
            Log.w(TAG, "菜鸟查询失败（${e.javaClass.simpleName}）")
            if (reportAuthFailure) throw e else null
        }
    }

    internal fun selectParcel(root: JSONObject, mailNo: String): JSONObject? {
        val codes = root.optJSONArray("ret")
        if (codes != null) {
            val resultCodes = (0 until codes.length()).map { codes.optString(it).substringBefore("::") }
            if (resultCodes.any { it in setOf("FAIL_SYS_SESSION_EXPIRED", "FAIL_SYS_USER_NOT_LOGIN", "FAIL_SYS_LOGIN_REQUIRED") }) {
                throw PlatformSessionExpired()
            }
            check("SUCCESS" in resultCodes) { "菜鸟暂时无法读取包裹" }
        }
        val parcels = root.optJSONObject("data")?.optJSONArray("result") ?: return null
        return (0 until parcels.length()).asSequence().mapNotNull(parcels::optJSONObject)
            .filter { it.optString("mailNo").trim().equals(mailNo.trim(), ignoreCase = true) }
            .maxByOrNull { candidate ->
                val result = parseGoodsFromResult(candidate)
                when {
                    result.goods != null -> 2
                    result.buyerAccess == true -> 1
                    else -> 0
                }
            }
    }

    internal fun parseGoodsFromResult(parcel: JSONObject): GoodsResult {
        val access = parcel.optJSONObject("extPackageAttr")?.opt("isBuyer")
            ?.toString()?.lowercase()?.toBooleanStrictOrNull()
        if (access == false) return GoodsResult(null, false)
        val items = parcel.optJSONArray("packageItems") ?: return GoodsResult(null, access)
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val name = (item.opt("goodsName") as? String)?.trim().orEmpty()
            if (name.isBlank()) continue
            val image = sequenceOf("itemPic", "allPicUrl").mapNotNull { item.opt(it) as? String }
                .firstOrNull(String::isNotBlank).orEmpty()
            val qty = item.optInt("goodsQuantity", -1)
            return GoodsResult(
                JdGoods(name = name, imageUrl = if (image.startsWith("//")) "https:$image" else image,
                    count = if (qty > 0) "x$qty" else ""),
                access
            )
        }
        return GoodsResult(null, access)
    }

    private fun call(url: String, cookies: String): Pair<String, String> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Origin", "https://page.cainiao.com")
            .header("Referer", "https://page.cainiao.com/")
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("Cookie", cookies)
            .build()
        client.newCall(request).execute().use { resp ->
            if (resp.code == 401) throw PlatformSessionExpired()
            check(resp.isSuccessful) { "菜鸟请求失败（HTTP ${resp.code}）" }
            val body = resp.body?.string().orEmpty()
            val setCookies = resp.headers("Set-Cookie").joinToString("\n")
            return body to setCookies
        }
    }

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
