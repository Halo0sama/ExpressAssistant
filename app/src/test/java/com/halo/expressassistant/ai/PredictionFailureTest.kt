package com.halo.expressassistant.ai

import org.junit.Assert.*
import org.junit.Test

class PredictionFailureTest {
    @Test fun unavailableHubIsActionableAndDoesNotExposeUpstreamDetails() {
        val message = PredictionFailure.message(IllegalArgumentException("Unknown authority com.halo.skylark.hub secret-body"))
        assertTrue(message.contains("本应用接口"))
        assertFalse(message.contains("请打开中枢"))
        assertTrue(message.contains("重新同步"))
        assertFalse(message.contains("secret-body"))
    }
    @Test fun credentialErrorsDoNotEchoTheProviderBody() {
        val message = PredictionFailure.message(IllegalStateException("HTTP 401: private upstream response"))
        assertTrue(message.contains("认证失败"))
        assertFalse(message.contains("private"))
    }
    @Test fun networkFailureIsSeparateFromTrackingFailure() {
        assertTrue(PredictionFailure.message(java.net.SocketTimeoutException()).contains("AI 预测超时"))
    }
}
