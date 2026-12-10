package com.sovereignedge.pocketpantry.data

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * What a row is once its ops are folded together. Kept apart from the database so the merge rules can be tested
 * on their own: the same set of ops gives the same state whatever order they arrived in.
 */
class RowState {
    /** Op field -> value. References hold the other row's uuid; counters hold the running sum, which may be negative. */
    val values = HashMap<String, Any?>()
    /** Op field -> hlc of the `set` that last wrote it. */
    val clocks = HashMap<String, String>()
    /** Fields that deltas were added to; these are shown as zero when the sum is below zero. */
    val counted = HashSet<String>()
    /** The row was already in its table when its first op was recorded (data from before the log covered it). */
    var existed = false
    /** Hlc of the newest `delete`, if any. */
    var tomb: String? = null
    /** For a delete that folded this row into another one: the surviving row's uuid. */
    var into: String? = null
    /** Id of the op whose photo won; null when there is no photo or it predates the log. */
    var photoOp: String? = null

    /** False when nothing says the row was ever created or deleted (deltas alone don't make a row). */
    val known: Boolean get() = existed || tomb != null || clocks.isNotEmpty()

    /** A delete hides the row unless some field was set after it; the earlier values are kept for that case. */
    val alive: Boolean
        get() {
            val t = tomb ?: return existed || clocks.isNotEmpty()
            return clocks.values.any { it > t }
        }

    fun toJson(): JSONObject = JSONObject()
        .put("v", JSONObject().apply { values.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } })
        .put("c", JSONObject().apply { clocks.forEach { (k, v) -> put(k, v) } })
        .put("n", JSONArray(counted.toList()))
        .put("x", existed)
        .put("t", tomb ?: JSONObject.NULL)
        .put("i", into ?: JSONObject.NULL)
        .put("p", photoOp ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject) = RowState().apply {
            o.optJSONObject("v")?.let { v -> for (k in v.keys()) values[k] = v.get(k).takeUnless { it == JSONObject.NULL } }
            o.optJSONObject("c")?.let { c -> for (k in c.keys()) clocks[k] = c.getString(k) }
            o.optJSONArray("n")?.let { n -> for (i in 0 until n.length()) counted += n.getString(i) }
            existed = o.optBoolean("x", false)
            tomb = if (o.isNull("t")) null else o.getString("t")
            into = if (o.isNull("i")) null else o.getString("i")
            photoOp = if (o.isNull("p")) null else o.getString("p")
        }
    }
}

object Merge {
    /** Op field carrying a recipe photo as base64 JPEG; it becomes a file, and the `photo` field names that file. */
    const val PHOTO_FIELD = "photo_b64"
    /** Delete-op field naming the row this one was folded into, so rows that still point here can follow. */
    const val INTO_FIELD = "into"

    private val SAFE_NAME = Regex("[A-Za-z0-9-]{1,64}")

    /** Photo names are read back as file names and can arrive from other phones: exactly `<plain id>.jpg`. */
    fun safePhotoName(name: String): Boolean = name.endsWith(".jpg") && SAFE_NAME.matches(name.removeSuffix(".jpg"))

    /** A file name of its own for each photo op, so a new photo never overwrites the one a row still shows. */
    fun photoName(row: String, opId: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(opId.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
        return "$row-$hash.jpg"
    }

    /**
     * Folds [ops] onto [base] (or onto nothing) in hlc order.
     *
     * - `set`: each field is last-writer-wins by hlc. Sets are kept even when a newer delete hides the row.
     * - `delta`: added to the field, unless a later `set` of that field already replaced the number it was made
     *   against. The sum is not clamped here, so the result doesn't depend on which delta arrived first.
     * - `delete`: remembers the newest delete; see [RowState.alive].
     */
    fun fold(table: SyncTable, row: String, base: RowState?, ops: List<Op>): RowState {
        val state = base ?: RowState()
        for (op in ops.sortedWith(compareBy<Op>({ it.hlc }, { it.id }))) apply(table, row, state, op)
        return state
    }

    private fun apply(table: SyncTable, row: String, state: RowState, op: Op) {
        when (op.kind) {
            Op.DELETE -> {
                val tomb = state.tomb
                if (tomb == null || op.hlc > tomb) {
                    state.tomb = op.hlc
                    state.into = op.fields.optString(INTO_FIELD).ifEmpty { null }
                }
            }
            Op.DELTA -> {
                val field = op.fields.keys().asSequence().firstOrNull() ?: return
                if (field !in table.columns) return
                val amount = op.fields.optDouble(field)
                if (amount.isNaN() || amount.isInfinite()) return
                val clock = state.clocks[field]
                if (clock != null && op.hlc < clock) return
                val current = (state.values[field] ?: table.defaults[field]) as? Number
                state.values[field] = (current?.toDouble() ?: 0.0) + amount
                state.counted += field
            }
            Op.SET -> for (field in op.fields.keys()) {
                val clock = state.clocks[field]
                if (clock != null && clock >= op.hlc) continue
                val raw = op.fields.get(field).takeUnless { it == JSONObject.NULL }
                when {
                    field == PHOTO_FIELD -> {
                        if (table.name != "recipes") continue
                        val has = raw is String && raw.isNotEmpty()
                        val photoClock = state.clocks["photo"]
                        if (photoClock == null || photoClock < op.hlc) {
                            state.values["photo"] = if (has) photoName(row, op.id) else null
                            state.photoOp = if (has) op.id else null
                            state.clocks["photo"] = op.hlc
                        }
                    }
                    field in table.refs -> if (raw is String) state.values[field] = raw else continue
                    field in table.columns -> {
                        if (table.name == "recipes" && field == "photo") {
                            if (raw != null && !safePhotoName(raw.toString())) continue
                            state.photoOp = null
                        }
                        state.values[field] = raw
                        state.counted -= field
                    }
                    else -> continue
                }
                state.clocks[field] = op.hlc
            }
        }
    }
}
