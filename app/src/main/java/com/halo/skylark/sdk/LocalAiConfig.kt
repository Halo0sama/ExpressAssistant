package com.halo.skylark.sdk

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Each client owns a separate encrypted copy. No running hub is needed to read it. */
internal class LocalAiConfig(context:Context) {
    private val prefs=context.getSharedPreferences("skylark_ai_copy",0)
    private fun key():SecretKey {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
        (ks.getKey("skylark.ai.copy",null) as? SecretKey)?.let {return it}
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {init(KeyGenParameterSpec.Builder("skylark.ai.copy",KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())}.generateKey()
    }
    @Synchronized fun save(config:JSONObject) {
        AiWire.endpoint(config.getString("base_url"),config.getString("protocol"))
        require(config.getString("api_key").isNotBlank() && config.getString("model").isNotBlank()) {"中枢供应商配置不完整"}
        val c=Cipher.getInstance("AES/GCM/NoPadding").apply {init(Cipher.ENCRYPT_MODE,key())}
        check(prefs.edit().putString("config",Base64.encodeToString(c.iv+c.doFinal(config.toString().toByteArray()),Base64.NO_WRAP)).commit())
    }
    @Synchronized fun read():JSONObject? {
        val value=prefs.getString("config",null) ?: return null
        val bytes=Base64.decode(value,Base64.NO_WRAP)
        val c=Cipher.getInstance("AES/GCM/NoPadding").apply {init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes.copyOfRange(0,12)))}
        return JSONObject(String(c.doFinal(bytes.copyOfRange(12,bytes.size))))
    }
}

internal object LocalAiTransport {
    private val http=okhttp3.OkHttpClient.Builder().addInterceptor(AiStats.interceptor()).connectTimeout(20,java.util.concurrent.TimeUnit.SECONDS).readTimeout(120,java.util.concurrent.TimeUnit.SECONDS).callTimeout(150,java.util.concurrent.TimeUnit.SECONDS).retryOnConnectionFailure(false).followRedirects(false).build()
    fun respond(config:JSONObject,request:JSONObject):JSONObject {
        val protocol=config.getString("protocol")
        val copy=JSONObject(request.toString())
        val effort=config.optString("reasoning_effort","auto")
        if(effort!="auto") copy.put("reasoning",JSONObject().put("effort",effort)) else copy.remove("reasoning")
        val body=AiWire.request(copy,protocol,config.getString("model"))
        val builder=okhttp3.Request.Builder().url(AiWire.endpoint(config.getString("base_url"),protocol))
        if(protocol=="anthropic") builder.header("x-api-key",config.getString("api_key")).header("anthropic-version",config.optString("api_version","2026-10-21"))
        else builder.header("Authorization","Bearer ${config.getString("api_key")}")
        val req=builder.post(body.toString().toRequestBody("application/json".toMediaType())).build()
        try {
            http.newCall(req).execute().use { response ->
                val status=response.code
                if(status !in 200..299) throw HubException("本地 AI 供应商请求失败（HTTP $status），请检查同步配置或稍后重试","LOCAL_AI_HTTP",status==429||status>=500,HubSubmission.REJECTED)
                val source=response.body?.source() ?: error("AI 返回空响应")
                require(!source.request(1_000_001)){"AI 响应过大"}
                val result=AiWire.response(JSONObject(source.readUtf8()),protocol)
                if(result.optString("status")!="completed") throw HubException("AI 响应未完成，本轮未执行工具","LOCAL_AI_INCOMPLETE",true)
                return result
            }
        } catch(e:java.io.IOException) {throw HubException("本地 AI 连接中断，本次结果未知，请确认后重试","LOCAL_AI_NETWORK",true,HubSubmission.UNKNOWN,cause=e)}
    }
}
