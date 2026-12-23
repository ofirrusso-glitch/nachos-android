package com.nuvio.tv.nachos

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** The titles' cards (as the server sent them) and ratings on this device, so a list that was open once opens at once. */
internal class NachosCardStore(context: Context) : SQLiteOpenHelper(context, "nachos_cards.db", null, 1) {
    class Kept(val json: String, val at: Long)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("create table cards (lang text not null, title text not null, card text not null, at integer not null, primary key (lang, title)) without rowid")
        db.execSQL("create index cards_at on cards (at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) {
        db.execSQL("drop table if exists cards")
        onCreate(db)
    }

    /** [lang]: a language, or "rating" for what has only the rating. */
    fun read(lang: String, titles: Collection<String>): Map<String, Kept> = runCatching {
        val out = HashMap<String, Kept>()
        titles.chunked(400).forEach { part ->
            readableDatabase.rawQuery("select title, card, at from cards where lang = ? and title in (${part.joinToString(",") { "?" }})", arrayOf(lang, *part.toTypedArray())).use {
                while (it.moveToNext()) out[it.getString(0)] = Kept(it.getString(1), it.getLong(2))
            }
        }
        out
    }.getOrDefault(emptyMap())

    fun write(lang: String, cards: Map<String, String>, at: Long) {
        if (cards.isEmpty()) return
        runCatching {
            val db = writableDatabase
            db.beginTransaction()
            try {
                cards.forEach { (title, json) ->
                    db.insertWithOnConflict("cards", null, ContentValues().apply { put("lang", lang); put("title", title); put("card", json); put("at", at) }, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    /** What nobody has asked for in a long time goes. */
    fun tidy(before: Long) { runCatching { writableDatabase.delete("cards", "at < ?", arrayOf(before.toString())) } }
}
