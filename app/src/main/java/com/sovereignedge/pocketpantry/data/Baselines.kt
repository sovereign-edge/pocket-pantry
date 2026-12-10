package com.sovereignedge.pocketpantry.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase

/**
 * A row's state is rebuilt from its ops, but not every row's history is in the log: data from before the log
 * existed, rows written by an older version of the app, and everything kept after leaving a household. A baseline
 * is a local snapshot of such a row, taken once, that later ops are folded onto. `mark` is the op log position it
 * was taken at: ops up to there are already part of it.
 */
internal object Baselines {
    const val CREATE = "CREATE TABLE baselines(table_name TEXT NOT NULL, row_uuid TEXT NOT NULL, state TEXT NOT NULL, mark INTEGER NOT NULL, PRIMARY KEY(table_name, row_uuid))"

    /** The row as it is stored now, in op terms, or null when it isn't there. */
    fun snapshot(d: SQLiteDatabase, table: SyncTable, uuid: String): RowState? {
        val fields = table.columns.entries.toList()
        val refs = table.refs.entries.toList()
        val select = (fields.map { it.value } + refs.map { (_, ref) -> "(SELECT uuid FROM ${ref.second} WHERE rowid = ${table.name}.${ref.first})" }).joinToString()
        val state = d.rawQuery("SELECT $select FROM ${table.name} WHERE uuid=?", arrayOf(uuid)).use { c ->
            if (!c.moveToFirst()) return null
            RowState().apply {
                existed = true
                fields.forEachIndexed { i, (field, _) ->
                    values[field] = when (c.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> null
                        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                        else -> c.getString(i)
                    }
                }
                refs.forEachIndexed { j, (field, _) ->
                    val parent = if (c.isNull(fields.size + j)) null else c.getString(fields.size + j)
                    if (parent != null && !parent.startsWith("placeholder:")) values[field] = parent
                }
            }
        }
        d.rawQuery("SELECT field, hlc FROM clocks WHERE table_name=? AND row_uuid=?", arrayOf(table.name, uuid)).use { c ->
            while (c.moveToNext()) state.clocks[c.getString(0)] = c.getString(1)
        }
        return state
    }

    fun save(d: SQLiteDatabase, table: String, uuid: String, state: RowState) {
        val mark = d.rawQuery("SELECT COALESCE(MAX(local_seq), 0) FROM ops", null).use { c -> c.moveToFirst(); c.getLong(0) }
        val values = ContentValues().apply {
            put("table_name", table)
            put("row_uuid", uuid)
            put("state", state.toJson().toString())
            put("mark", mark)
        }
        d.insertWithOnConflict("baselines", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * Upgrade from the version that applied ops one at a time: whatever each row holds now becomes its baseline, so
     * switching to rebuilding rows from the log changes nothing that is already on the phone. Rows no op has touched
     * get theirs when the first op does.
     */
    fun snapshotAll(d: SQLiteDatabase) {
        for (table in SyncTable.ALL) {
            val rows = d.rawQuery("SELECT uuid FROM ${table.name} WHERE uuid IN (SELECT row_uuid FROM ops WHERE table_name=?)", arrayOf(table.name)).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            for (uuid in rows) snapshot(d, table, uuid)?.let { save(d, table.name, uuid, it) }
        }
        val tombs = d.rawQuery("SELECT table_name, row_uuid, hlc FROM tombstones", null).use { c ->
            buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getString(2))) }
        }
        for ((table, uuid, hlc) in tombs) {
            val present = SyncTable.byName[table] != null && d.rawQuery("SELECT 1 FROM $table WHERE uuid=?", arrayOf(uuid)).use { it.moveToFirst() }
            if (present) {
                d.delete("tombstones", "table_name=? AND row_uuid=?", arrayOf(table, uuid))
            } else {
                // Deleted under the old rules: it stays deleted unless something newer than the delete arrives.
                save(d, table, uuid, RowState().apply { tomb = hlc })
            }
        }
    }
}
