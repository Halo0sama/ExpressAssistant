package com.halo.skylark.sdk

import org.json.JSONArray
import org.json.JSONObject

/** Lossless tool IDs and call/output ordering across Chat Completions and Responses. */
object ProtocolBridge {
    fun fromChat(body: JSONObject): JSONObject {
        val input = JSONArray()
        val messages = body.getJSONArray("messages")
        for (i in 0 until messages.length()) {
            val msg = messages.getJSONObject(i)
            val role = msg.getString("role")
            if (role == "tool") {
                input.put(JSONObject().put("type", "function_call_output").put("call_id", msg.getString("tool_call_id")).put("output", msg.optString("content")))
                continue
            }
            if (msg.has("content") && !msg.isNull("content") && msg.optString("content").isNotEmpty())
                input.put(JSONObject().put("role", role).put("content", msg.get("content")))
            msg.optJSONArray("tool_calls")?.let { calls -> for (j in 0 until calls.length()) {
                val call = calls.getJSONObject(j); val fn = call.getJSONObject("function")
                input.put(JSONObject().put("type", "function_call").put("call_id", call.getString("id"))
                    .put("name", fn.getString("name")).put("arguments", fn.getString("arguments")))
            } }
        }
        return JSONObject().put("input", input).put("max_output_tokens", body.optInt("max_tokens", 4096)).apply {
            body.opt("temperature")?.let { put("temperature", it) }
            body.optJSONArray("tools")?.let { tools -> put("tools", JSONArray().apply {
                for (i in 0 until tools.length()) {
                    val tool = tools.getJSONObject(i)
                    put(JSONObject(tool.getJSONObject("function").toString()).put("type", "function"))
                }
            }) }
            body.opt("tool_choice")?.let { choice ->
                put("tool_choice", if(choice is JSONObject && choice.optString("type")=="function")
                    JSONObject().put("type","function").put("name",choice.getJSONObject("function").getString("name")) else choice)
            }
            body.optJSONObject("response_format")?.let { format ->
                val translated=if(format.optString("type")=="json_schema") JSONObject(format.getJSONObject("json_schema").toString()).put("type","json_schema") else JSONObject(format.toString())
                put("text",JSONObject().put("format",translated))
            }
        }
    }
    fun toChat(response: JSONObject): JSONObject {
        val calls = JSONArray(); val text = StringBuilder()
        val output = response.getJSONArray("output")
        for (i in 0 until output.length()) {
            val item = output.getJSONObject(i)
            if (item.optString("type") == "function_call") calls.put(JSONObject().put("id", item.getString("call_id")).put("type", "function")
                .put("function", JSONObject().put("name", item.getString("name")).put("arguments", item.getString("arguments"))))
            if (item.optString("type") == "message") item.optJSONArray("content")?.let { blocks ->
                for (j in 0 until blocks.length()) if (blocks.getJSONObject(j).optString("type") == "output_text") text.append(blocks.getJSONObject(j).optString("text"))
            }
        }
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject()
            .put("role", "assistant").put("content", text.toString()).apply { if (calls.length() > 0) put("tool_calls", calls) })))
            .put("model", response.optString("model"))
            .put("usage", response.optJSONObject("usage") ?: JSONObject())
    }
}
