package com.halo.expressassistant.ai

/** Keep provider errors actionable without displaying upstream bodies or credentials. */
object PredictionFailure {
    fun message(error: Throwable): String {
        val causes = generateSequence(error) { it.cause }.take(8).toList()
        val text = causes.joinToString(" ") { it.message.orEmpty() }
        return when {
            text.contains("com.halo.skylark") || text.contains("云雀") ->
                "AI 配置暂不可用，可使用本应用接口或重新同步配置"
            text.contains("HTTP 401") || text.contains("HTTP 403") -> "AI 接口认证失败，请检查接口配置后重试"
            text.contains("HTTP 402") -> "AI 接口额度不足，请检查接口账户后重试"
            causes.any { it is java.net.SocketTimeoutException } -> "AI 预测超时，点击重试"
            else -> "AI 预测暂不可用，点击重试"
        }
    }
}
