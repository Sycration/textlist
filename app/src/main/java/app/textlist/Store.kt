package app.textlist

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File

enum class State { RECEIVED, DOWNLOADING, DOWNLOAD_FAILED, SENDING, SENT, SEND_FAILED }

data class Attachment(val mime: String, val name: String, val file: File)

data class Message(
    val id: Long,
    /** Address keys of the other participants, joined with ";" for groups. */
    val thread: String,
    /** Null for outgoing messages. */
    val sender: String?,
    val body: String,
    val time: Long,
    val sub: Int,
    val state: State,
    val read: Boolean,
    val saved: Boolean,
    /** True once the conversation was closed after the message was read and saved. */
    val filed: Boolean,
    val attachments: List<Attachment>,
) {
    val unread get() = !read && state != State.DOWNLOADING
    val failed get() = state == State.SEND_FAILED || state == State.DOWNLOAD_FAILED
}

/** The only place where messages are stored. The system-wide SMS database is neither read nor written. */
class Store(context: Context) : SQLiteOpenHelper(context, "messages.db", null, 1) {
    private val root = File(context.filesDir, "attachments")
    private val _version = MutableStateFlow(0)

    /** Incremented after every change. */
    val version: StateFlow<Int> = _version

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        // deleted content is overwritten with zeros instead of left in free pages
        db.rawQuery("PRAGMA secure_delete=ON", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE message(id INTEGER PRIMARY KEY AUTOINCREMENT, thread TEXT NOT NULL, sender TEXT,
            body TEXT NOT NULL, time INTEGER NOT NULL, sub INTEGER NOT NULL, state INTEGER NOT NULL,
            read INTEGER NOT NULL DEFAULT 0, saved INTEGER NOT NULL DEFAULT 0, filed INTEGER NOT NULL DEFAULT 0,
            pending INTEGER NOT NULL DEFAULT 0, started INTEGER NOT NULL DEFAULT 0, location TEXT, txn TEXT)"""
        )
        db.execSQL(
            """CREATE TABLE attachment(id INTEGER PRIMARY KEY, message INTEGER NOT NULL REFERENCES message(id) ON DELETE CASCADE,
            mime TEXT NOT NULL, name TEXT NOT NULL, path TEXT NOT NULL)"""
        )
        db.execSQL("CREATE INDEX attachment_message ON attachment(message)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = Unit

    private fun changed() = _version.update { it + 1 }

    private fun <T> Cursor.all(row: Cursor.() -> T): List<T> = use { buildList { while (moveToNext()) add(row()) } }

    private fun <T> transaction(block: SQLiteDatabase.() -> T): T = writableDatabase.run {
        beginTransaction()
        try { block().also { setTransactionSuccessful() } } finally { endTransaction() }
    }

    fun messages(where: String = "1", vararg args: String): List<Message> {
        val files = readableDatabase.rawQuery("SELECT message, mime, name, path FROM attachment ORDER BY id", null)
            .all { getLong(0) to Attachment(getString(1), getString(2), File(root, getString(3))) }
            .groupBy({ it.first }, { it.second })
        return readableDatabase.rawQuery(
            "SELECT id, thread, sender, body, time, sub, state, read, saved, filed FROM message WHERE $where ORDER BY time, id", args
        ).all {
            Message(
                getLong(0), getString(1), getString(2), getString(3), getLong(4), getInt(5), State.entries[getInt(6)],
                getInt(7) == 1, getInt(8) == 1, getInt(9) == 1, files[getLong(0)].orEmpty(),
            )
        }
    }

    fun message(id: Long) = messages("id=?", "$id").firstOrNull()

    fun insert(
        thread: String, sender: String?, body: String, sub: Int, state: State,
        parts: List<Pdu.Part> = emptyList(), pending: Int = 0, location: String? = null, txn: String? = null,
    ): Long = transaction {
        val id = insertOrThrow("message", null, ContentValues().apply {
            put("thread", thread); put("sender", sender); put("body", body); put("time", System.currentTimeMillis())
            put("started", System.currentTimeMillis()); put("sub", sub); put("state", state.ordinal); put("read", if (sender == null) 1 else 0)
            put("pending", pending); put("location", location); put("txn", txn)
        })
        addParts(id, parts)
        id
    }.also { changed() }

    private fun SQLiteDatabase.addParts(id: Long, parts: List<Pdu.Part>) = parts.forEachIndexed { i, p ->
        val name = safeName(p.name, p.mime)
        // one directory per part, so that equal names cannot collide
        val path = "$id/$i/$name"
        File(root, path).apply { parentFile!!.mkdirs() }.writeBytes(p.data)
        insertOrThrow("attachment", null, ContentValues().apply {
            put("message", id); put("mime", p.mime); put("name", name); put("path", path)
        })
    }

    /** Replaces the placeholder of a multimedia message with its downloaded content. */
    fun downloaded(id: Long, thread: String, sender: String, body: String, parts: List<Pdu.Part>) {
        transaction {
            update("message", ContentValues().apply {
                put("thread", thread); put("sender", sender); put("body", body)
                put("state", State.RECEIVED.ordinal); putNull("location")
            }, "id=?", arrayOf("$id"))
            addParts(id, parts)
        }
        changed()
    }

    fun location(id: Long): Pair<String, String>? =
        readableDatabase.rawQuery("SELECT location, txn FROM message WHERE id=? AND location IS NOT NULL", arrayOf("$id"))
            .all { getString(0) to getString(1).orEmpty() }.firstOrNull()

    /** Carriers repeat notifications that were not acknowledged in time. */
    fun isKnownTransaction(txn: String) =
        readableDatabase.rawQuery("SELECT 1 FROM message WHERE txn=?", arrayOf(txn)).use { it.moveToFirst() }

    private fun exec(sql: String, vararg args: Any) {
        writableDatabase.execSQL(sql, args)
        changed()
    }

    fun setState(id: Long, state: State) = exec("UPDATE message SET state=?, started=? WHERE id=?", state.ordinal, System.currentTimeMillis(), id)

    /** Long texts are sent in several parts; the message counts as sent when all of them are. */
    fun partSent(id: Long) = exec(
        "UPDATE message SET pending=pending-1, state=CASE WHEN pending<=1 THEN ? ELSE state END WHERE id=? AND state=?",
        State.SENT.ordinal, id, State.SENDING.ordinal,
    )

    fun markRead(ids: Collection<Long>) {
        if (ids.isNotEmpty()) exec("UPDATE message SET read=1 WHERE id IN (${ids.joinToString()})")
    }

    fun setSaved(id: Long, saved: Boolean) = exec("UPDATE message SET saved=? WHERE id=?", if (saved) 1 else 0, id)

    fun delete(id: Long) {
        exec("DELETE FROM message WHERE id=?", id)
        removeOrphanedFiles()
    }

    /**
     * Deletes every message that was read and not saved, and files the saved ones.
     * Messages in [openThreads] are left alone, as are filed messages if [savedOpen].
     */
    fun purge(openThreads: Set<String>, savedOpen: Boolean) {
        val open = openThreads.joinToString { "?" }
        val args = openThreads.toTypedArray<Any>()
        val done = "read=1 AND state IN (${State.RECEIVED.ordinal}, ${State.SENT.ordinal}) AND thread NOT IN ($open)"
        transaction {
            execSQL("DELETE FROM message WHERE $done AND saved=0" + if (savedOpen) " AND filed=0" else "", args)
            execSQL("UPDATE message SET filed=1 WHERE $done AND saved=1", args)
        }
        removeOrphanedFiles()
        changed()
    }

    private fun removeOrphanedFiles() = transaction {
        val ids = rawQuery("SELECT id FROM message", null).all { getString(0) }.toSet()
        root.listFiles()?.forEach { if (it.name !in ids) it.deleteRecursively() }
    }

    /** Transfers interrupted by e.g. a reboot never report a result. */
    fun failStaleTransfers() {
        val limit = System.currentTimeMillis() - 15 * 60_000
        exec("UPDATE message SET state=? WHERE state=? AND started<?", State.SEND_FAILED.ordinal, State.SENDING.ordinal, limit)
        exec("UPDATE message SET state=? WHERE state=? AND started<?", State.DOWNLOAD_FAILED.ordinal, State.DOWNLOADING.ordinal, limit)
    }

    companion object {
        /** File names are chosen by the sender and therefore untrusted. */
        fun safeName(name: String?, mime: String): String {
            val clean = name.orEmpty().substringAfterLast("/").substringAfterLast("\\")
                .replace(Regex("[\\p{Cntrl}:*?\"<>|]"), "_").trim().trimStart('.').takeLast(80)
            val base = clean.ifEmpty { "file" }
            if (base.substringAfterLast(".", "").length in 2..5) return base
            val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            return if (ext == null) base else "$base.$ext"
        }
    }
}
