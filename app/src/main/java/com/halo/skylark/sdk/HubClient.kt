package com.halo.skylark.sdk

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.content.pm.PackageManager
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Binder authenticates the caller; no API key, bearer token or personal data goes in broadcasts. */
object HubClient {
    const val PACKAGE = "com.halo.skylark"
    val URI: Uri get() = Uri.parse("content://com.halo.skylark.hub")
    private var app: Context? = null
    private var adapter: HubAdapter? = null
    private var memoryOutbox:MemoryOutbox?=null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drainMutex = kotlinx.coroutines.sync.Mutex()
    private val mode = kotlinx.coroutines.flow.MutableStateFlow(false)
    val aiMode: kotlinx.coroutines.flow.StateFlow<Boolean> get() = mode
    fun followsHub(): Boolean = app?.getSharedPreferences("skylark_link",0)?.getBoolean("follow_ai",false) == true
    fun setFollowAi(value: Boolean) { app?.getSharedPreferences("skylark_link",0)?.edit()?.putBoolean("follow_ai",value)?.commit(); mode.value=value }
    fun aiLabel(): String = if(followsHub()) "跟随云雀" else "使用本应用配置"

    fun init(context: Context, integration: HubAdapter) {
        app = context.applicationContext
        adapter = integration
        AiStats.init(context)
        memoryOutbox=MemoryOutbox(context.applicationContext)
        mode.value=followsHub()
        if (context is Application) context.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) { refresh() }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        refresh()
    }

    fun enabled(): Boolean = app?.getSharedPreferences("skylark_link", 0)?.getBoolean("enabled", false) == true
    fun disconnect() { app?.getSharedPreferences("skylark_link", 0)?.edit()?.putBoolean("enabled", false)?.apply() }
    fun connectIntent(context: Context): Intent = Intent(context, LinkActivity::class.java)
    fun requestedScopes(): Array<String>? = adapter?.manifest?.optJSONArray("requested_scopes")?.let { a ->
        Array(a.length()) { i -> a.getString(i) }
    }

    fun digest(context: Context, pkg: String): String {
        val pm = context.packageManager
        val bytes = if (android.os.Build.VERSION.SDK_INT >= 28)
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo!!.apkContentsSigners.single().toByteArray()
        else @Suppress("DEPRECATION") pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures!!.single().toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    fun call(method: String, payload: JSONObject = JSONObject()): JSONObject {
        val started = android.os.SystemClock.elapsedRealtime()
        val diagnostic = JSONObject().put("request_id", java.util.UUID.randomUUID().toString())
            .put("method", method.takeIf { it.matches(Regex("[a-z.]{1,40}")) } ?: "unknown")
        fun fail(code: String, message: String, retryable: Boolean = false,
                 submission: HubSubmission = HubSubmission.NOT_SUBMITTED, cause: Throwable? = null): Nothing {
            diagnostic.put("elapsed_ms", android.os.SystemClock.elapsedRealtime() - started).put("code", code)
            // Fixed fields only: never log a payload, upstream body, key, or exception message.
            android.util.Log.w("SkylarkIPC", diagnostic.toString())
            throw HubException(message, code, retryable, submission, diagnostic, cause)
        }
        diagnostic.put("phase", "preflight")
        val context = app ?: fail("NOT_INITIALIZED", "云雀连接尚未初始化")
        if (!enabled()) fail("NOT_CONNECTED", "请先连接云雀中枢")
        val info = try { context.packageManager.getPackageInfo(PACKAGE, 0) }
            catch (e: PackageManager.NameNotFoundException) { fail("HUB_NOT_INSTALLED", "请先安装云雀中枢", cause=e) }
        diagnostic.put("hub_version", info.versionName)
        val application = info.applicationInfo
        diagnostic.put("hub_stopped", application != null && application.flags and android.content.pm.ApplicationInfo.FLAG_STOPPED != 0)
        if(application!=null && application.flags and android.content.pm.ApplicationInfo.FLAG_STOPPED!=0) fail("HUB_UNAVAILABLE","云雀已停止，请打开云雀后再同步；本地 AI 可继续使用",true)
        if (application?.enabled == false) fail("HUB_DISABLED", "云雀已被停用，请在系统设置中启用")
        val pin = context.getSharedPreferences("skylark_link", 0).getString("hub_digest", "")
        val actual = try { digest(context, PACKAGE) } catch (e: Exception) {
            fail("HUB_IDENTITY_UNAVAILABLE", "暂时无法核实云雀签名，请稍后重试", true, cause=e)
        }
        if (pin.isNullOrBlank() || actual != pin) fail("HUB_SIGNATURE_CHANGED", "云雀签名已变化，请重新连接")
        val serialized = payload.toString()
        if (serialized.toByteArray().size >= 350_000) fail("REQUEST_TOO_LARGE", "请求过大，请缩小本次上下文")
        diagnostic.put("phase", "acquire_provider")
        val provider = try { context.contentResolver.acquireUnstableContentProviderClient(URI) }
            catch (e: SecurityException) { fail("IPC_DENIED", "系统阻止了云雀连接，请检查应用权限", cause=e) }
            catch (e: Exception) { fail("HUB_UNAVAILABLE", "暂时无法连接云雀，请打开云雀后重试", true, cause=e) }
            ?: fail("HUB_UNAVAILABLE", "暂时无法连接云雀，请打开云雀后重试", true)
        diagnostic.put("phase", "provider_call")
        val result = try {
            provider.call(method, null, Bundle().apply { putString("json", serialized); putString("request_id", diagnostic.getString("request_id")) })
        } catch (e: Exception) {
            // Once Binder is entered, execution is uncertain. Do not reconnect/replay the POST.
            fail("IPC_INTERRUPTED", "云雀连接中断，本次结果未知；请确认后再重试", true, HubSubmission.UNKNOWN, e)
        } finally { provider.close() }
        diagnostic.put("phase", "decode")
        val json = try { JSONObject(result?.getString("json") ?: error("missing response")) }
            catch (e: Exception) { fail("INVALID_RESPONSE", "云雀返回的数据无法解析，请检查中枢版本", false, HubSubmission.UNKNOWN, e) }
        if (!json.optBoolean("ok")) {
            val state = runCatching { HubSubmission.valueOf(json.optString("submission")) }.getOrDefault(HubSubmission.UNKNOWN)
            fail(json.optString("error_code", "HUB_ERROR"), json.optString("error", "云雀请求失败"), json.optBoolean("retryable"), state)
        }
        return json
    }

    /** Config-copy mode: direct HTTP with this app's own encrypted credentials; never IPC. */
    @JvmOverloads fun chatCompletion(body: JSONObject, contextMode: HubContextMode = HubContextMode.SHARED): JSONObject? {
        if (!followsHub()) return null
        val response = responses(ProtocolBridge.fromChat(body), contextMode) ?: return null
        return ProtocolBridge.toChat(response)
    }

    @JvmOverloads fun responses(body: JSONObject, contextMode: HubContextMode = HubContextMode.SHARED): JSONObject? {
        if (!followsHub()) return null
        val config=app?.let { LocalAiConfig(it).read() } ?: throw HubException("请先同步云雀供应商配置；也可切换为本应用配置", "CONFIG_NOT_SYNCED",submission=HubSubmission.NOT_SUBMITTED)
        val request=JSONObject(body.toString())
        if(contextMode==HubContextMode.SHARED && config.optString("shared_context").isNotBlank())
            request.put("instructions",config.getString("shared_context")+"\n"+request.optString("instructions"))
        return LocalAiTransport.respond(config,request)
    }

    /** Explicit, consented copy. Never called in the AI request path. */
    fun syncAiConfig() {
        val context=app ?: throw HubException("尚未初始化")
        val config=try {call("config.export")} catch(e:HubException) {
            if(e.code=="PERMISSION_DENIED") runCatching {LocalAiConfig(context).read()?.let {old -> old.remove("shared_context");LocalAiConfig(context).save(old)}}
            throw e
        }
        config.put("protocol",config.optString("protocol","responses"))
        LocalAiConfig(context).save(config)
    }
    fun hasAiCopy():Boolean=runCatching {app?.let {LocalAiConfig(it).read()}!=null}.getOrDefault(false)
    fun hasSharedContext():Boolean=followsHub() && runCatching {app?.let {LocalAiConfig(it).read()?.optString("shared_context")?.isNotBlank()}==true}.getOrDefault(false)

    fun sharedContext(query: String = ""): String = if (!enabled()) "" else
        call("context.read", JSONObject().put("query", query)).optString("context")

    fun event(type: String, id: String, data: JSONObject = JSONObject(), at: Long = System.currentTimeMillis()) {
        if (!canRefresh()) return
        scope.launch { runCatching { call("event.publish", JSONObject().put("type", type).put("id", id).put("data", data).put("at", at)) } }
    }
    fun propose(id: String, text: String, evidence: String, kind: String = "fact") =
        call("memory.propose", JSONObject().put("source_id", id).put("text", text).put("evidence", evidence).put("kind", kind).put("subject", "self"))
    fun proposeExcerpt(id:String,text:String,evidence:String,kind:String="fact") =
        propose(id,if(text.length>3000)text.take(2988)+"\n（来源内容节选）" else text,if(evidence.length>6000)evidence.take(5988)+"\n（来源内容节选）" else evidence,kind)
    fun proposeAsync(id: String,text: String,evidence: String,kind:String="fact") {
        if(!enabled())return
        val context=app ?:return
        scope.launch {runCatching {
            memoryOutbox?.add(id,text,evidence,kind)
            if(canRefresh()) flushMemories()
        }}
    }
    private val memoryMutex=kotlinx.coroutines.sync.Mutex()
    private suspend fun flushMemories() {
        if(!memoryMutex.tryLock())return
        try {val queue=memoryOutbox ?:return;for(p in queue.pending()){call("memory.propose",p);queue.sent(p)}} finally {memoryMutex.unlock()}
    }
    private fun canRefresh():Boolean = enabled() && runCatching {app!!.packageManager.getApplicationInfo(PACKAGE,0).flags and android.content.pm.ApplicationInfo.FLAG_STOPPED==0}.getOrDefault(false)
    fun publishData(id:String,schema:String,data:JSONObject)=call("data.publish",JSONObject().put("source_id",id).put("schema",schema).put("data",data))
    fun publishRole(id: String, card: JSONObject) = call("role.publish", JSONObject().put("source_id", id).put("card", card))

    fun flushStats() {
        if(!enabled())return
        AiStats.snapshots().forEach {call("stats.merge",it)}
    }
    fun refresh() {
        val context=app ?: return
        if(!enabled()) return
        // Respect an explicit force-stop. The local AI snapshot never needs to wake the hub.
        val canRefresh=canRefresh()
        if(canRefresh) scope.launch {if(followsHub()) runCatching {syncAiConfig()};runCatching {flushStats()};runCatching {flushMemories()};runCatching {drain()}}
    }
    suspend fun drain() {
        if (!drainMutex.tryLock()) return
        try {
            val integration = adapter ?: return
            runCatching {flushStats()};runCatching {flushMemories()}
            call("app.register", JSONObject().put("protocol_version",1).put("commands", JSONArray((integration.commands+"stats.flush").toList()))
                .put("events",JSONArray(integration.events.toList())).put("manifest",integration.manifest))
            val commands = call("command.next").getJSONArray("commands")
            for (i in 0 until commands.length()) {
                val cmd = commands.getJSONObject(i)
                val result = runCatching { if(cmd.getString("name")=="stats.flush") {flushStats();JSONObject().put("synced",true)} else if(cmd.getString("name")=="context.refresh" && followsHub()) {syncAiConfig();JSONObject().put("context_updated",true)} else integration.execute(app!!, cmd.getString("name"), cmd.getJSONObject("args")) }
                call("command.ack", JSONObject().put("id", cmd.getString("id"))
                    .put("success", result.isSuccess).put("result", result.getOrNull() ?: JSONObject().put("error", "应用未能执行，请在应用内检查")))
            }
        } finally { drainMutex.unlock() }
    }
}

interface HubAdapter {
    val commands: Set<String>
    val events: Set<String> get()=emptySet()
    /** Optional titles, descriptions and JSON schemas. Unknown optional fields are preserved. */
    val manifest: JSONObject get()=JSONObject().put("protocol_version",1)
        .put("commands",JSONArray(commands.map { JSONObject().put("id",it).put("title",it).put("input_schema",JSONObject().put("type","object")) }))
        .put("events",JSONArray(events.map { JSONObject().put("id",it).put("title",it) }))
    fun execute(context: Context, command: String, args: JSONObject): JSONObject
}

/** A spoofed wake can only ask this app to pull its own UID-authorized queue. */
class HubWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.halo.skylark.WAKE") return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch { try { runCatching { HubClient.drain() } } finally { pending.finish() } }
    }
}

/** May be launched from the hub or the host app's settings. Consent is always owned by the hub. */
class LinkActivity : Activity() {
    private var copyRequested=false
    override fun onSaveInstanceState(out:Bundle) {out.putBoolean("copy_requested",copyRequested);super.onSaveInstanceState(out)}
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        copyRequested=savedInstanceState?.getBoolean("copy_requested") ?: HubClient.followsHub()
        val choice=android.widget.RadioGroup(this)
        val localId = android.view.View.generateViewId()
        val followId = android.view.View.generateViewId()
        val layout=android.widget.LinearLayout(this).apply {
            orientation=android.widget.LinearLayout.VERTICAL;setPadding(36,12,36,0)
            addView(android.widget.TextView(this@LinkActivity).apply {text="同步会将供应商、模型和密钥加密保存到本应用，由本应用直连。云雀不运行也可使用；原有配置保留。修改中枢配置后可再次同步。"})
            addView(choice.apply {
                val local=android.widget.RadioButton(this@LinkActivity).apply {id=localId;text="使用本应用配置（独立运行）"};addView(local)
                val follow=android.widget.RadioButton(this@LinkActivity).apply {id=followId;text="跟随云雀（复制配置，本应用直连）"};addView(follow)
                check(if(HubClient.followsHub()) followId else localId)
                setOnCheckedChangeListener { _,id -> copyRequested=id==followId; if(id==localId) HubClient.setFollowAi(false) else if(HubClient.hasAiCopy()) HubClient.setFollowAi(true) }
            })
        }
        android.app.AlertDialog.Builder(this).setTitle("AI 接口 · ${HubClient.aiLabel()}").setView(layout)
            .setPositiveButton("连接／同步所选配置") { _, _ ->
                copyRequested=choice.checkedRadioButtonId==followId
                runCatching { startActivityForResult(Intent().setComponent(ComponentName(HubClient.PACKAGE, "com.halo.skylark.ConnectActivity"))
                    .apply { HubClient.requestedScopes()?.let { putExtra("requested_scopes", it) };putExtra("copy_ai_config",copyRequested) }, 41) }
                    .onFailure { android.widget.Toast.makeText(this, "请先安装云雀中枢", android.widget.Toast.LENGTH_LONG).show(); finish() }
            }.setNeutralButton("断开联动") { _, _ -> HubClient.disconnect(); finish() }
            .setNegativeButton("完成") { _, _ -> finish() }.setOnCancelListener { finish() }.show()
    }
    @Deprecated("Android activity result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 41 && resultCode == RESULT_OK) {
            getSharedPreferences("skylark_link", 0).edit().putBoolean("enabled", true)
                .putString("hub_digest", HubClient.digest(this, HubClient.PACKAGE)).commit()
            if(!copyRequested) {HubClient.setFollowAi(false);HubClient.refresh();finish();return}
            CoroutineScope(Dispatchers.IO).launch {
                val result=runCatching {HubClient.syncAiConfig();HubClient.setFollowAi(true)}
                withContext(Dispatchers.Main) {android.widget.Toast.makeText(this@LinkActivity,if(result.isSuccess) "已同步 · 跟随云雀，可独立运行" else "同步失败，保留原配置：${result.exceptionOrNull()?.message.orEmpty()}",android.widget.Toast.LENGTH_LONG).show();finish()}
                HubClient.refresh()
            }
            return
        }
        finish()
    }
}
