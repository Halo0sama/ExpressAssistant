package com.halo.skylark.sdk

import org.json.JSONArray
import org.json.JSONObject

/** One portable, text/tool protocol bridge shared by local clients and the hub. */
object AiWire {
    fun endpoint(base:String, protocol:String):String {
        val u=java.net.URI(base)
        require(u.scheme=="https" && u.host!=null && u.userInfo==null && u.query==null && u.fragment==null) { "AI 接口须为 HTTPS 基础地址" }
        val suffix=when(protocol){"responses"->"/responses";"chat"->"/chat/completions";"anthropic"->"/messages";else->error("不支持的 AI 协议")}
        val b=base.trimEnd('/')
        return if(b.endsWith(suffix)) b else b+suffix
    }
    fun request(original:JSONObject,protocol:String,model:String):JSONObject {
        val r=JSONObject(original.toString()).put("model",model).put("stream",false)
        for(f in listOf("previous_response_id","conversation","store","background","context_management","metadata","truncation")) r.remove(f)
        if(protocol=="responses") return r
        val messages=JSONArray()
        if(r.optString("instructions").isNotBlank()) messages.put(JSONObject().put("role","system").put("content",r.getString("instructions")))
        val input=r.optJSONArray("input") ?: JSONArray().put(JSONObject().put("role","user").put("content",r.optString("input")))
        for(i in 0 until input.length()) {
            val item=input.getJSONObject(i)
            when(item.optString("type")) {
                "function_call" -> {
                    val previous=messages.optJSONObject(messages.length()-1)
                    val m=if(previous?.optString("role")=="assistant") previous else JSONObject().put("role","assistant").put("content",JSONObject.NULL).also {messages.put(it)}
                    val calls=m.optJSONArray("tool_calls") ?: JSONArray().also {m.put("tool_calls",it)}
                    calls.put(JSONObject().put("id",item.getString("call_id")).put("type","function").put("function",JSONObject().put("name",item.getString("name")).put("arguments",item.getString("arguments"))))
                }
                "function_call_output" -> messages.put(JSONObject().put("role","tool").put("tool_call_id",item.getString("call_id")).put("content",item.get("output")))
                "reasoning" -> Unit
                else -> {
                    val content=item.opt("content")
                    val value=if(content is JSONArray) buildString {for(j in 0 until content.length()) {
                        val b=content.getJSONObject(j);require(b.optString("type") in setOf("input_text","output_text","text")) {"此协议适配仅支持文字和工具"};append(b.optString("text"))
                    }} else content?.toString().orEmpty()
                    messages.put(JSONObject().put("role",item.optString("role","user")).put("content",value))
                }
            }
        }
        val tools=r.optJSONArray("tools") ?: JSONArray()
        val chat=JSONObject().put("model",model).put("stream",false).put("messages",messages).put("max_tokens",r.optInt("max_output_tokens",4096))
        r.opt("temperature")?.let {chat.put("temperature",it)}
        if(tools.length()>0) chat.put("tools",JSONArray().apply {for(i in 0 until tools.length()) {
            val t=JSONObject(tools.getJSONObject(i).toString());require(t.optString("type")=="function");t.remove("type");put(JSONObject().put("type","function").put("function",t))
        }})
        r.opt("tool_choice")?.let {c ->chat.put("tool_choice",if(c is JSONObject) JSONObject().put("type","function").put("function",JSONObject().put("name",c.getString("name"))) else c)}
        r.optJSONObject("text")?.optJSONObject("format")?.let {f ->
            chat.put("response_format",if(f.optString("type")=="json_schema") JSONObject().put("type","json_schema").put("json_schema",JSONObject(f.toString()).apply {remove("type")}) else f)
        }
        if(protocol=="chat") return chat
        require(protocol=="anthropic")
        val native=JSONArray();val systems=mutableListOf<String>()
        fun block(role:String,b:JSONObject) {
            val last=native.optJSONObject(native.length()-1)
            if(last?.optString("role")==role) last.getJSONArray("content").put(b)
            else native.put(JSONObject().put("role",role).put("content",JSONArray().put(b)))
        }
        for(i in 0 until messages.length()) {
            val m=messages.getJSONObject(i);val role=m.getString("role")
            if(role in setOf("system","developer")) {systems.add(m.optString("content"));continue}
            if(role=="tool") {block("user",JSONObject().put("type","tool_result").put("tool_use_id",m.getString("tool_call_id")).put("content",m.get("content")));continue}
            if(!m.isNull("content") && m.optString("content").isNotBlank()) block(role,JSONObject().put("type","text").put("text",m.getString("content")))
            m.optJSONArray("tool_calls")?.let {cs ->for(j in 0 until cs.length()) {
                val c=cs.getJSONObject(j);val f=c.getJSONObject("function")
                block("assistant",JSONObject().put("type","tool_use").put("id",c.getString("id")).put("name",f.getString("name")).put("input",JSONObject(f.getString("arguments"))))
            }}
        }
        return JSONObject().put("model",model).put("max_tokens",r.optInt("max_output_tokens",4096)).put("messages",native).put("system",systems.joinToString("\n")).apply {
            if(tools.length()>0) put("tools",JSONArray().apply {for(i in 0 until tools.length()) {
                val t=tools.getJSONObject(i);put(JSONObject().put("name",t.getString("name")).put("description",t.optString("description")).put("input_schema",t.optJSONObject("parameters") ?: JSONObject().put("type","object")))
            }})
            r.opt("tool_choice")?.let {c -> put("tool_choice",if(c is JSONObject) JSONObject().put("type","tool").put("name",c.getString("name")) else JSONObject().put("type",when(c.toString()){ "required"->"any";"none"->"none";else->"auto"}))}
            r.optJSONObject("text")?.optJSONObject("format")?.let {f ->
                if(f.optString("type")=="json_schema") put("output_config",JSONObject().put("format",JSONObject().put("type","json_schema").put("schema",f.getJSONObject("schema"))))
                else if(f.optString("type")=="json_object") put("system",systems.joinToString("\n")+"\n只输出有效 JSON，不添加解释。")
            }
        }
    }
    fun response(raw:JSONObject,protocol:String):JSONObject {
        if(protocol=="responses") return raw
        val output=JSONArray();val usage=JSONObject();var completed=true
        fun message(text:String) {if(text.isNotEmpty()) output.put(JSONObject().put("type","message").put("role","assistant").put("content",JSONArray().put(JSONObject().put("type","output_text").put("text",text))))}
        if(protocol=="chat") {
            val choice=raw.getJSONArray("choices").getJSONObject(0);completed=choice.optString("finish_reason") in setOf("stop","tool_calls")
            val m=choice.getJSONObject("message");if(!m.isNull("content")) message(m.optString("content"))
            m.optJSONArray("tool_calls")?.let {a ->for(i in 0 until a.length()) {val c=a.getJSONObject(i);val f=c.getJSONObject("function");output.put(JSONObject().put("type","function_call").put("call_id",c.getString("id")).put("name",f.getString("name")).put("arguments",f.getString("arguments")))}}
            raw.optJSONObject("usage")?.let { u ->
                val cache = u.optJSONObject("prompt_tokens_details")
                val hit = when {
                    u.has("prompt_cache_hit_tokens") -> u.optLong("prompt_cache_hit_tokens")
                    cache?.has("cached_tokens") == true -> cache.optLong("cached_tokens")
                    else -> null
                }
                usage.put("input_tokens", u.optLong("prompt_tokens", (hit ?: 0) + u.optLong("prompt_cache_miss_tokens")))
                    .put("output_tokens", u.optLong("completion_tokens"))
                hit?.let { usage.put("input_tokens_details", JSONObject().put("cached_tokens", it)) }
            }
        } else {
            completed=raw.optString("stop_reason") in setOf("end_turn","tool_use","stop_sequence")
            val a=raw.getJSONArray("content");for(i in 0 until a.length()) {val b=a.getJSONObject(i);when(b.optString("type")) {
                "text"->message(b.getString("text"));"tool_use"->output.put(JSONObject().put("type","function_call").put("call_id",b.getString("id")).put("name",b.getString("name")).put("arguments",b.getJSONObject("input").toString()))
            }}
            raw.optJSONObject("usage")?.let {u -> usage.put("input_tokens",u.optInt("input_tokens")+u.optInt("cache_read_input_tokens")+u.optInt("cache_creation_input_tokens")).put("output_tokens",u.optInt("output_tokens")).put("input_tokens_details",JSONObject().put("cached_tokens",u.optInt("cache_read_input_tokens")))}
        }
        return JSONObject().put("id",raw.optString("id")).put("model",raw.optString("model")).put("status",if(completed)"completed" else "incomplete").put("output",output).put("usage",usage)
    }
}
