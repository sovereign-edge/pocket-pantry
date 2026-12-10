package com.sovereignedge.pocketpantry.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * All reads and writes. Reads are Flows that re-query whenever a table they depend on changes. Writes to synced
 * tables go through [commit] as ops, which are applied locally exactly as a remote op would be and kept in the op
 * log for other household devices. Only the live cart and the recipe chat are written directly.
 */
class Repo(context: Context, val deviceId: String, dbName: String = "pantry.db", photosDirName: String = "recipe-photos") {
    private val helper = PantryDb(context, dbName)
    /** Recipe photos live here as `<recipe uuid>.jpg`; they replicate inside ops as base64. */
    val photosDir: java.io.File = java.io.File(context.filesDir, photosDirName).apply { mkdirs() }
    /** Outlives the op log: the highest seq this device ever used, so leaving a household never reuses one. */
    private val syncPrefs = context.getSharedPreferences("sync-$dbName", Context.MODE_PRIVATE)
    private val db: SQLiteDatabase get() = helper.writableDatabase
    private val changes = MutableSharedFlow<String>(extraBufferCapacity = 256)

    /** Bus keys as tables change; the sync manager pushes after local writes. */
    fun changeTicks(): Flow<String> = changes
    val hlc = Hlc(deviceId)
    private var localSeq = 0L

    init {
        db.rawQuery("SELECT MAX(hlc) FROM ops", null).use { if (it.moveToFirst()) it.getString(0)?.let(hlc::observe) }
        localSeq = maxOf(
            db.rawQuery("SELECT COALESCE(MAX(seq), 0) FROM ops WHERE device=?", arrayOf(deviceId)).single { it.getLong(0) },
            syncPrefs.getLong(K_SEQ_FLOOR, 0L),
        )
    }

    /**
     * Called when the op log is dropped. Peers that already hold seq 1..n from this device would ignore new ops
     * numbered from 1 again, so the counter carries on from where it was, across restarts too.
     */
    private fun keepSeqFloor() {
        // Called inside the transaction that drops the log: if the floor can't be saved, throwing here rolls that
        // back, which is better than a log that restarts from a seq peers have already seen.
        check(syncPrefs.edit().putLong(K_SEQ_FLOOR, localSeq).commit()) { "could not save the sync sequence floor" }
    }

    private fun <T> watch(vararg tables: String, query: (SQLiteDatabase) -> T): Flow<T> =
        // onSubscription, not onStart: the first query must run only once this collector is already
        // listening, or a write landing in between is never seen and the screen stays stale.
        changes.onSubscription { emit(tables.first()) }
            .filter { it in tables }
            .map { query(db) }
            .conflate()
            .flowOn(Dispatchers.IO)

    private suspend fun <T> write(vararg tables: String, block: (SQLiteDatabase) -> T): T =
        withContext(Dispatchers.IO) {
            val d = db
            d.beginTransaction()
            try {
                block(d).also { d.setTransactionSuccessful() }
            } finally {
                d.endTransaction()
            }
        }.also { tables.forEach { changes.tryEmit(it) } }

    private suspend fun <T> read(block: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) { block(db) }

    // ---------- Op log ----------

    /** Builder for the ops of one local change. */
    inner class Tx(val d: SQLiteDatabase) {
        val ops = ArrayList<Op>()
        private fun op(table: String, row: String, kind: String, fields: JSONObject) {
            ops += Op(Hlc.newId(), deviceId, ++localSeq, hlc.next(), table, row, kind, fields)
        }

        /** Counter values as they will be once the ops queued so far are applied. */
        private val pendingSums = HashMap<String, Double>()

        fun set(table: String, row: String, fields: Map<String, Any?>) {
            fields.forEach { (k, v) -> if (v is Number) pendingSums["$table/$row/$k"] = v.toDouble() }
            op(table, row, Op.SET, JSONObject().apply { fields.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } })
        }

        /**
         * Adds [amount] to what the user sees, which never goes below zero. The stored sum can be below zero after
         * two phones each used the last one; the op carries whatever takes the sum to the number the user ends up
         * looking at, so taking 3 from 1 and then adding 2 leaves 2, here and on every other phone.
         */
        fun delta(table: String, row: String, field: String, amount: Double) {
            val key = "$table/$row/$field"
            val sum = pendingSums[key] ?: sumNow(d, SyncTable.byName.getValue(table), row, field)
            val target = maxOf(0.0, maxOf(0.0, sum) + amount)
            pendingSums[key] = target
            if (target != sum) op(table, row, Op.DELTA, JSONObject().put(field, target - sum))
        }

        /** [into]: the row this one was merged into, so rows another phone still files under it follow it there. */
        fun delete(table: String, row: String, into: String? = null) =
            op(table, row, Op.DELETE, JSONObject().apply { if (into != null) put(Merge.INTO_FIELD, into) })
    }

    /** What one transaction of ops has touched so far. */
    private class Work {
        val dirty = LinkedHashSet<Pair<String, String>>()
        val touched = HashSet<String>()
        /** Photo files written or no longer shown. Those no recipe points at once the transaction is over are removed. */
        val files = HashSet<java.io.File>()
    }

    /** Runs [build] to collect ops, records them, and rebuilds the rows they belong to. */
    private suspend fun commit(build: Tx.() -> Unit): Set<String> = applying { d, work ->
        val tx = Tx(d).apply(build)
        for (op in tx.ops) record(d, op, work)
    }

    /** Applies ops from another device (already deduplicated by op id inside). Returns the bus keys that changed. */
    suspend fun applyRemote(ops: List<Op>): Set<String> = applying { d, work ->
        for (op in ops.sortedBy { it.hlc }) {
            hlc.observe(op.hlc)
            record(d, op, work)
        }
    }

    private suspend fun applying(block: (SQLiteDatabase, Work) -> Unit): Set<String> = withContext(Dispatchers.IO) {
        val d = db
        val work = Work()
        d.beginTransaction()
        try {
            block(d, work)
            for ((table, row) in work.dirty) rebuild(d, SyncTable.byName.getValue(table), row, work)
            d.setTransactionSuccessful()
        } finally {
            try {
                d.endTransaction()
            } finally {
                sweepPhotos(d, work.files)
            }
        }
        work.touched
    }.also { it.forEach(changes::tryEmit) }

    /**
     * Photo files change only around a transaction, never inside one that might still roll back: a new photo is
     * written under a name of its own, and files are removed here, afterwards, when no recipe row names them. So a
     * failed transaction leaves every recipe with the photo it had.
     */
    private fun sweepPhotos(d: SQLiteDatabase, files: Set<java.io.File>) {
        if (files.isEmpty()) return
        // In a transaction of its own so a write that is about to name one of these files can't interleave.
        d.beginTransaction()
        try {
            for (file in files) {
                val used = d.rawQuery("SELECT 1 FROM recipes WHERE photo=? LIMIT 1", arrayOf(file.name)).firstOrNull { true } ?: false
                if (!used) file.delete()
            }
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    /** Highest seq held per origin device: what we'd tell a peer we already have. */
    suspend fun cursors(): Map<String, Long> = read { d ->
        d.rawQuery("SELECT device, MAX(seq) FROM ops GROUP BY device", null).mapAll { it.getString(0) to it.getLong(1) }.toMap()
    }

    /** Ops a peer with [theirCursors] is missing, oldest first, so parents arrive before children. */
    suspend fun opsMissingFrom(theirCursors: Map<String, Long>, limit: Int = 500, afterHlc: String = "", maxBytes: Int = 2_000_000, upTo: Long = Long.MAX_VALUE): List<Op> = read { d ->
        val mine = d.rawQuery("SELECT DISTINCT device FROM ops", null).mapAll { it.getString(0) }
        val clauses = mine.joinToString(" OR ") { "(device=? AND seq>?)" }
        if (clauses.isEmpty()) return@read emptyList()
        val args = mine.flatMap { listOf(it, (theirCursors[it] ?: 0L).toString()) } + afterHlc + upTo.toString() + limit.toString()
        var bytes = 0
        d.rawQuery("SELECT op_id, device, seq, hlc, table_name, row_uuid, kind, payload FROM ops WHERE ($clauses) AND hlc > ? AND local_seq <= ? ORDER BY hlc LIMIT ?", args.toTypedArray()).use { c ->
            buildList {
                // Photo ops are big; keep each batch to a few megabytes so a sync frame stays small. Stop reading
                // at the budget rather than loading the whole page first. One oversized op still goes out alone.
                while (c.moveToNext()) {
                    val payload = c.getString(7)
                    if (isNotEmpty() && bytes + payload.length > maxBytes) break
                    bytes += payload.length
                    add(Op(c.getString(0), c.getString(1), c.getLong(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6), JSONObject(payload)))
                }
            }
        }
    }

    /**
     * Marks the op log as it is now, for [opsMissingFrom]'s `upTo`. Paging one exchange over a fixed set matters:
     * ops relayed in from a third phone between two pages could otherwise be sent only in part (the ones whose hlc
     * happens to fall after the page cursor), and the peer's "highest seq held" would then hide the rest for good.
     */
    suspend fun opLogMark(): Long = read { d -> d.rawQuery("SELECT COALESCE(MAX(local_seq), 0) FROM ops", null).single { it.getLong(0) } }

    suspend fun opCount(): Long = read { d -> d.rawQuery("SELECT COUNT(*) FROM ops", null).single { it.getLong(0) } }

    /** Stores one op and marks its row for [rebuild]. Ops already known, or for a table this version lacks, are ignored. */
    private fun record(d: SQLiteDatabase, op: Op, work: Work) {
        val table = SyncTable.byName[op.table] ?: return
        val key = arrayOf(op.table, op.row)
        // A row that is already there but that the log knows nothing about (older data, a default, a live cart being
        // finished) is snapshotted first, or rebuilding it from this op alone would lose what it holds.
        val covered = (d.rawQuery("SELECT 1 FROM ops WHERE table_name=? AND row_uuid=? LIMIT 1", key).firstOrNull { true } ?: false) ||
            (d.rawQuery("SELECT 1 FROM baselines WHERE table_name=? AND row_uuid=?", key).firstOrNull { true } ?: false)
        if (!covered) Baselines.snapshot(d, table, op.row)?.let { Baselines.save(d, op.table, op.row, it) }
        val inserted = d.insertWithOnConflict(
            "ops", null,
            cv("op_id" to op.id, "device" to op.device, "seq" to op.seq, "hlc" to op.hlc, "table_name" to op.table, "row_uuid" to op.row, "kind" to op.kind, "payload" to op.fields.toString()),
            SQLiteDatabase.CONFLICT_IGNORE,
        )
        if (inserted != -1L) work.dirty += op.table to op.row
    }

    /** The row's state from its baseline, if it has one, and every op recorded since. */
    private fun foldRow(d: SQLiteDatabase, table: SyncTable, row: String): RowState {
        val base = d.rawQuery("SELECT state, mark FROM baselines WHERE table_name=? AND row_uuid=?", arrayOf(table.name, row))
            .firstOrNull { RowState.fromJson(JSONObject(it.getString(0))) to it.getLong(1) }
        val ops = d.rawQuery(
            "SELECT op_id, device, seq, hlc, table_name, row_uuid, kind, payload FROM ops WHERE table_name=? AND row_uuid=? AND local_seq > ? ORDER BY hlc, op_id",
            arrayOf(table.name, row, "${base?.second ?: 0L}"),
        ).mapAll { Op(it.getString(0), it.getString(1), it.getLong(2), it.getString(3), it.getString(4), it.getString(5), it.getString(6), JSONObject(it.getString(7))) }
        return Merge.fold(table, row, base?.first, ops)
    }

    /** A counter's stored sum (which can be below zero), or what the row shows when no op has touched it yet. */
    private fun sumNow(d: SQLiteDatabase, table: SyncTable, row: String, field: String): Double {
        (foldRow(d, table, row).values[field] as? Number)?.let { return it.toDouble() }
        val col = table.columns[field] ?: return 0.0
        return d.rawQuery("SELECT $col FROM ${table.name} WHERE uuid=?", arrayOf(row)).firstOrNull { it.getDouble(0) } ?: 0.0
    }

    /**
     * Makes the stored row match its ops. The result depends only on which ops are known, not on the order they
     * came in: a delete loses to any later set, a row whose parent is deleted is hidden with it, and both come back,
     * complete, if the parent does.
     */
    private fun rebuild(d: SQLiteDatabase, table: SyncTable, row: String, work: Work) {
        val state = foldRow(d, table, row)
        if (!state.known) return
        if (!state.alive) return hide(d, table, row, state.tomb ?: return, state.into, work)
        val orphaned = table.refs.any { (field, ref) -> (state.values[field] as? String)?.let { resolve(d, ref.second, it) == null } ?: false }
        if (orphaned) hide(d, table, row, ORPHAN, null, work) else show(d, table, row, state, work)
    }

    /** The hlc and merge target recorded for a row that is hidden, or null when it isn't. */
    private fun hiddenMark(d: SQLiteDatabase, table: String, row: String): Pair<String, String?>? =
        d.rawQuery("SELECT hlc, into_uuid FROM tombstones WHERE table_name=? AND row_uuid=?", arrayOf(table, row)).firstOrNull { it.getString(0) to it.getStringOrNull(1) }

    /** The row to file children of [uuid] under: itself, the row it was merged into, or null when it is simply gone. */
    private fun resolve(d: SQLiteDatabase, table: String, uuid: String): String? {
        var at = uuid
        repeat(8) {
            val mark = hiddenMark(d, table, at) ?: return at
            at = mark.second ?: return null
        }
        return null
    }

    /** Tables with a reference to [table], with the column holding it. */
    private fun childTables(table: SyncTable): List<Pair<SyncTable, String>> =
        SyncTable.ALL.flatMap { child -> child.refs.values.filter { it.second == table.name }.map { child to it.first } }

    private fun hide(d: SQLiteDatabase, table: SyncTable, row: String, hlc: String, into: String?, work: Work) {
        val before = hiddenMark(d, table.name, row)
        d.insertWithOnConflict("tombstones", null, cv("table_name" to table.name, "row_uuid" to row, "hlc" to hlc, "into_uuid" to into), SQLiteDatabase.CONFLICT_REPLACE)
        val id = localIdOf(d, table.name, row) ?: run {
            // Already hidden, but a newer delete changed where its children belong (a merge after a plain delete,
            // or the reverse): the children placed by the old answer are looked at again.
            if (before != null && before.second != into) recheckChildren(d, table, before.second, work)
            return
        }
        val children = childTables(table)
        val kids = children.flatMap { (child, col) -> d.rawQuery("SELECT uuid FROM ${child.name} WHERE $col=?", arrayOf("$id")).mapAll { child to it.getString(0) } }
        // Merged into another row: everything under this one moves there, including rows with no ops of their own
        // (a cart in progress). Otherwise the children go with it.
        val target = into?.let { resolve(d, table.name, it) }?.takeIf { it != row }?.let { localIdOf(d, table.name, it) ?: ensureRow(d, table, it) }
        if (target != null) for ((child, col) in children) d.execSQL("UPDATE OR IGNORE ${child.name} SET $col=? WHERE $col=?", arrayOf<Any>(target, id))
        for ((child, uuid) in kids) rebuild(d, child, uuid, work)
        if (table.name == "recipes") d.rawQuery("SELECT photo FROM recipes WHERE uuid=?", arrayOf(row)).firstOrNull { it.getStringOrNull(0) }?.let { photoNamed(it) }?.let { work.files += it }
        d.delete(table.name, "uuid=?", arrayOf(row))
        work.touched += table.bus
        children.forEach { work.touched += it.first.bus }
    }

    private fun show(d: SQLiteDatabase, table: SyncTable, row: String, state: RowState, work: Work) {
        val was = hiddenMark(d, table.name, row)
        if (was != null) d.delete("tombstones", "table_name=? AND row_uuid=?", arrayOf(table.name, row))
        ensureRow(d, table, row)
        val values = ContentValues()
        for ((field, col) in table.columns) {
            if (!state.values.containsKey(field)) continue
            val value = state.values[field]
            if (table.name == "recipes" && field == "photo") putPhoto(d, row, state, values, work)
            else putValue(values, col, if (field in state.counted && value is Number) maxOf(0.0, value.toDouble()) else value)
        }
        for ((field, ref) in table.refs) {
            val parent = (state.values[field] as? String)?.let { resolve(d, ref.second, it) } ?: continue
            values.put(ref.first, localIdOf(d, ref.second, parent) ?: ensureRow(d, SyncTable.byName.getValue(ref.second), parent))
        }
        work.touched += table.bus
        if (table.name == "prices" && !settlePricePlace(d, row, values)) return
        if (values.size() > 0) d.update(table.name, values, "uuid=?", arrayOf(row))
        // Back after a delete: rows hidden only because this one was gone return too, and rows that had followed a
        // merge to another row are looked at again, since they belong here once more.
        if (was != null) recheckChildren(d, table, was.second, work)
    }

    /**
     * Rebuilds the rows whose place depends on a [table] row that just changed between hidden, merged and shown:
     * the ones hidden for want of a parent, and the ones filed under [mergedInto], where a merge had sent them.
     */
    private fun recheckChildren(d: SQLiteDatabase, table: SyncTable, mergedInto: String?, work: Work) {
        for ((child, _) in childTables(table)) {
            d.rawQuery("SELECT row_uuid FROM tombstones WHERE table_name=? AND hlc=?", arrayOf(child.name, ORPHAN)).mapAll { it.getString(0) }.forEach { rebuild(d, child, it, work) }
        }
        val target = mergedInto?.let { resolve(d, table.name, it) }?.let { localIdOf(d, table.name, it) } ?: return
        for ((child, col) in childTables(table)) {
            d.rawQuery("SELECT uuid FROM ${child.name} WHERE $col=?", arrayOf("$target")).mapAll { it.getString(0) }.forEach { rebuild(d, child, it, work) }
        }
    }

    /**
     * A store has one price per barcode, but after two stores are merged two price rows can claim the same place.
     * The one seen most recently stays (the uuid settles a tie), the same on every phone; the other is hidden the
     * way a row without a parent is. Returns false when [row] is the one that gives way.
     */
    private fun settlePricePlace(d: SQLiteDatabase, row: String, values: ContentValues): Boolean {
        val mine = d.rawQuery("SELECT store_id, barcode, seen_at FROM prices WHERE uuid=?", arrayOf(row)).firstOrNull { Triple(it.getLong(0), it.getString(1), it.getLong(2)) } ?: return true
        val store = values.getAsLong("store_id") ?: mine.first
        val barcode = values.getAsString("barcode") ?: mine.second
        val seen = values.getAsLong("seen_at") ?: mine.third
        val other = d.rawQuery("SELECT uuid, seen_at FROM prices WHERE store_id=? AND barcode=? AND uuid<>?", arrayOf("$store", barcode, row)).firstOrNull { it.getString(0) to it.getLong(1) } ?: return true
        val wins = seen > other.second || (seen == other.second && row > other.first)
        val loser = if (wins) other.first else row
        d.insertWithOnConflict("tombstones", null, cv("table_name" to "prices", "row_uuid" to loser, "hlc" to ORPHAN, "into_uuid" to null), SQLiteDatabase.CONFLICT_REPLACE)
        d.delete("prices", "uuid=?", arrayOf(loser))
        return wins
    }

    /** Points the photo column at the winning photo, writing its file first if this phone doesn't have it yet. */
    private fun putPhoto(d: SQLiteDatabase, row: String, state: RowState, values: ContentValues, work: Work) {
        val current = d.rawQuery("SELECT photo FROM recipes WHERE uuid=?", arrayOf(row)).firstOrNull { it.getStringOrNull(0) }
        val name = (state.values["photo"] as? String)?.takeIf { photoNamed(it) != null }
        val opId = state.photoOp
        if (name != null && opId != null) {
            val file = photoNamed(name)!!
            if (!file.exists()) {
                val bytes = d.rawQuery("SELECT payload FROM ops WHERE op_id=?", arrayOf(opId)).firstOrNull { it.getString(0) }
                    ?.let { JSONObject(it).optString(PHOTO_FIELD) }?.takeIf { it.isNotEmpty() }
                    ?.let { try { android.util.Base64.decode(it, android.util.Base64.NO_WRAP) } catch (e: IllegalArgumentException) { null } }
                // A photo this phone can't produce (its op is gone, or isn't valid base64) changes nothing: the row
                // keeps the photo it shows rather than pointing at a file that isn't there.
                    ?: return
                val temp = java.io.File(photosDir, "$name.tmp")
                try {
                    temp.writeBytes(bytes)
                    // Failing here rolls the transaction back, so the recipe keeps its old photo.
                    if (!temp.renameTo(file)) throw java.io.IOException("could not store the recipe photo")
                } finally {
                    temp.delete()
                }
                work.files += file
            }
        }
        if (name == current) return
        current?.let { photoNamed(it) }?.let { work.files += it }
        if (name == null) values.putNull("photo") else values.put("photo", name)
    }

    /** The file a stored photo name refers to, or null unless it is exactly `<plain id>.jpg` inside [photosDir]. */
    private fun photoNamed(name: String): java.io.File? = if (Merge.safePhotoName(name)) java.io.File(photosDir, name) else null

    /** Inserts a row with defaults (and placeholder parents for required references) so a later set can fill it. */
    private fun ensureRow(d: SQLiteDatabase, table: SyncTable, uuid: String): Long {
        localIdOf(d, table.name, uuid)?.let { return it }
        val values = cv("uuid" to uuid)
        table.defaults.forEach { (col, v) -> putValue(values, col, v) }
        for ((col, refTable) in table.refs.values) {
            values.put(col, ensureRow(d, SyncTable.byName.getValue(refTable), "placeholder:$refTable"))
        }
        if (table.name == "products") values.put("barcode", uuid.removePrefix("product:"))
        d.insertOrThrow(table.name, null, values)
        return localIdOf(d, table.name, uuid)!!
    }

    private fun localIdOf(d: SQLiteDatabase, table: String, uuid: String): Long? =
        d.rawQuery("SELECT rowid FROM $table WHERE uuid=?", arrayOf(uuid)).firstOrNull { it.getLong(0) }

    private fun uuidOf(d: SQLiteDatabase, table: String, id: Long): String =
        d.rawQuery("SELECT uuid FROM $table WHERE rowid=?", arrayOf("$id")).firstOrNull { it.getString(0) } ?: error("$table $id has no uuid")

    private fun putValue(values: ContentValues, col: String, raw: Any?) {
        when (raw) {
            null -> values.putNull(col)
            is String -> values.put(col, raw)
            is Boolean -> values.put(col, if (raw) 1 else 0)
            is Int -> values.put(col, raw.toLong())
            is Long -> values.put(col, raw)
            is Double -> if (raw % 1.0 == 0.0 && col in INTEGER_COLUMNS) values.put(col, raw.toLong()) else values.put(col, raw)
            is Number -> values.put(col, raw.toDouble())
            else -> values.put(col, raw.toString())
        }
    }

    /**
     * Creates ops for what the log doesn't hold yet (data from before the household existed), so it replicates:
     * whole rows that have no ops, and the missing fields of rows that only ever had some of theirs written, such as
     * an old item that was renamed or counted down but never created through the log. Safe to call repeatedly.
     */
    suspend fun seedOpsForExistingState() = commit {
        for (table in SyncTable.ALL) {
            val where = when (table.name) {
                // The live cart is local to this phone; only finished trips are shared.
                "cart_sessions" -> "finished_at IS NOT NULL"
                "cart_lines" -> "session_id IN (SELECT id FROM cart_sessions WHERE finished_at IS NOT NULL)"
                else -> "1"
            }
            val creation = CREATION.getValue(table.name)
            for (uuid in d.rawQuery("SELECT uuid FROM ${table.name} WHERE $where AND uuid NOT LIKE 'placeholder:%'", null).mapAll { it.getString(0) }) {
                val state = foldRow(d, table, uuid)
                // Created through the log: every phone has the same row already. Fields added in later versions have
                // no op, but they hold the same default everywhere, and sending ours could overwrite a newer value.
                if (state.clocks.keys.containsAll(creation)) continue
                val stored = Baselines.snapshot(d, table, uuid) ?: continue
                val fields = HashMap<String, Any?>()
                for ((field, value) in stored.values) {
                    if (field in state.clocks || field == "photo") continue
                    // Trips finished before the rate was recorded have none and keep falling back to the store's.
                    if (field == "tax_rate" && table.name == "cart_sessions" && value == null) continue
                    fields[field] = value
                }
                if (table.name == "recipes" && PHOTO_FIELD !in state.clocks) {
                    // Without this a newly joined phone gets the recipe but no picture.
                    val photo = (stored.values["photo"] as? String)?.let { photoNamed(it) }?.takeIf { it.isFile }
                    if (photo != null) fields[PHOTO_FIELD] = android.util.Base64.encodeToString(photo.readBytes(), android.util.Base64.NO_WRAP)
                }
                if (fields.isNotEmpty()) set(table.name, uuid, fields)
            }
        }
    }

    /**
     * One-time cleanup for data entered before the size field existed: a unit that contains a digit ("1 Packet",
     * "1.25 OZ") was really a pack size. Emitted as ops so every phone converges on the same result.
     */
    suspend fun migrateUnitsToSizes() = commit {
        d.rawQuery("SELECT uuid, unit FROM items WHERE size = '' AND unit GLOB '*[0-9]*'", null)
            .mapAll { it.getString(0) to it.getString(1) }
            .forEach { (uuid, unit) -> set("items", uuid, mapOf("size" to unit.trim(), "unit" to "")) }
    }

    /**
     * Two phones that each had data before pairing both brought their own "Pantry", "Fridge" and "My grocery store".
     * Fold rows with the same name together, keeping the one with the smallest uuid so every phone picks the same
     * survivor, and point items, prices and trips at it. Emitted as ops, so it replicates. Returns how many were merged.
     */
    suspend fun mergeDuplicates(): Int {
        var merged = 0
        commit {
            fun groups(table: String) = d.rawQuery("SELECT id, uuid, name FROM $table WHERE uuid NOT LIKE 'placeholder:%'", null)
                .mapAll { Triple(it.getLong(0), it.getString(1), it.getString(2).trim().lowercase()) }
                .groupBy { it.third }.values.filter { it.size > 1 }.map { it.sortedBy { row -> row.second } }
            for (group in groups("locations")) {
                val keep = group.first()
                for (dup in group.drop(1)) {
                    d.rawQuery("SELECT uuid FROM items WHERE location_id=?", arrayOf("${dup.first}")).mapAll { it.getString(0) }
                        .forEach { set("items", it, mapOf("location" to keep.second)) }
                    delete("locations", dup.second, into = keep.second)
                    merged++
                }
            }
            for (group in groups("stores")) {
                val keep = group.first()
                // Newest price chosen so far per barcode. Ops queued here aren't in the database yet, so with several
                // duplicates each one must be compared with the pending winner, not only with what is stored.
                val newest = HashMap<String, Long>()
                for (dup in group.drop(1)) {
                    d.rawQuery("SELECT uuid, barcode, price, seen_at FROM prices WHERE store_id=?", arrayOf("${dup.first}"))
                        .mapAll { listOf(it.getString(0), it.getString(1), it.getDouble(2), it.getLong(3)) }
                        .forEach { (uuid, bc, price, seen) ->
                            // The surviving store keeps its own price for the barcode unless the duplicate's is newer.
                            val kept = newest[bc as String] ?: d.rawQuery("SELECT seen_at FROM prices WHERE store_id=? AND barcode=?", arrayOf("${keep.first}", bc)).firstOrNull { it.getLong(0) }
                            if (kept == null || (seen as Long) > kept) {
                                newest[bc] = seen as Long
                                set("prices", "price:${keep.second}:$bc", mapOf("store" to keep.second, "barcode" to bc, "price" to price, "seen_at" to seen))
                            }
                            delete("prices", uuid as String)
                        }
                    d.rawQuery("SELECT uuid, finished_at FROM cart_sessions WHERE store_id=?", arrayOf("${dup.first}"))
                        .mapAll { it.getString(0) to it.isNull(1) }
                        .forEach { (uuid, open) ->
                            if (open) d.update("cart_sessions", cv("store_id" to keep.first), "uuid=?", arrayOf(uuid)) // live cart: local only
                            else set("cart_sessions", uuid, mapOf("store" to keep.second))
                        }
                    delete("stores", dup.second, into = keep.second)
                    merged++
                }
            }
        }
        return merged
    }

    /**
     * Fills blank pack sizes from the product cache (if the item was scanned) or from a size written in the item's
     * name ("Tuna 5 oz"). Emitted as ops so every phone converges; safe to run on every start.
     */
    suspend fun backfillSizes(): Int {
        var filled = 0
        commit {
            d.rawQuery(
                "SELECT i.uuid, i.name, p.quantity_text, p.name FROM items i LEFT JOIN products p ON p.barcode = i.barcode WHERE i.size = ''",
                null,
            ).mapAll { listOf(it.getString(0), it.getString(1), it.getStringOrNull(2), it.getStringOrNull(3)) }
                .forEach { (uuid, name, cachedSize, productName) ->
                    val size = cachedSize?.let { com.sovereignedge.pocketpantry.barcode.SizeParser.parse(it) ?: it }
                        ?: com.sovereignedge.pocketpantry.barcode.SizeParser.parse(name)
                        ?: com.sovereignedge.pocketpantry.barcode.SizeParser.parse(productName)
                    if (size != null) {
                        set("items", uuid as String, mapOf("size" to size))
                        filled++
                    }
                }
        }
        return filled
    }

    /** Debug builds only: fills the household with a realistic sample so screens can be reviewed. */
    suspend fun seedDemo(): Long {
        val locs = locations().first().associateBy { it.name }
        val today = java.time.LocalDate.now()
        fun loc(name: String) = locs[name]?.id ?: locs.values.first().id
        listOf(
            Item(0, "Greek yogurt", null, "Fage", 2.0, "", "500 g", loc("Fridge"), today.plusDays(2).toEpochDay(), "", null, 0, 0),
            Item(0, "Whole milk", null, "Organic Valley", 1.0, "L", "", loc("Fridge"), today.plusDays(6).toEpochDay(), "", 1.0, 0, 0),
            Item(0, "Cherry tomatoes", null, null, 1.0, "", "250 g", loc("Fridge"), today.minusDays(1).toEpochDay(), "", null, 0, 0),
            Item(0, "Arborio rice", null, "Riso Gallo", 1.0, "", "1 kg", loc("Pantry"), null, "", null, 0, 0),
            Item(0, "Chickpeas", null, "Goya", 4.0, "cans", "15 oz", loc("Pantry"), null, "", 2.0, 0, 0),
            Item(0, "Olive oil", null, "Colavita", 1.0, "", "750 ml", loc("Counter"), null, "Extra virgin", null, 0, 0),
            Item(0, "Bananas", null, null, 5.0, "", "", loc("Counter"), today.plusDays(3).toEpochDay(), "", null, 0, 0),
            Item(0, "Peas", null, "Birds Eye", 2.0, "bags", "400 g", loc("Freezer"), null, "", null, 0, 0),
            Item(0, "Salmon fillets", null, null, 0.0, "", "2 × 150 g", loc("Freezer"), null, "", 1.0, 0, 0),
        ).forEach { upsertItem(it) }
        addToShoppingList("Eggs", "12"); addToShoppingList("Spinach", "1 bag"); addToShoppingList("Lemons", "3"); addToShoppingList("Parmesan")
        shoppingListNow().firstOrNull { it.name == "Parmesan" }?.let { setChecked(it.id, true) }
        val storeId = saveStore(Store(0, "Safeway", 8.75))
        val session = startSession(storeId)
        addCartLine(CartLine(0, session, "049000006346", "Coca-Cola 12 pack", 7.99, 1.0, true))
        addCartLine(CartLine(0, session, null, "Sourdough loaf", 4.49, 1.0, false))
        addCartLine(CartLine(0, session, null, "Avocados", 1.25, 4.0, false))
        finishSession(CartSession(session, storeId, System.currentTimeMillis() - 3_600_000, null))
        // A trip in progress, so the cart screen has lines to show.
        val open = startSession(storeId)
        addCartLine(CartLine(0, open, null, "Sourdough loaf", 4.49, 1.0, false))
        addCartLine(CartLine(0, open, null, "Avocados", 1.25, 4.0, false))
        addCartLine(CartLine(0, open, "049000006346", "Coca-Cola 12 pack", 7.99, 1.0, true))
        saveRecipe("Lemon tuna spaghetti", "# Lemon tuna spaghetti\n\n## Ingredients\n- 200 g spaghetti\n- 1 can tuna\n- Cherry tomatoes\n- Lemon\n\n## Method\n1. Boil the pasta.\n2. Toss with everything else.", "", rating = 4)
        saveRecipe("Chickpea curry", "# Chickpea curry\n\n## Ingredients\n- 2 cans chickpeas\n- Coconut milk\n\n## Method\n1. Simmer 20 minutes.", "", rating = 5)
        return storeId
    }

    /** True when nothing but the seeded defaults exists, so joining a household can start from the other phone's data. */
    suspend fun isPristine(): Boolean = read { it.isPristineNow() }

    private fun SQLiteDatabase.isPristineNow(): Boolean {
        fun count(sql: String) = rawQuery(sql, null).single { it.getLong(0) }
        // cart_lines covers a trip in progress: it has no ops, and it would be deleted along with its store.
        return count("SELECT COUNT(*) FROM items") == 0L && count("SELECT COUNT(*) FROM shopping_list") == 0L && count("SELECT COUNT(*) FROM recipes") == 0L &&
            count("SELECT COUNT(*) FROM cart_sessions WHERE finished_at IS NOT NULL") == 0L && count("SELECT COUNT(*) FROM cart_lines") == 0L &&
            count("SELECT COUNT(*) FROM ops") == 0L &&
            storesNow().map { it.name } == listOf(PantryDb.DEFAULT_STORE) && locationsNow().map { it.name } == PantryDb.DEFAULT_LOCATIONS
    }

    /**
     * Removes the seeded defaults (without ops) so a joined household's locations and stores arrive without
     * duplicates. Only when the phone [isPristine], checked in the same transaction; returns whether it did.
     */
    suspend fun dropDefaultsForJoin(): Boolean = write(T_LOCATIONS, T_STORES, T_CART) { d ->
        if (!d.isPristineNow()) return@write false
        d.delete("locations", null, null)
        d.delete("stores", null, null)
        d.delete("baselines", null, null)
        true
    }

    // ---------- Peers ----------

    data class Peer(val deviceId: String, val name: String, val addrs: List<String>, val lastSeen: Long, val lastSync: Long?)

    fun peers(): Flow<List<Peer>> = watch(T_PEERS) { it.peersNow() }
    suspend fun peersNow(): List<Peer> = read { it.peersNow() }

    private fun SQLiteDatabase.peersNow(): List<Peer> =
        rawQuery("SELECT device_id, name, addrs, last_seen, last_sync FROM peers ORDER BY name", null).mapAll { c ->
            val arr = JSONArray(c.getString(2))
            Peer(c.getString(0), c.getString(1), (0 until arr.length()).map { arr.getString(it) }, c.getLong(3), if (c.isNull(4)) null else c.getLong(4))
        }

    /** Records a device we talked to. Addresses are merged, newest first, so a Tailscale address learnt once is kept. */
    suspend fun rememberPeer(deviceId: String, name: String, addrs: List<String>, synced: Boolean) = write(T_PEERS) { d ->
        val existing = d.peersNow().firstOrNull { it.deviceId == deviceId }
        val merged = (addrs + (existing?.addrs ?: emptyList())).distinct().take(12)
        val now = System.currentTimeMillis()
        d.insertWithOnConflict(
            "peers", null,
            cv("device_id" to deviceId, "name" to name, "addrs" to JSONArray(merged).toString(), "last_seen" to now, "last_sync" to (if (synced) now else existing?.lastSync)),
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    suspend fun addManualPeer(addr: String) = write(T_PEERS) { d ->
        d.insertWithOnConflict("peers", null, cv("device_id" to "manual:$addr", "name" to addr, "addrs" to JSONArray(listOf(addr)).toString(), "last_seen" to 0L), SQLiteDatabase.CONFLICT_IGNORE)
    }

    suspend fun forgetPeer(deviceId: String) = write(T_PEERS) { d -> d.delete("peers", "device_id=?", arrayOf(deviceId)) }

    /** Leaving a household: forget the other devices and the replication log, keep the data. */
    suspend fun clearSyncState() = write(T_PEERS) { d ->
        d.delete("peers", null, null)
        d.delete("ops", null, null)
        d.delete("clocks", null, null)
        d.delete("tombstones", null, null)
        // With the log gone every row is as good as new: each gets a fresh baseline when its next op is recorded.
        d.delete("baselines", null, null)
        keepSeqFloor()
    }

    // ---------- Locations ----------

    fun locations(): Flow<List<Location>> = watch(T_LOCATIONS) { it.locationsNow() }

    private fun SQLiteDatabase.locationsNow(): List<Location> =
        rawQuery("SELECT id, name, sort_order FROM locations WHERE uuid NOT LIKE 'placeholder:%' ORDER BY sort_order, id", null).mapAll {
            Location(it.getLong(0), it.getString(1), it.getInt(2))
        }

    suspend fun addLocation(name: String) = commit {
        val next = d.rawQuery("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM locations", null).single { it.getInt(0) }
        set("locations", Hlc.newId(), mapOf("name" to name.trim(), "sort_order" to next))
    }

    suspend fun renameLocation(id: Long, name: String) = commit { set("locations", uuidOf(d, "locations", id), mapOf("name" to name.trim())) }

    /** Deleting a location deletes its items; callers confirm first. */
    suspend fun deleteLocation(id: Long) = commit {
        d.rawQuery("SELECT uuid FROM items WHERE location_id=?", arrayOf("$id")).mapAll { it.getString(0) }.forEach { delete("items", it) }
        delete("locations", uuidOf(d, "locations", id))
    }

    // ---------- Inventory ----------

    fun items(): Flow<List<Item>> = watch(T_ITEMS, T_LOCATIONS) { d ->
        d.rawQuery("SELECT $ITEM_COLS FROM items ORDER BY LOWER(name)", null).mapAll { it.toItem() }
    }

    suspend fun item(id: Long): Item? = read { d ->
        d.rawQuery("SELECT $ITEM_COLS FROM items WHERE id=?", arrayOf("$id")).firstOrNull { it.toItem() }
    }

    suspend fun itemsNow(): List<Item> = read { d -> d.rawQuery("SELECT $ITEM_COLS FROM items ORDER BY LOWER(name)", null).mapAll { it.toItem() } }

    private fun itemFields(item: Item, locationUuid: String) = mapOf(
        "name" to item.name.trim(), "barcode" to item.barcode?.ifBlank { null }, "brand" to item.brand?.ifBlank { null },
        "quantity" to item.quantity, "unit" to item.unit.trim(), "size" to item.size.trim(), "location" to locationUuid, "expires_on" to item.expiresOn,
        "notes" to item.notes.trim(), "low_threshold" to item.lowThreshold, "added_at" to item.addedAt, "updated_at" to item.updatedAt,
    )

    /**
     * New items write every field. Edits write only the fields that differ from [original], the item as the caller
     * first read it, so saving doesn't overwrite a field another phone changed in the meantime: a quantity that sync
     * moved from 4 to 3 while the editor was open isn't written back as 4 by a save that only renamed the item.
     * Without [original] the comparison is against what is stored now. [quantityDelta] is added to an existing
     * item's quantity as a delta op, so it combines with changes made on other phones.
     */
    suspend fun upsertItem(item: Item, original: Item? = null, quantityDelta: Double? = null) = commit {
        val now = System.currentTimeMillis()
        val locationUuid = uuidOf(d, "locations", item.locationId)
        if (item.id == 0L) {
            set("items", Hlc.newId(), itemFields(item.copy(addedAt = now, updatedAt = now), locationUuid))
        } else {
            val current = d.rawQuery("SELECT $ITEM_COLS FROM items WHERE id=?", arrayOf("${item.id}")).firstOrNull { it.toItem() } ?: return@commit
            val base = original ?: current
            val baseLocation = d.rawQuery("SELECT uuid FROM locations WHERE rowid=?", arrayOf("${base.locationId}")).firstOrNull { it.getString(0) } ?: ""
            val before = itemFields(base.copy(addedAt = current.addedAt), baseLocation)
            val after = itemFields(item.copy(addedAt = current.addedAt, updatedAt = now), locationUuid)
            val changed = after.filter { (k, v) -> k != "updated_at" && before[k] != v }
            if (changed.isNotEmpty()) set("items", uuidOf(d, "items", item.id), changed + ("updated_at" to now))
            // In the same transaction as the edit, so a rejected edit never leaves the quantity half-changed.
            if (quantityDelta != null && quantityDelta != 0.0) delta("items", uuidOf(d, "items", item.id), "quantity", quantityDelta)
        }
    }

    suspend fun adjustQuantity(id: Long, delta: Double) = commit { delta("items", uuidOf(d, "items", id), "quantity", delta) }

    suspend fun deleteItem(id: Long) = commit { delete("items", uuidOf(d, "items", id)) }

    /**
     * Adds finished cart lines to the inventory. A line whose barcode (or, failing that, name) already exists in the
     * chosen location tops up that item; anything else becomes a new item.
     */
    suspend fun stockFromCart(lines: List<CartLine>, locationId: Long, autoSort: Boolean = true) {
        val targets = stockTargets(lines, locationId, autoSort)
        commit { stock(lines) { targets[it] ?: locationId } }
    }

    /** Keyed by the line itself, not its id: callers may pass lines that were never stored and all have id 0. */
    private suspend fun stockTargets(lines: List<CartLine>, locationId: Long, autoSort: Boolean): Map<CartLine, Long> =
        lines.associateWith { line -> (if (autoSort) suggestLocation(line.name, null, line.barcode) else null) ?: locationId }

    private fun Tx.stock(lines: List<CartLine>, targetOf: (CartLine) -> Long) {
        val now = System.currentTimeMillis()
        // Ops are applied after the whole batch is built, so the queries below can't see an item created for an
        // earlier line. Remember those here, or two lines for one product become two pantry items.
        val created = HashMap<String, String>()
        for (line in lines) {
            val target = targetOf(line)
            val identity = line.barcode?.let { "barcode:$it" } ?: "name:${line.name.trim().lowercase()}"
            // Top up the same product wherever it already lives; otherwise create it in the chosen (or guessed) location.
            val existing = created[identity] ?: line.barcode?.let { bc ->
                d.rawQuery("SELECT uuid FROM items WHERE barcode=? ORDER BY CASE WHEN location_id=? THEN 0 ELSE 1 END LIMIT 1", arrayOf(bc, "$target")).firstOrNull { it.getString(0) }
            } ?: d.rawQuery("SELECT uuid FROM items WHERE LOWER(name)=LOWER(?) ORDER BY CASE WHEN location_id=? THEN 0 ELSE 1 END LIMIT 1", arrayOf(line.name, "$target")).firstOrNull { it.getString(0) }
            if (existing != null) {
                delta("items", existing, "quantity", line.qty)
            } else {
                val item = Item(0, line.name, line.barcode, null, line.qty, "", "", target, null, "", null, now, now)
                val uuid = Hlc.newId()
                set("items", uuid, itemFields(item, uuidOf(d, "locations", target)))
                created[identity] = uuid
            }
        }
    }

    /**
     * Finishes a trip in one transaction: stocks the pantry from its lines when [stockInto] is given, then closes
     * the trip and publishes it. A trip that is already finished is left alone, so a second tap, or a checkout that
     * was interrupted and tried again, can't add the same quantities twice. Returns whether it finished the trip.
     */
    suspend fun checkout(session: CartSession, stockInto: Long?, autoSort: Boolean = true): Boolean {
        val targets = if (stockInto == null) emptyMap() else stockTargets(tripLines(session.id), stockInto, autoSort)
        var finished = false
        commit {
            // Read here, inside the transaction, not taken from the caller: merging duplicate stores moves an open
            // trip to the surviving store, and a copy from before that would name a store that no longer exists.
            val stored = d.openSessionById(session.id) ?: return@commit
            if (stockInto != null) stock(d.cartLinesNow(stored.id)) { targets[it] ?: stockInto }
            finish(stored)
            finished = true
        }
        return finished
    }

    /**
     * Where a product most likely belongs: wherever the household already keeps the same barcode, else the location
     * whose name matches the guesser's verdict for the name, brand and category. Null when there's no good answer.
     */
    suspend fun suggestLocation(name: String?, brand: String? = null, barcode: String? = null, category: String? = null): Long? = read { d ->
        barcode?.let { bc ->
            d.rawQuery("SELECT location_id FROM items WHERE barcode=? ORDER BY updated_at DESC LIMIT 1", arrayOf(bc)).firstOrNull { it.getLong(0) }?.let { return@read it }
        }
        val cat = category ?: barcode?.let { bc -> d.rawQuery("SELECT category FROM products WHERE barcode=?", arrayOf(bc)).firstOrNull { it.getStringOrNull(0) } }
        val kind = com.sovereignedge.pocketpantry.barcode.LocationGuesser.guess(name, brand, cat) ?: return@read null
        val locations = d.locationsNow()
        val match = com.sovereignedge.pocketpantry.barcode.LocationGuesser.matchLocation(kind, locations.map { it.name }) ?: return@read null
        locations.first { it.name == match }.id
    }

    data class Move(val item: Item, val from: Location, val to: Location)

    /**
     * Items the guesser would move somewhere else; nothing is changed. Only items in a pantry-style location (or one
     * the guesser doesn't recognise) are candidates: frozen fish lives in the Freezer and fresh herbs in the Fridge
     * because someone put them there, and a name alone can't tell "frozen cod" from "cod".
     */
    suspend fun autoSortPlan(): List<Move> {
        val locations = locations().first()
        val byId = locations.associateBy { it.id }
        val keep = setOf(com.sovereignedge.pocketpantry.barcode.LocationGuesser.Kind.FRIDGE, com.sovereignedge.pocketpantry.barcode.LocationGuesser.Kind.FREEZER)
            .mapNotNull { com.sovereignedge.pocketpantry.barcode.LocationGuesser.matchLocation(it, locations.map { l -> l.name }) }.toSet()
        return itemsNow().mapNotNull { item ->
            if (byId[item.locationId]?.name in keep) return@mapNotNull null
            val category = item.barcode?.let { product(it)?.category }
            val kind = com.sovereignedge.pocketpantry.barcode.LocationGuesser.guess(item.name, item.brand, category) ?: return@mapNotNull null
            val targetName = com.sovereignedge.pocketpantry.barcode.LocationGuesser.matchLocation(kind, locations.map { it.name }) ?: return@mapNotNull null
            val to = locations.first { it.name == targetName }
            val from = byId[item.locationId] ?: return@mapNotNull null
            if (to.id == from.id) null else Move(item, from, to)
        }
    }

    suspend fun applyMoves(moves: List<Move>) = commit {
        for (move in moves) set("items", uuidOf(d, "items", move.item.id), mapOf("location" to uuidOf(d, "locations", move.to.id)))
    }

    // ---------- Product cache ----------

    suspend fun product(barcode: String): Product? = read { d ->
        d.rawQuery("SELECT barcode, name, brand, quantity_text, source, category FROM products WHERE barcode=?", arrayOf(barcode)).firstOrNull {
            Product(it.getString(0), it.getString(1), it.getStringOrNull(2), it.getStringOrNull(3), it.getString(4), it.getStringOrNull(5))
        }
    }

    private fun productFields(product: Product) =
        mapOf("barcode" to product.barcode, "name" to product.name.trim(), "brand" to product.brand, "quantity_text" to product.quantityText, "source" to product.source, "updated_at" to System.currentTimeMillis(), "category" to product.category)

    suspend fun rememberProduct(product: Product) = commit { set("products", "product:${product.barcode}", productFields(product)) }

    /**
     * Stores [product] only if its barcode isn't cached yet and returns what the cache holds afterwards. For lookup
     * results: the user may have named the product by hand while the request was still out, and that name wins.
     */
    suspend fun rememberProductIfAbsent(product: Product): Product {
        var result = product
        commit {
            val existing = d.rawQuery("SELECT barcode, name, brand, quantity_text, source, category FROM products WHERE barcode=?", arrayOf(product.barcode)).firstOrNull {
                Product(it.getString(0), it.getString(1), it.getStringOrNull(2), it.getStringOrNull(3), it.getString(4), it.getStringOrNull(5))
            }
            if (existing != null) result = existing else set("products", "product:${product.barcode}", productFields(product))
        }
        return result
    }

    // ---------- Stores and prices ----------

    fun stores(): Flow<List<Store>> = watch(T_STORES) { d -> d.storesNow() }

    private fun SQLiteDatabase.storesNow(): List<Store> =
        rawQuery("SELECT id, name, tax_rate FROM stores WHERE uuid NOT LIKE 'placeholder:%' ORDER BY LOWER(name)", null).mapAll { Store(it.getLong(0), it.getString(1), it.getDouble(2)) }

    suspend fun saveStore(store: Store): Long {
        val uuid = if (store.id == 0L) Hlc.newId() else read { uuidOf(it, "stores", store.id) }
        commit { set("stores", uuid, mapOf("name" to store.name.trim(), "tax_rate" to store.taxRate)) }
        return read { localIdOf(it, "stores", uuid) ?: 0L }
    }

    suspend fun deleteStore(id: Long) = commit {
        d.rawQuery("SELECT uuid FROM prices WHERE store_id=?", arrayOf("$id")).mapAll { it.getString(0) }.forEach { delete("prices", it) }
        d.rawQuery("SELECT id, uuid FROM cart_sessions WHERE store_id=?", arrayOf("$id")).mapAll { it.getLong(0) to it.getString(1) }.forEach { (sid, suuid) ->
            d.rawQuery("SELECT uuid FROM cart_lines WHERE session_id=?", arrayOf("$sid")).mapAll { it.getString(0) }.forEach { delete("cart_lines", it) }
            delete("cart_sessions", suuid)
        }
        delete("stores", uuidOf(d, "stores", id))
    }

    data class PriceSeen(val store: String, val price: Double, val seenAt: Long)

    /** Every store's last price for a barcode. */
    suspend fun pricesFor(barcode: String): List<PriceSeen> = read { d ->
        d.rawQuery("SELECT s.name, p.price, p.seen_at FROM prices p JOIN stores s ON s.id = p.store_id WHERE p.barcode=? ORDER BY p.seen_at DESC", arrayOf(barcode))
            .mapAll { PriceSeen(it.getString(0), it.getDouble(1), it.getLong(2)) }
    }

    /** Cached products whose name or brand contains [query]. */
    suspend fun searchProducts(query: String, limit: Int = 20): List<Product> = read { d ->
        d.rawQuery(
            "SELECT barcode, name, brand, quantity_text, source, category FROM products WHERE name LIKE ? OR brand LIKE ? ORDER BY name LIMIT ?",
            arrayOf("%$query%", "%$query%", "$limit"),
        ).mapAll { Product(it.getString(0), it.getString(1), it.getStringOrNull(2), it.getStringOrNull(3), it.getString(4), it.getStringOrNull(5)) }
    }

    suspend fun lastPrice(storeId: Long, barcode: String): Double? = read { d ->
        d.rawQuery("SELECT price FROM prices WHERE store_id=? AND barcode=?", arrayOf("$storeId", barcode)).firstOrNull { it.getDouble(0) }
    }

    /** Whether this barcode was taxable the last time it was bought at this store; null when it never was bought there. */
    suspend fun lastTaxable(storeId: Long, barcode: String): Boolean? = read { d ->
        d.rawQuery(
            "SELECT l.taxable FROM cart_lines l JOIN cart_sessions s ON s.id = l.session_id WHERE s.store_id=? AND l.barcode=? AND s.finished_at IS NOT NULL ORDER BY s.finished_at DESC LIMIT 1",
            arrayOf("$storeId", barcode),
        ).firstOrNull { it.getInt(0) == 1 }
    }

    // ---------- Cart (the live cart is local to the shopping phone; finished trips are synced) ----------

    fun openSession(storeId: Long): Flow<CartSession?> = watch(T_CART) { d -> d.openSessionNow(storeId) }

    private fun SQLiteDatabase.openSessionNow(storeId: Long): CartSession? =
        rawQuery(
            "SELECT id, store_id, started_at, finished_at FROM cart_sessions WHERE store_id=? AND finished_at IS NULL ORDER BY id DESC LIMIT 1",
            arrayOf("$storeId"),
        ).firstOrNull { it.toSession() }

    suspend fun startSession(storeId: Long): Long = write(T_CART) { d ->
        d.openSessionNow(storeId)?.id ?: d.insertOrThrow("cart_sessions", null, cv("uuid" to Hlc.newId(), "store_id" to storeId, "started_at" to System.currentTimeMillis()))
    }

    fun cartLines(sessionId: Long): Flow<List<CartLine>> = watch(T_CART) { d -> d.cartLinesNow(sessionId) }

    private fun SQLiteDatabase.cartLinesNow(sessionId: Long): List<CartLine> =
        rawQuery(
            "SELECT id, session_id, barcode, name, unit_price, qty, taxable FROM cart_lines WHERE session_id=? ORDER BY id DESC",
            arrayOf("$sessionId"),
        ).mapAll { CartLine(it.getLong(0), it.getLong(1), it.getStringOrNull(2), it.getString(3), it.getDouble(4), it.getDouble(5), it.getInt(6) == 1) }

    /** Limits a cart-line statement to trips that are still open, checked in the same transaction as the write. */
    private val inOpenSession = "session_id IN (SELECT id FROM cart_sessions WHERE finished_at IS NULL)"

    /**
     * Adds a line, or bumps the quantity when the same barcode is already in the cart at the same price and tax
     * treatment. Returns 0 and writes nothing when the trip has been finished or removed in the meantime: a finished
     * trip is published to the household, and a line slipped in afterwards would exist on this phone only.
     */
    suspend fun addCartLine(line: CartLine): Long = write(T_CART) { d ->
        d.openSessionById(line.sessionId) ?: return@write 0L
        val same = line.barcode?.let { bc ->
            d.rawQuery(
                "SELECT id FROM cart_lines WHERE session_id=? AND barcode=? AND unit_price=? AND taxable=? LIMIT 1",
                arrayOf("${line.sessionId}", bc, "${line.unitPrice}", if (line.taxable) "1" else "0"),
            ).firstOrNull { it.getLong(0) }
        }
        if (same != null) {
            d.execSQL("UPDATE cart_lines SET qty = qty + ? WHERE id = ?", arrayOf<Any>(line.qty, same))
            same
        } else {
            d.insertOrThrow(
                "cart_lines", null,
                cv(
                    "uuid" to Hlc.newId(), "session_id" to line.sessionId, "barcode" to line.barcode, "name" to line.name.trim(),
                    "unit_price" to line.unitPrice, "qty" to line.qty, "taxable" to if (line.taxable) 1 else 0,
                ),
            )
        }
    }

    suspend fun updateCartLine(line: CartLine) = write(T_CART) { d ->
        d.update(
            "cart_lines",
            cv("name" to line.name.trim(), "unit_price" to line.unitPrice, "qty" to line.qty, "taxable" to if (line.taxable) 1 else 0),
            "id=? AND $inOpenSession", arrayOf("${line.id}"),
        )
    }

    /** Adds [delta] to the stored quantity (not to a copy a screen is holding) and removes the line when nothing is left. */
    suspend fun changeCartLineQty(id: Long, delta: Double) = write(T_CART) { d ->
        d.execSQL("UPDATE cart_lines SET qty = qty + ? WHERE id = ? AND $inOpenSession", arrayOf<Any>(delta, id))
        d.delete("cart_lines", "id=? AND qty <= 0 AND $inOpenSession", arrayOf("$id"))
    }

    suspend fun deleteCartLine(id: Long) = write(T_CART) { d -> d.delete("cart_lines", "id=? AND $inOpenSession", arrayOf("$id")) }

    suspend fun clearCart(sessionId: Long) = write(T_CART) { d -> d.delete("cart_lines", "session_id=? AND $inOpenSession", arrayOf("$sessionId")) }

    /** Closes the trip, remembers each barcode's price at this store, and publishes the trip to the household. */
    suspend fun finishSession(session: CartSession) = commit { d.openSessionById(session.id)?.let { finish(it) } }

    /** The trip as stored, if it is still open. Callers hold a copy from a screen; the store may have been merged away since. */
    private fun SQLiteDatabase.openSessionById(id: Long): CartSession? =
        rawQuery("SELECT id, store_id, started_at, finished_at FROM cart_sessions WHERE id=? AND finished_at IS NULL", arrayOf("$id")).firstOrNull { it.toSession() }

    private fun Tx.finish(session: CartSession) {
        val now = System.currentTimeMillis()
        val storeUuid = uuidOf(d, "stores", session.storeId)
        val sessionUuid = uuidOf(d, "cart_sessions", session.id)
        // The rate is recorded with the trip, so changing the store's rate later doesn't rewrite old totals.
        val taxRate = d.rawQuery("SELECT tax_rate FROM stores WHERE id=?", arrayOf("${session.storeId}")).firstOrNull { it.getDouble(0) } ?: 0.0
        set("cart_sessions", sessionUuid, mapOf("store" to storeUuid, "started_at" to session.startedAt, "finished_at" to now, "tax_rate" to taxRate))
        for (line in d.cartLinesNow(session.id)) {
            set(
                "cart_lines", uuidOf(d, "cart_lines", line.id),
                mapOf("session" to sessionUuid, "barcode" to line.barcode, "name" to line.name, "unit_price" to line.unitPrice, "qty" to line.qty, "taxable" to if (line.taxable) 1 else 0),
            )
            val bc = line.barcode ?: continue
            set("prices", "price:$storeUuid:$bc", mapOf("store" to storeUuid, "barcode" to bc, "price" to line.unitPrice, "seen_at" to now))
        }
    }

    suspend fun deleteSession(id: Long) = commit {
        val uuid = uuidOf(d, "cart_sessions", id)
        d.rawQuery("SELECT uuid FROM cart_lines WHERE session_id=?", arrayOf("$id")).mapAll { it.getString(0) }.forEach { delete("cart_lines", it) }
        delete("cart_sessions", uuid)
    }

    fun pastTrips(): Flow<List<TripSummary>> = watch(T_CART, T_STORES) { d ->
        d.rawQuery(
            // Trips finished before the rate was recorded fall back to the store's current rate.
            """SELECT s.id, s.store_id, s.started_at, s.finished_at, st.name, COALESCE(s.tax_rate, st.tax_rate)
               FROM cart_sessions s JOIN stores st ON st.id = s.store_id
               WHERE s.finished_at IS NOT NULL ORDER BY s.finished_at DESC LIMIT 50""",
            null,
        ).mapAll { c ->
            val session = c.toSession()
            val lines = d.cartLinesNow(session.id)
            TripSummary(session, c.getString(4), CartTotals.of(lines, c.getDouble(5)).total, lines.size)
        }
    }

    suspend fun tripLines(sessionId: Long): List<CartLine> = read { d -> d.cartLinesNow(sessionId) }

    // ---------- Shopping list ----------

    private fun SQLiteDatabase.shoppingNow(): List<ShoppingItem> =
        rawQuery("SELECT id, name, quantity_text, barcode, checked, created_at FROM shopping_list ORDER BY checked, LOWER(name)", null).mapAll {
            ShoppingItem(it.getLong(0), it.getString(1), it.getString(2), it.getStringOrNull(3), it.getInt(4) == 1, it.getLong(5))
        }

    fun shoppingList(): Flow<List<ShoppingItem>> = watch(T_LIST) { it.shoppingNow() }

    suspend fun shoppingListNow(): List<ShoppingItem> = read { it.shoppingNow() }

    /** Adds to the list unless an unchecked entry with the same name is already there. */
    suspend fun addToShoppingList(name: String, quantityText: String = "", barcode: String? = null) = commit {
        val trimmed = name.trim()
        val existing = d.rawQuery("SELECT id FROM shopping_list WHERE LOWER(name)=LOWER(?) AND checked=0 LIMIT 1", arrayOf(trimmed)).firstOrNull { it.getLong(0) }
        if (existing == null) {
            set("shopping_list", Hlc.newId(), mapOf("name" to trimmed, "quantity_text" to quantityText.trim(), "barcode" to barcode, "checked" to 0, "created_at" to System.currentTimeMillis()))
        }
    }

    /** Writes only the fields that are passed, so renaming an entry can't undo a tick another phone just made. */
    suspend fun patchShoppingItem(id: Long, name: String? = null, quantityText: String? = null, checked: Boolean? = null) = commit {
        val fields = buildMap<String, Any?> {
            if (name != null) put("name", name.trim())
            if (quantityText != null) put("quantity_text", quantityText.trim())
            if (checked != null) put("checked", if (checked) 1 else 0)
        }
        if (fields.isNotEmpty()) set("shopping_list", uuidOf(d, "shopping_list", id), fields)
    }

    suspend fun setChecked(id: Long, checked: Boolean) = commit { set("shopping_list", uuidOf(d, "shopping_list", id), mapOf("checked" to if (checked) 1 else 0)) }

    suspend fun deleteShoppingItem(id: Long) = commit { delete("shopping_list", uuidOf(d, "shopping_list", id)) }

    suspend fun clearChecked() = commit {
        d.rawQuery("SELECT uuid FROM shopping_list WHERE checked=1", null).mapAll { it.getString(0) }.forEach { delete("shopping_list", it) }
    }

    /**
     * Ticks the first unchecked list entry matching a scanned product, by barcode first, then by a name containment
     * either way ("Milk" matches "Whole Milk 2L"). Returns the ticked entry.
     */
    suspend fun tickMatching(barcode: String?, name: String): ShoppingItem? {
        var hit: ShoppingItem? = null
        commit {
            val open = d.shoppingNow().filter { !it.checked }
            val lower = name.lowercase()
            hit = open.firstOrNull { barcode != null && it.barcode == barcode }
                ?: open.filter { it.name.length >= 3 }.firstOrNull { lower.contains(it.name.lowercase()) || it.name.lowercase().contains(lower) }
            hit?.let { set("shopping_list", uuidOf(d, "shopping_list", it.id), mapOf("checked" to 1, "barcode" to (it.barcode ?: barcode))) }
        }
        return hit
    }

    // ---------- Recipes and chat ----------

    private fun SQLiteDatabase.recipesNow(): List<Recipe> =
        rawQuery("SELECT id, title, body, created_at, prompt, rating, photo FROM recipes ORDER BY created_at DESC", null).mapAll {
            Recipe(it.getLong(0), it.getString(1), it.getString(2), it.getLong(3), it.getString(4), it.getInt(5), it.getStringOrNull(6))
        }

    fun recipes(): Flow<List<Recipe>> = watch(T_RECIPES) { it.recipesNow() }

    suspend fun recipesNow(): List<Recipe> = read { it.recipesNow() }

    suspend fun saveRecipe(title: String, body: String, prompt: String, rating: Int = 0): Long {
        val uuid = Hlc.newId()
        commit { set("recipes", uuid, mapOf("title" to title.trim(), "body" to body, "prompt" to prompt, "created_at" to System.currentTimeMillis(), "rating" to rating.coerceIn(0, 5))) }
        return read { localIdOf(it, "recipes", uuid) ?: 0L }
    }

    suspend fun setRecipeRating(id: Long, rating: Int) = commit { set("recipes", uuidOf(d, "recipes", id), mapOf("rating" to rating.coerceIn(0, 5))) }

    /** Stores [jpeg] (already resized) as the recipe's photo, or removes the photo when null; replicates to the household. */
    suspend fun setRecipePhoto(id: Long, jpeg: ByteArray?) = commit {
        set("recipes", uuidOf(d, "recipes", id), mapOf(PHOTO_FIELD to jpeg?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }))
    }

    fun photoFile(recipe: Recipe): java.io.File? = recipe.photo?.let { photoNamed(it) }?.takeIf { it.exists() }

    suspend fun deleteRecipe(id: Long) = commit { delete("recipes", uuidOf(d, "recipes", id)) }

    fun chat(): Flow<List<ChatMessage>> = watch(T_CHAT) { d -> d.chatNow() }

    private fun SQLiteDatabase.chatNow(): List<ChatMessage> =
        rawQuery("SELECT id, role, text, created_at FROM chat_messages ORDER BY id", null).mapAll {
            ChatMessage(it.getLong(0), it.getString(1), it.getString(2), it.getLong(3))
        }

    suspend fun chatNow(): List<ChatMessage> = read { it.chatNow() }

    suspend fun appendChat(role: String, text: String): Long = write(T_CHAT) { d ->
        d.insertOrThrow("chat_messages", null, cv("role" to role, "text" to text, "created_at" to System.currentTimeMillis()))
    }

    suspend fun updateChat(id: Long, text: String) = write(T_CHAT) { d -> d.update("chat_messages", cv("text" to text), "id=?", arrayOf("$id")) }

    suspend fun deleteChat(id: Long) = write(T_CHAT) { d -> d.delete("chat_messages", "id=?", arrayOf("$id")) }

    suspend fun clearChat() = write(T_CHAT) { d -> d.delete("chat_messages", null, null) }

    /**
     * Everything, including the replication log and the recipe photo files. Used by the settings "delete all data"
     * action. Returns false when a photo file could not be removed.
     */
    suspend fun wipe(): Boolean {
        write(*ALL_TABLES) { d ->
            listOf("chat_messages", "recipes", "shopping_list", "cart_lines", "cart_sessions", "prices", "stores", "products", "items", "locations", "ops", "clocks", "tombstones", "baselines", "peers").forEach {
                d.delete(it, null, null)
            }
            keepSeqFloor()
            PantryDb.DEFAULT_LOCATIONS.forEachIndexed { index, name ->
                d.insertOrThrow("locations", null, cv("uuid" to Hlc.newId(), "name" to name, "sort_order" to index))
            }
            d.insertOrThrow("stores", null, cv("uuid" to Hlc.newId(), "name" to PantryDb.DEFAULT_STORE, "tax_rate" to 0.0))
        }
        return withContext(Dispatchers.IO) { photosDir.listFiles().orEmpty().map { it.delete() }.all { it } }
    }

    // ---------- Helpers ----------

    private fun Cursor.toItem(offset: Int = 0) = Item(
        id = getLong(offset), name = getString(offset + 1), barcode = getStringOrNull(offset + 2), brand = getStringOrNull(offset + 3),
        quantity = getDouble(offset + 4), unit = getString(offset + 5), size = getString(offset + 6), locationId = getLong(offset + 7),
        expiresOn = if (isNull(offset + 8)) null else getLong(offset + 8), notes = getString(offset + 9),
        lowThreshold = if (isNull(offset + 10)) null else getDouble(offset + 10), addedAt = getLong(offset + 11), updatedAt = getLong(offset + 12),
    )

    private fun Cursor.toSession() = CartSession(getLong(0), getLong(1), getLong(2), if (isNull(3)) null else getLong(3))

    private fun Cursor.getStringOrNull(index: Int): String? = if (isNull(index)) null else getString(index)

    private inline fun <T> Cursor.mapAll(map: (Cursor) -> T): List<T> = use { c ->
        buildList { while (c.moveToNext()) add(map(c)) }
    }

    private inline fun <T> Cursor.firstOrNull(map: (Cursor) -> T): T? = use { c -> if (c.moveToFirst()) map(c) else null }

    private inline fun <T> Cursor.single(map: (Cursor) -> T): T = use { c -> c.moveToFirst(); map(c) }

    private fun cv(vararg pairs: Pair<String, Any?>) = ContentValues().apply {
        for ((key, value) in pairs) putValue(this, key, value)
    }

    private companion object {
        const val T_LOCATIONS = "locations"
        const val T_ITEMS = "items"
        const val T_PRODUCTS = "products"
        const val T_STORES = "stores"
        const val T_PRICES = "prices"
        const val T_CART = "cart"
        const val T_LIST = "shopping_list"
        const val T_RECIPES = "recipes"
        const val T_CHAT = "chat"
        const val T_PEERS = "peers"
        val ALL_TABLES = arrayOf(T_LOCATIONS, T_ITEMS, T_PRODUCTS, T_STORES, T_PRICES, T_CART, T_LIST, T_RECIPES, T_CHAT, T_PEERS)
        const val ITEM_COLS = "id, name, barcode, brand, quantity, unit, size, location_id, expires_on, notes, low_threshold, added_at, updated_at"
        const val ITEM_COL_COUNT = 13
        /** Op field carrying a recipe photo as base64 JPEG; applied to a file, not a column. */
        const val PHOTO_FIELD = Merge.PHOTO_FIELD
        /** Marks a row hidden only because the row it belongs to is deleted. */
        const val ORPHAN = ""
        /** Fields every op that creates a row writes. A row whose log lacks any of them predates the log in part. */
        val CREATION = mapOf(
            "locations" to setOf("name", "sort_order"), "items" to setOf("name", "quantity", "location", "added_at"),
            "products" to setOf("barcode", "name"), "stores" to setOf("name", "tax_rate"), "prices" to setOf("store", "barcode", "price", "seen_at"),
            "cart_sessions" to setOf("store", "started_at", "finished_at"), "cart_lines" to setOf("session", "name", "unit_price", "qty"),
            "shopping_list" to setOf("name", "created_at"), "recipes" to setOf("title", "body", "created_at"),
        )
        /** Row ids allowed to become part of a file name: uuid-shaped, no separators or dots. */
        val SAFE_FILE_ROW = Regex("[A-Za-z0-9-]{1,64}")
        const val K_SEQ_FLOOR = "seq_floor"
        /** Columns that must stay integers even though JSON hands numbers back as doubles. */
        val INTEGER_COLUMNS = setOf("sort_order", "expires_on", "added_at", "updated_at", "seen_at", "started_at", "finished_at", "created_at", "checked", "taxable")
    }
}
