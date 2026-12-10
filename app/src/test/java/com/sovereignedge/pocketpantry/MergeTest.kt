package com.sovereignedge.pocketpantry

import com.sovereignedge.pocketpantry.data.Merge
import com.sovereignedge.pocketpantry.data.Op
import com.sovereignedge.pocketpantry.data.RowState
import com.sovereignedge.pocketpantry.data.SyncTable
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The merge rules on their own: what a row is once a set of ops is folded, whatever order they came in. */
class MergeTest {
    private val items = SyncTable.byName.getValue("items")
    private val recipes = SyncTable.byName.getValue("recipes")
    private var n = 0

    private fun op(time: Int, kind: String, fields: Map<String, Any?> = emptyMap(), table: String = "items", row: String = "r1") =
        Op("op-${++n}", "dev", n.toLong(), "%013d-0000-dev".format(time), table, row, kind, JSONObject().apply { fields.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } })

    private fun fold(vararg ops: Op, base: RowState? = null) = Merge.fold(items, "r1", base, ops.toList())

    private fun sum(state: RowState) = (state.values["quantity"] as Number).toDouble()

    @Test
    fun aDeleteLosesToALaterSetAndTheEarlierFieldsComeBack() {
        val created = op(1, Op.SET, mapOf("name" to "Milk", "quantity" to 2.0, "location" to "loc"))
        val deleted = op(5, Op.DELETE)
        val renamed = op(9, Op.SET, mapOf("name" to "Oat milk"))
        for (order in listOf(listOf(created, deleted, renamed), listOf(renamed, deleted, created), listOf(deleted, renamed, created))) {
            val state = Merge.fold(items, "r1", null, order)
            assertTrue(state.alive)
            assertEquals("Oat milk", state.values["name"])
            assertEquals("loc", state.values["location"])
            assertEquals(2.0, sum(state), 1e-9)
        }
    }

    @Test
    fun aDeleteNewerThanEverySetHidesTheRow() {
        val state = fold(op(9, Op.DELETE), op(1, Op.SET, mapOf("name" to "Milk")), op(3, Op.SET, mapOf("notes" to "x")))
        assertFalse(state.alive)
        assertEquals("Milk", state.values["name"])
    }

    @Test
    fun deltasThatCrossZeroAddUpTheSameInEitherOrder() {
        val created = op(1, Op.SET, mapOf("name" to "Eggs", "quantity" to 1.0))
        val minus = op(2, Op.DELTA, mapOf("quantity" to -3.0))
        val plus = op(3, Op.DELTA, mapOf("quantity" to 2.0))
        val a = fold(created, minus, plus)
        n = 0
        val b = Merge.fold(items, "r1", null, listOf(plus, created, minus))
        assertEquals(0.0, sum(a), 1e-9)
        assertEquals(sum(a), sum(b), 1e-9)
        assertTrue("quantity" in a.counted)
    }

    @Test
    fun aDeltaMadeBeforeALaterSetOfTheSameFieldIsAlreadyCounted() {
        val state = fold(
            op(1, Op.SET, mapOf("quantity" to 4.0)),
            op(5, Op.SET, mapOf("quantity" to 6.0)),
            op(3, Op.DELTA, mapOf("quantity" to -1.0)),
            op(7, Op.DELTA, mapOf("quantity" to -1.0)),
        )
        assertEquals(5.0, sum(state), 1e-9)
    }

    @Test
    fun opsFoldOntoABaselineOfARowThatPredatesTheLog() {
        val base = RowState().apply {
            existed = true
            values["name"] = "Rice"
            values["quantity"] = 3.0
        }
        val state = fold(op(2, Op.DELTA, mapOf("quantity" to -1.0)), op(3, Op.SET, mapOf("notes" to "brown")), base = RowState.fromJson(base.toJson()))
        assertTrue(state.alive)
        assertEquals("Rice", state.values["name"])
        assertEquals(2.0, sum(state), 1e-9)
        assertFalse("name" in state.clocks)
        // Such a row has no set to outlive a delete, so a delete hides it.
        assertFalse(fold(op(4, Op.DELETE), base = RowState.fromJson(base.toJson())).alive)
    }

    @Test
    fun deltasAloneDoNotMakeARow() {
        val state = fold(op(2, Op.DELTA, mapOf("quantity" to 1.0)))
        assertFalse(state.known)
        assertFalse(state.alive)
    }

    @Test
    fun theNewestDeleteKeepsItsMergeTarget() {
        val state = fold(op(2, Op.DELETE, mapOf(Merge.INTO_FIELD to "survivor")), op(1, Op.DELETE))
        assertEquals("survivor", state.into)
        assertNull(RowState.fromJson(RowState().toJson()).into)
        assertEquals("survivor", RowState.fromJson(state.toJson()).into)
    }

    @Test
    fun eachPhotoOpGetsAFileNameOfItsOwnAndUnsafeNamesAreRefused() {
        val first = op(1, Op.SET, mapOf("title" to "Soup", Merge.PHOTO_FIELD to "AAAA"), table = "recipes")
        val second = op(2, Op.SET, mapOf(Merge.PHOTO_FIELD to "BBBB"), table = "recipes")
        val one = Merge.fold(recipes, "r1", null, listOf(first))
        val two = Merge.fold(recipes, "r1", null, listOf(second, first))
        assertEquals(first.id, one.photoOp)
        assertEquals(second.id, two.photoOp)
        assertTrue(one.values["photo"] != two.values["photo"])
        assertTrue(Merge.safePhotoName(two.values["photo"] as String))
        val removed = Merge.fold(recipes, "r1", null, listOf(first, second, op(3, Op.SET, mapOf(Merge.PHOTO_FIELD to null), table = "recipes")))
        assertNull(removed.values["photo"])
        assertNull(removed.photoOp)
        val hostile = Merge.fold(recipes, "r1", null, listOf(first, op(4, Op.SET, mapOf("photo" to "../../databases/pantry.jpg"), table = "recipes")))
        assertEquals(one.values["photo"], hostile.values["photo"])
        assertFalse(Merge.safePhotoName("../x.jpg"))
    }
}
