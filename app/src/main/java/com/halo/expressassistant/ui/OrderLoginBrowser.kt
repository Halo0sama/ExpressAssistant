package com.halo.expressassistant.ui

import android.app.Activity
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

internal class OrderLoginBrowser(
    web: WebView,
    platform: String,
    private val domain: String,
    private val hosts: List<String>,
    private val authCookies: List<String>
) {
    private val isolated = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    val cookies: CookieManager = if (isolated) {
        WebViewCompat.setProfile(web, "express-login-$platform")
        WebViewCompat.getProfile(web).cookieManager
    } else {
        CookieManager.getInstance()
    }

    fun open(web: WebView, url: String) {
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(web, true)
        if (isolated) {
            cookies.removeAllCookies {
                cookies.flush()
                val activity = web.context as? Activity
                if (activity?.isDestroyed != true && activity?.isFinishing != true) web.loadUrl(url)
            }
        } else {
            clearCookies(cookies, domain, hosts, authCookies)
            web.loadUrl(url)
        }
    }

    companion object {
        fun clearCookies(cookies: CookieManager, domain: String, hosts: List<String>, names: List<String>) {
            for (host in hosts) {
                for (name in names) {
                    cookies.setCookie(host, "$name=; Max-Age=0; Path=/")
                    cookies.setCookie(host, "$name=; Max-Age=0; Path=/; Domain=$domain")
                }
            }
            cookies.flush()
        }
    }
}
