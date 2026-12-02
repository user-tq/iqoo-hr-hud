package com.hrfloat.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

data class HrSample(val ts: Long, val bpm: Int)

private class HrDb(context: Context) : SQLiteOpenHelper(context.applicationContext, "hr_hud.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE samples (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, bpm INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX idx_samples_ts ON samples(ts)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun insert(ts: Long, bpm: Int) {
        val values = ContentValues().apply {
            put("ts", ts)
            put("bpm", bpm)
        }
        writableDatabase.insert("samples", null, values)
    }

    fun query(from: Long, to: Long): List<HrSample> {
        val result = ArrayList<HrSample>()
        readableDatabase.rawQuery(
            "SELECT ts, bpm FROM samples WHERE ts >= ? AND ts <= ? ORDER BY ts ASC",
            arrayOf(from.toString(), to.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(HrSample(cursor.getLong(0), cursor.getInt(1)))
            }
        }
        return result
    }

    fun prune(before: Long) {
        writableDatabase.delete("samples", "ts < ?", arrayOf(before.toString()))
    }
}

object HrRepository {

    private const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000

    private var db: HrDb? = null
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun init(context: Context) {
        if (db != null) return
        val created = HrDb(context)
        db = created
        io.execute {
            runCatching { created.prune(System.currentTimeMillis() - RETENTION_MS) }
        }
    }

    fun insert(ts: Long, bpm: Int) {
        io.execute { runCatching { db?.insert(ts, bpm) } }
    }

    fun query(from: Long, onResult: (List<HrSample>) -> Unit) {
        io.execute {
            val result = runCatching { db?.query(from, Long.MAX_VALUE) ?: emptyList() }
                .getOrDefault(emptyList())
            main.post { onResult(result) }
        }
    }
}
