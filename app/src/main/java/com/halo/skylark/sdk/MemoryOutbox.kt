package com.halo.skylark.sdk

import android.content.Context
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** A bounded, process-safe retry journal; original note/profile databases remain authoritative. */
internal class MemoryOutbox(context:Context):SQLiteOpenHelper(context,"skylark-memory-pending.db",null,1) {
    override fun onCreate(db:SQLiteDatabase){db.execSQL("CREATE TABLE pending(id TEXT PRIMARY KEY,data TEXT NOT NULL,at INTEGER NOT NULL)")}
    override fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int){}
    fun add(id:String,text:String,evidence:String,kind:String) {
        if(text.isBlank())return
        val key=id.take(200);val now=System.currentTimeMillis()
        fun bound(s:String,max:Int)=if(s.length>max)s.take(max-12)+"\n（来源内容节选）" else s
        val p=JSONObject().put("source_id",key).put("text",bound(text,3000)).put("evidence",bound(evidence,6000)).put("kind",kind).put("subject","self")
        val db=writableDatabase;db.beginTransaction()
        try {db.execSQL("INSERT OR REPLACE INTO pending VALUES(?,?,?)",arrayOf<Any>(key,p.toString(),now))
            db.execSQL("DELETE FROM pending WHERE id NOT IN (SELECT id FROM pending ORDER BY at DESC,id LIMIT 64)")
            db.setTransactionSuccessful()
        } finally {db.endTransaction()}
    }
    fun pending():List<JSONObject> = readableDatabase.rawQuery("SELECT data FROM pending ORDER BY at,id",null).use {c ->buildList {while(c.moveToNext())add(JSONObject(c.getString(0)))}}
    fun sent(p:JSONObject){writableDatabase.execSQL("DELETE FROM pending WHERE id=? AND data=?",arrayOf(p.getString("source_id"),p.toString()))}
}
