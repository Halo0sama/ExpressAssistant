package com.halo.expressassistant

import android.content.Context
import com.halo.expressassistant.data.Store
import com.halo.expressassistant.data.isInTransit
import com.halo.skylark.sdk.HubAdapter
import com.halo.skylark.sdk.HubClient
import org.json.JSONObject

object ExpressHub : HubAdapter {
    override val events=setOf("delivery.updated")
    override val commands=setOf("sync.publish","memory.collect","context.refresh")
    override fun execute(context: Context,command: String,args: JSONObject): JSONObject {
        if(command in setOf("sync.publish","memory.collect")) {
            var submitted=0;var errors=0;var roles=0;var roleErrors=0
            Store.aiMemory(context).forEach {fact ->runCatching {HubClient.proposeExcerpt("memory:${fact.hashCode()}",fact,fact)}.onSuccess {submitted++}.onFailure {errors++}}
            runCatching {
                val items=Store.items(context)
                HubClient.publishData("delivery_current","delivery.snapshot.v1",JSONObject().put("scope","当前已保存快递列表快照，非购物总量，不含单号、姓名、地址、电话或商品")
                    .put("saved_items",items.size).put("tracked_items",items.count {it.tracked}).put("in_transit",items.count {isInTransit(it)}).put("observed_date",java.time.LocalDate.now().toString()))
            }.onFailure {errors++}
            val presets=listOf("victorian" to "晨报云雀","kawaii" to "可爱云雀","clean" to "原本的模样")
            if(command=="sync.publish")presets.forEach { (id,name) -> runCatching {HubClient.publishRole("preset:$id",JSONObject().put("spec","chara_card_v2").put("spec_version","2.0").put("data",JSONObject().put("name",name).put("description",when(id) {
                "victorian" -> "你是云雀，带一点老派晨报气质，清楚、利落、有礼，使用现代白话，信息准确。"
                "kawaii" -> "你是云雀酱，元气、软萌、贴心，偶尔用颜文字；认真问事时准确清楚。"
                else -> "你是云雀，用户的私人助理，用简洁中文回答，不添加多余人设。"
            })))}.onSuccess {roles++}.onFailure {roleErrors++} }
            return JSONObject().put("memory_candidates",submitted).put("memory_errors",errors).put("roles",roles).put("role_errors",roleErrors)
        } else require(command=="context.refresh")
        return JSONObject().put("collected",true)
    }
}
