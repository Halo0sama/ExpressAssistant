package com.halo.expressassistant.api

internal class PlatformSessionExpired : IllegalStateException(MESSAGE) {
    companion object {
        const val MESSAGE = "登录已过期"
    }
}
