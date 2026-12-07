package com.halo.skylark.sdk

import android.content.Context
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteDatabase
import okhttp3.*
import okio.*
import org.json.JSONObject
import java.util.UUID

/** Durable app totals only: no prompts, answers, URLs, keys, or per-request history. */
object AiStats {
    data class Actor(val source:String)
    private var db:Store?=null
    private var appContext:Context?=null
    @Synchronized fun init(context:Context) {appContext=context.applicationContext;if(db==null)runCatching {val next=Store(context.applicationContext);try {next.ensure(context.packageName);db=next} catch(e:Exception){next.close();throw e}}}
    fun interceptor():Interceptor=Interceptor {chain -> val context=appContext;if(context==null) chain.proceed(chain.request()) else interceptor(context).intercept(chain)}
    fun interceptor(context:Context):Interceptor {init(context);return Interceptor {chain ->
        val request=chain.request();val path=request.url.encodedPath
        if(!listOf("/responses","/chat/completions","/messages").any {path.endsWith(it)}) return@Interceptor chain.proceed(request)
        val actor=request.tag(Actor::class.java)?.source ?: context.packageName
        val start=android.os.SystemClock.elapsedRealtime()
        var response:Response?=null
        try {
            response=chain.proceed(request)
            val body=response.body
            if(body==null) {record(actor,JSONObject(),false,android.os.SystemClock.elapsedRealtime()-start);return@Interceptor response}
            val probe=Probe(response.isSuccessful,body.contentType()?.toString()?.contains("event-stream")==true,start) {usage,ok,ms,ttft,decode ->record(actor,usage,ok,ms,ttft,decode)}
            val source=object:ForwardingSource(body.source()) {
                override fun read(sink:Buffer,byteCount:Long):Long=try {
                    val n=super.read(sink,byteCount)
                    if(n>0) {val copy=Buffer();sink.copyTo(copy,sink.size-n,n);probe.feed(copy.readUtf8())} else if(n==-1L) probe.finish(true)
                    n
                } catch(e:java.io.IOException) {probe.finish(false);throw e}
                override fun close() {try {super.close()} finally {probe.finish(probe.terminal)}}
            }.buffer()
            response.newBuilder().body(object:ResponseBody(){override fun contentType()=body.contentType();override fun contentLength()=body.contentLength();override fun source()=source}).build()
        } catch(e:java.io.IOException) {if(response==null) record(actor,JSONObject(),false,android.os.SystemClock.elapsedRealtime()-start);throw e}
    }}
    private fun record(source:String,usage:JSONObject,ok:Boolean,ms:Long,ttft:Long=-1,decode:Long=-1) {runCatching {db?.add(source,usage,ok,ms,ttft,decode)}}
    fun snapshots():List<JSONObject> = runCatching {db?.snapshots().orEmpty()}.getOrDefault(emptyList())
    class Probe(private val httpOk:Boolean,private val stream:Boolean,private val started:Long,private val clock:()->Long={android.os.SystemClock.elapsedRealtime()},private val emit:(JSONObject,Boolean,Long,Long,Long)->Unit) {
        private val text=StringBuilder();private val event=StringBuilder();private var usage=JSONObject();private var done=false;private var failed=false;private var first=-1L;private val tools=mutableSetOf<String>()
        var terminal=false;private set
        fun feed(chunk:String) {
            if(done)return
            if(text.length+chunk.length>1_200_000) {failed=true;return}
            text.append(chunk)
            if(stream) while(true) {
                val i=text.indexOf("\n");if(i<0)break
                val line=text.substring(0,i).trim();text.delete(0,i+1)
                line(line)

            }
        }
        private fun line(value:String) {
            if(value.isEmpty())dispatch()
            else if(value.startsWith("data:")) {
                if(event.length+value.length>1_200_000){failed=true;event.setLength(0);return}
                if(event.isNotEmpty())event.append('\n')
                event.append(value.removePrefix("data:").trimStart())
            }
        }
        private fun dispatch() {
            if(event.isEmpty())return
            val value=event.toString();event.setLength(0)
            if(value=="[DONE]")terminal=true else runCatching {observe(JSONObject(value))}
        }
        private fun observe(j:JSONObject) {
            val type=j.optString("type")
            if(j.has("error") && !j.isNull("error"))failed=true
            val response=j.optJSONObject("response") ?: j.optJSONObject("message") ?: j
            (response.optJSONObject("usage") ?: j.optJSONObject("usage"))?.let {u -> u.keys().forEach {k -> if(type!="message_start" || k!="output_tokens")usage.put(k,u.get(k))}}
            fun tool(item:JSONObject?,key:String) {if(item!=null && item.optString("type") in setOf("function_call","tool_use") && tools.size<256)tools.add(key)}
            response.optJSONArray("output")?.let {a ->for(i in 0 until a.length()){val item=a.getJSONObject(i);tool(item,"responses:"+item.optString("call_id",item.optString("id",i.toString())))}}
            response.optJSONArray("content")?.let {a ->for(i in 0 until a.length())tool(a.optJSONObject(i),"anthropic:$i")}
            j.optJSONObject("item")?.let {tool(it,"responses:"+it.optString("call_id",it.optString("id")))}
            tool(j.optJSONObject("content_block"),"anthropic:"+j.optInt("index"))
            if(type in setOf("response.completed","message_stop")) terminal=true
            if(type in setOf("response.incomplete","response.failed","error")) {terminal=true;failed=true}
            if(response.optString("status") in setOf("incomplete","failed")) failed=true
            if(response.optString("stop_reason") in setOf("max_tokens","refusal")) failed=true
            j.optJSONArray("choices")?.let {a ->for(i in 0 until a.length()) {
                val c=a.getJSONObject(i);val end=c.optString("finish_reason")
                if(end.isNotBlank() && end!="null") {terminal=true;if(end in setOf("length","content_filter"))failed=true}
                val d=c.optJSONObject("delta")
                (d?.optJSONArray("tool_calls") ?: c.optJSONObject("message")?.optJSONArray("tool_calls"))?.let {calls ->for(index in 0 until calls.length())if(tools.size<256)tools.add("chat:${c.optInt("index",i)}:${calls.getJSONObject(index).optInt("index",index)}")}
                if(d!=null && (d.optString("content").isNotEmpty() || d.optString("reasoning_content").isNotEmpty() || d.has("tool_calls"))) first()
            }}
            if(type in setOf("response.output_text.delta","response.reasoning_text.delta","response.reasoning_summary_text.delta","response.function_call_arguments.delta","content_block_delta")) first()
        }
        private fun first(){if(first<0)first=clock()}
        fun finish(complete:Boolean) {
            if(done)return;done=true
            if(stream){if(text.isNotEmpty())line(text.toString().trim());dispatch()}
            if(!stream) runCatching {observe(JSONObject(text.toString()))}.onFailure {failed=true}
            val now=clock()
            usage.put("skylark_tools",tools.size)
            emit(normalize(usage),httpOk && !failed && (if(stream)terminal else complete), (now-started).coerceAtLeast(0),if(first>=0)first-started else -1,if(first>=0)now-first else -1)
            text.setLength(0);event.setLength(0)
        }
    }
    fun normalize(u:JSONObject):JSONObject {
        val n=JSONObject()
        fun copy(name:String,value:Long) {n.put(name,value.coerceAtLeast(0))}
        if(u.has("prompt_tokens")) copy("input",u.optLong("prompt_tokens"))
        else if(u.has("input_tokens")) copy("input",u.optLong("input_tokens")+u.optLong("cache_read_input_tokens")+u.optLong("cache_creation_input_tokens"))
        if(u.has("completion_tokens")||u.has("output_tokens")) copy("output",if(u.has("completion_tokens"))u.optLong("completion_tokens") else u.optLong("output_tokens"))
        val details=u.optJSONObject("input_tokens_details") ?: u.optJSONObject("prompt_tokens_details")
        when {u.has("prompt_cache_hit_tokens")->copy("cache_read",u.optLong("prompt_cache_hit_tokens"));details?.has("cached_tokens")==true ->copy("cache_read",details.optLong("cached_tokens"));u.has("cache_read_input_tokens")->copy("cache_read",u.optLong("cache_read_input_tokens"))}
        if(u.has("cache_creation_input_tokens"))copy("cache_write",u.optLong("cache_creation_input_tokens"))
        val out=u.optJSONObject("output_tokens_details") ?: u.optJSONObject("completion_tokens_details")
        if(out?.has("reasoning_tokens")==true)copy("reasoning",out.optLong("reasoning_tokens"))
        n.put("tool_calls",u.optLong("skylark_tools"))
        return n
    }
    private class Store(context:Context):SQLiteOpenHelper(context,"skylark-metrics.db",null,1) {
        override fun onCreate(db:SQLiteDatabase){db.execSQL("CREATE TABLE totals(source TEXT PRIMARY KEY, data TEXT NOT NULL)");db.execSQL("CREATE TABLE metadata(key TEXT PRIMARY KEY,value TEXT NOT NULL)")}
        override fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int){}
        private val instance=writableDatabase.let {db ->
            db.beginTransaction()
            try {db.execSQL("INSERT OR IGNORE INTO metadata VALUES('instance',?)",arrayOf(UUID.randomUUID().toString()))
                val value=db.rawQuery("SELECT value FROM metadata WHERE key='instance'",null).use {it.moveToFirst();it.getString(0)}
                db.setTransactionSuccessful();value
            } finally {db.endTransaction()}
        }

        @Synchronized fun ensure(source:String) {
            val now=System.currentTimeMillis()
            val data=JSONObject().put("source",source).put("instance",instance).put("started_at",now).put("updated_at",now).put("requests",0)
            writableDatabase.execSQL("INSERT OR IGNORE INTO totals VALUES(?,?)",arrayOf(source,data.toString()))
        }
        @Synchronized fun add(source:String,u:JSONObject,ok:Boolean,ms:Long,ttft:Long,decode:Long) {
            val db=writableDatabase;db.beginTransaction()
            try {
            val d=db.rawQuery("SELECT data FROM totals WHERE source=?",arrayOf(source)).use {if(it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject().put("started_at",System.currentTimeMillis())}
            fun inc(k:String,n:Long=1){d.put(k,d.optLong(k)+n.coerceAtLeast(0))}
            inc("tool_calls",u.optLong("tool_calls"))
            inc("requests");inc(if(ok)"success" else "failed");inc("duration_ms",ms);inc("duration_samples")
            for(k in listOf("input","output","cache_read","cache_write","reasoning")) if(u.has(k)){inc(k,u.optLong(k));inc(k+"_samples")}
            if(u.has("cache_read")&&u.has("input"))inc("cache_input",u.optLong("input"))
            if(ttft>=0){inc("ttft_ms",ttft);inc("ttft_samples")}
            if(decode>0&&u.has("output")){inc("decode_ms",decode);inc("decode_output",u.optLong("output"))}
            d.put("updated_at",System.currentTimeMillis()).put("instance",instance).put("source",source)
            db.execSQL("INSERT OR REPLACE INTO totals VALUES(?,?)",arrayOf(source,d.toString()));db.setTransactionSuccessful()
            } finally {db.endTransaction()}
        }
        @Synchronized fun snapshots():List<JSONObject> = readableDatabase.rawQuery("SELECT data FROM totals",null).use {c -> buildList {while(c.moveToNext())add(JSONObject(c.getString(0)))} }
    }
}
