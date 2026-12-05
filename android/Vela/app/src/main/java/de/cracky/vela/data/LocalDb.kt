package de.cracky.vela.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Lokaler Nachrichtenverlauf. Inhalt (Metadaten + entschlüsselter Text) liegt nur verschlüsselt in der Datenbank
 * (AES-256-GCM, Datenschlüssel durch den Android-Keystore geschützt). Im Klartext stehen nur ID, Chat und Zeit.
 */
class LocalDb(ctx: Context) : SQLiteOpenHelper(ctx, "vela_history.db", null, 1) {
    class Row(val id: String, val conv: String, val ts: Long, val exp: Long?, val blob: ByteArray)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE msgs (acct TEXT NOT NULL, id TEXT NOT NULL, conv TEXT NOT NULL, ts INTEGER NOT NULL, exp INTEGER, data BLOB NOT NULL, PRIMARY KEY (acct, id))")
        db.execSQL("CREATE INDEX ix_conv ON msgs (acct, conv, ts)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    fun upsert(acct: String, rows: List<Row>) {
        if (rows.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (r in rows) {
                val cv = ContentValues()
                cv.put("acct", acct); cv.put("id", r.id); cv.put("conv", r.conv); cv.put("ts", r.ts)
                if (r.exp != null) cv.put("exp", r.exp) else cv.putNull("exp")
                cv.put("data", r.blob)
                db.insertWithOnConflict("msgs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Eine Seite (neueste zuerst gelesen, aufsteigend zurückgegeben), optional nur Nachrichten vor [before]. */
    fun page(acct: String, conv: String, before: Long?, limit: Int): List<Row> {
        val sel = if (before != null) "acct=? AND conv=? AND ts<?" else "acct=? AND conv=?"
        val args = if (before != null) arrayOf(acct, conv, before.toString()) else arrayOf(acct, conv)
        val out = ArrayList<Row>()
        readableDatabase.query("msgs", arrayOf("id", "conv", "ts", "exp", "data"), sel, args, null, null, "ts DESC", limit.toString()).use { c ->
            while (c.moveToNext()) out.add(Row(c.getString(0), c.getString(1), c.getLong(2), if (c.isNull(3)) null else c.getLong(3), c.getBlob(4)))
        }
        out.reverse()
        return out
    }

    fun get(acct: String, id: String): Row? =
        readableDatabase.query("msgs", arrayOf("id", "conv", "ts", "exp", "data"), "acct=? AND id=?", arrayOf(acct, id), null, null, null, "1").use { c ->
            if (c.moveToFirst()) Row(c.getString(0), c.getString(1), c.getLong(2), if (c.isNull(3)) null else c.getLong(3), c.getBlob(4)) else null
        }

    fun delete(acct: String, id: String) { writableDatabase.delete("msgs", "acct=? AND id=?", arrayOf(acct, id)) }
    fun deleteConv(acct: String, conv: String) { writableDatabase.delete("msgs", "acct=? AND conv=?", arrayOf(acct, conv)) }
    fun deleteAll(acct: String) { writableDatabase.delete("msgs", "acct=?", arrayOf(acct)) }
    fun purgeExpired(acct: String, now: Long) { writableDatabase.delete("msgs", "acct=? AND exp IS NOT NULL AND exp<?", arrayOf(acct, now.toString())) }

    fun count(acct: String): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM msgs WHERE acct=?", arrayOf(acct)).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }
}
