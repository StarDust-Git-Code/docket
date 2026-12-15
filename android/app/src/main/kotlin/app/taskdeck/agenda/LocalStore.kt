package app.taskdeck.agenda

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class PendingMutation(val key: String, val operations: JSONArray)
data class AgendaState(
    val tasks: List<AgendaTask>,
    val pending: Int,
    val lastSynced: Long,
    val status: String,
)

class LocalStore private constructor(context: Context) :
    SQLiteOpenHelper(context, "agenda.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE snapshot (id TEXT PRIMARY KEY, task TEXT NOT NULL)")
        db.execSQL("CREATE TABLE outbox (sequence INTEGER PRIMARY KEY AUTOINCREMENT, key TEXT NOT NULL UNIQUE, operations TEXT NOT NULL)")
        db.execSQL("CREATE TABLE metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized
    fun state(): AgendaState {
        val db = readableDatabase
        val pending = queue(db)
        return AgendaState(
            overlay(db, pending).values.toList(),
            pending.sumOf { it.operations.length() },
            metadata(db, "lastSynced").toLongOrNull() ?: 0,
            metadata(db, "status"),
        )
    }

    @Synchronized
    fun enqueue(operations: JSONArray): Boolean {
        val db = writableDatabase
        if (metadata(db, "status") == "conflict") return false
        val current = overlay(db, queue(db))
        if (operations.length() !in 1..20 || !apply(current, operations)) return false
        db.insertOrThrow("outbox", null, ContentValues().apply {
            put("key", UUID.randomUUID().toString())
            put("operations", operations.toString())
        })
        return true
    }

    @Synchronized
    fun toggle(id: String, done: Boolean): Boolean {
        val current = state().tasks.firstOrNull { it.id == id } ?: return false
        if (current.done == done) return false
        return enqueue(JSONArray().put(updateTask(current, JSONObject().put("done", done))))
    }

    @Synchronized
    fun queued(): List<PendingMutation> = queue(readableDatabase)

    @Synchronized
    fun next(): PendingMutation? = queue(readableDatabase).firstOrNull()

    @Synchronized
    fun acknowledge(key: String, tasks: JSONArray) = transaction { db ->
        // A lost response can be replayed after a previous pull observed a newer revision.
        for (item in tasks.objects()) {
            val id = item.getString("id")
            val revision = db.query("snapshot", arrayOf("task"), "id = ?", arrayOf(id), null, null, null).use {
                if (it.moveToFirst()) JSONObject(it.getString(0)).getInt("revision") else 0
            }
            if (revision <= item.getInt("revision")) save(db, item)
        }
        db.delete("outbox", "key = ?", arrayOf(key))
    }

    @Synchronized
    fun replace(tasks: JSONArray, status: String) = transaction { db ->
        db.delete("snapshot", null, null)
        tasks.objects().forEach { save(db, it) }
        setMetadata(db, "status", status)
        setMetadata(db, "lastSynced", System.currentTimeMillis().toString())
    }

    @Synchronized
    fun status(value: String) = setMetadata(writableDatabase, "status", value)

    @Synchronized
    fun clearRejected(): Boolean {
        var discarded = false
        transaction { db ->
            if (metadata(db, "status") == "conflict") {
                db.delete("outbox", null, null)
                setMetadata(db, "status", "")
                discarded = true
            }
        }
        return discarded
    }

    private fun save(db: SQLiteDatabase, item: JSONObject) {
        db.insertWithOnConflict("snapshot", null, ContentValues().apply {
            put("id", item.getString("id"))
            put("task", item.toString())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun queue(db: SQLiteDatabase): List<PendingMutation> =
        db.rawQuery("SELECT key, operations FROM outbox ORDER BY sequence", null).use {
            buildList {
                while (it.moveToNext()) add(PendingMutation(it.getString(0), JSONArray(it.getString(1))))
            }
        }

    private fun overlay(db: SQLiteDatabase, pending: List<PendingMutation>): LinkedHashMap<String, AgendaTask> {
        val values = linkedMapOf<String, AgendaTask>()
        db.rawQuery("SELECT task FROM snapshot", null).use {
            while (it.moveToNext()) {
                val task = AgendaTask.read(JSONObject(it.getString(0)))
                values[task.id] = task
            }
        }
        // Show confirmed data after a rejected batch. The pending queue is kept for explicit recovery.
        if (metadata(db, "status") != "conflict") {
            for (entry in pending) {
                val candidate = LinkedHashMap(values)
                if (!apply(candidate, entry.operations)) break
                values.putAll(candidate)
            }
        }
        return values
    }

    private fun apply(target: MutableMap<String, AgendaTask>, operations: JSONArray): Boolean {
        for (operation in operations.objects()) {
            val id = operation.getString("id")
            val task = target[id]
            target[id] = when (operation.getString("kind")) {
                "add" -> {
                    if (task != null) return false
                    AgendaTask(id, operation.getJSONObject("task"), 1, operation.optString("source", "manual"))
                }
                "update" -> {
                    if (task == null || task.revision != operation.getInt("revision")) return false
                    task.copy(fields = merge(task.fields, operation.getJSONObject("patch")), revision = task.revision + 1)
                }
                else -> return false
            }
        }
        return true
    }

    private fun metadata(db: SQLiteDatabase, key: String): String =
        db.query("metadata", arrayOf("value"), "key = ?", arrayOf(key), null, null, null).use {
            if (it.moveToFirst()) it.getString(0) else ""
        }

    private fun setMetadata(db: SQLiteDatabase, key: String, value: String) {
        db.insertWithOnConflict("metadata", null, ContentValues().apply {
            put("key", key)
            put("value", value)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun transaction(action: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            action(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        @Volatile private var instance: LocalStore? = null
        fun get(context: Context): LocalStore = instance ?: synchronized(this) {
            instance ?: LocalStore(context.applicationContext).also { instance = it }
        }
    }
}
