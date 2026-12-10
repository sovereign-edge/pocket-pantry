package com.sovereignedge.pocketpantry

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sovereignedge.pocketpantry.data.CartLine
import com.sovereignedge.pocketpantry.data.Item
import com.sovereignedge.pocketpantry.data.Op
import com.sovereignedge.pocketpantry.data.Repo
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Two "phones" whose changes cross: both must end up with the same rows whichever change arrived first. */
@RunWith(AndroidJUnit4::class)
class MergeDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var a: Repo
    private lateinit var b: Repo

    @Before
    fun fresh() {
        for (name in listOf("merge-a.db", "merge-b.db")) context.deleteDatabase(name)
        for (dir in listOf("merge-photos-a", "merge-photos-b")) java.io.File(context.filesDir, dir).deleteRecursively()
        a = Repo(context, "device-a", "merge-a.db", "merge-photos-a")
        b = Repo(context, "device-b", "merge-b.db", "merge-photos-b")
    }

    private suspend fun exchange(from: Repo, to: Repo) {
        val cursors = to.cursors()
        var after = ""
        while (true) {
            val batch = from.opsMissingFrom(cursors, 50, after)
            if (batch.isEmpty()) break
            to.applyRemote(batch)
            after = batch.last().hlc
        }
    }

    private suspend fun both() {
        exchange(a, b)
        exchange(b, a)
    }

    /** B joins A's household and both hold A's defaults. */
    private suspend fun pair() {
        b.dropDefaultsForJoin()
        a.seedOpsForExistingState()
        both()
    }

    private suspend fun Repo.location(name: String) = locations().first().first { it.name == name }

    private fun item(name: String, qty: Double, locationId: Long) = Item(0, name, null, null, qty, "", "", locationId, null, "", null, 0, 0)

    private suspend fun Repo.view() = itemsNow().map { i -> listOf(i.name, i.brand, i.quantity, i.notes, locations().first().first { it.id == i.locationId }.name) }.sortedBy { it[0].toString() }

    @Test
    fun anEditAfterADeleteBringsTheWholeItemBackOnBothPhones() = runBlocking {
        pair()
        a.upsertItem(item("Milk", 4.0, a.location("Fridge").id).copy(notes = "semi"))
        both()
        // A deletes; B, which hasn't heard, renames it a moment later. A sees delete then edit, B edit then delete.
        a.deleteItem(a.itemsNow().single().id)
        Thread.sleep(5)
        b.upsertItem(b.itemsNow().single().copy(name = "Oat milk"))
        both()
        assertEquals(listOf(listOf<Any?>("Oat milk", null, 4.0, "semi", "Fridge")), a.view())
        assertEquals(a.view(), b.view())
    }

    @Test
    fun usingTheLastOneOnBothPhonesThenRestockingAgrees() = runBlocking {
        pair()
        a.upsertItem(item("Eggs", 1.0, a.location("Fridge").id))
        both()
        a.adjustQuantity(a.itemsNow().single().id, -1.0)
        b.adjustQuantity(b.itemsNow().single().id, -1.0)
        both()
        assertEquals(0.0, a.itemsNow().single().quantity, 1e-9)
        assertEquals(0.0, b.itemsNow().single().quantity, 1e-9)
        // Whoever restocks sees zero and adds two: two it is, everywhere.
        b.adjustQuantity(b.itemsNow().single().id, 2.0)
        both()
        assertEquals(2.0, a.itemsNow().single().quantity, 1e-9)
        assertEquals(2.0, b.itemsNow().single().quantity, 1e-9)
        // Taking more than there is stops at zero, and what is added next counts in full.
        a.adjustQuantity(a.itemsNow().single().id, -5.0)
        a.adjustQuantity(a.itemsNow().single().id, 3.0)
        both()
        assertEquals(3.0, a.itemsNow().single().quantity, 1e-9)
        assertEquals(3.0, b.itemsNow().single().quantity, 1e-9)
    }

    @Test
    fun anItemAddedToALocationThatWasDeletedGoesWithItInEitherOrder() = runBlocking {
        pair()
        a.deleteLocation(a.location("Counter").id)
        Thread.sleep(5)
        b.upsertItem(item("Bananas", 6.0, b.location("Counter").id))
        both()
        for (repo in listOf(a, b)) {
            assertEquals(listOf("Freezer", "Fridge", "Pantry"), repo.locations().first().map { it.name }.sorted())
            assertTrue(repo.itemsNow().isEmpty())
        }
        // The other way round: the item first, then the delete of its location.
        b.upsertItem(item("Bread", 1.0, b.location("Pantry").id))
        Thread.sleep(5)
        a.deleteLocation(a.location("Pantry").id)
        both()
        for (repo in listOf(a, b)) {
            assertEquals(listOf("Freezer", "Fridge"), repo.locations().first().map { it.name }.sorted())
            assertTrue(repo.itemsNow().isEmpty())
        }
    }

    @Test
    fun anItemFiledUnderADuplicateLocationFollowsTheMerge() = runBlocking {
        a.seedOpsForExistingState()
        b.seedOpsForExistingState()
        both()
        assertEquals(8, a.locations().first().size)
        // A merges the duplicates; B, not knowing yet, files one item under each of its two fridges.
        a.mergeDuplicates()
        Thread.sleep(5)
        b.locations().first().filter { it.name == "Fridge" }.forEachIndexed { i, fridge -> b.upsertItem(item("Jar $i", 1.0, fridge.id)) }
        both()
        for (repo in listOf(a, b)) {
            assertEquals(listOf("Counter", "Freezer", "Fridge", "Pantry"), repo.locations().first().map { it.name }.sorted())
            assertEquals(listOf(listOf<Any?>("Jar 0", null, 1.0, "", "Fridge"), listOf<Any?>("Jar 1", null, 1.0, "", "Fridge")), repo.view())
        }
    }

    @Test
    fun rowsThatOnlyHadSomeFieldsLoggedStillReachANewPhoneWhole() = runBlocking {
        val shelf = a.location("Pantry")
        a.upsertItem(item("Rice", 3.0, shelf.id).copy(notes = "brown"))
        // As after an upgrade from before the log, or after leaving a household: the data is there, its ops are not.
        a.clearSyncState()
        a.adjustQuantity(a.itemsNow().single().id, -1.0)
        a.renameLocation(shelf.id, "Larder")
        pair()
        assertEquals(listOf(listOf<Any?>("Rice", null, 2.0, "brown", "Larder")), b.view())
        assertEquals(a.view(), b.view())
        assertEquals(listOf("Counter", "Freezer", "Fridge", "Larder"), b.locations().first().map { it.name }.sorted())
        // Seeding again adds nothing.
        val before = a.opCount()
        a.seedOpsForExistingState()
        assertEquals(before, a.opCount())
    }

    @Test
    fun aPhotoChangeThatFailsLeavesThePhotoThatWasThere() = runBlocking {
        pair()
        val id = a.saveRecipe("Toast", "# Toast", "")
        a.setRecipePhoto(id, byteArrayOf(1, 2, 3))
        both()
        val shown = b.photoFile(b.recipesNow().single())
        assertNotNull(shown)
        // One batch from A: a new photo, then an op this phone cannot apply (a name may not be null).
        a.setRecipePhoto(id, byteArrayOf(4, 5, 6, 7))
        val photo = a.opsMissingFrom(b.cursors())
        val bad = Op("bad-op", "device-c", 1, photo.last().hlc + "z", "locations", "loc-x", Op.SET, JSONObject().put("name", JSONObject.NULL))
        assertTrue(runCatching { b.applyRemote(photo + bad) }.isFailure)
        assertEquals(shown, b.photoFile(b.recipesNow().single()))
        org.junit.Assert.assertArrayEquals(byteArrayOf(1, 2, 3), shown!!.readBytes())
        assertEquals(listOf(shown.name), b.photosDir.list().orEmpty().toList())
        // The same photo on its own goes through, and the old file is cleared away.
        b.applyRemote(photo)
        val now = b.photoFile(b.recipesNow().single())!!
        org.junit.Assert.assertArrayEquals(byteArrayOf(4, 5, 6, 7), now.readBytes())
        assertEquals(listOf(now.name), b.photosDir.list().orEmpty().toList())
        assertEquals(1, a.photosDir.list().orEmpty().size)
    }

    @Test
    fun aFinishedTripTakesNoMoreLinesAndCheckoutUsesTheStoredTrip() = runBlocking {
        a.seedOpsForExistingState()
        b.seedOpsForExistingState()
        both()
        // A cart is open at each of the two "My grocery store"s when they are merged into one.
        val sessions = a.stores().first().map { store -> a.openSession(store.id).first() ?: a.startSession(store.id).let { a.openSession(store.id).first()!! } }
        assertEquals(2, sessions.size)
        sessions.forEach { assertTrue(a.addCartLine(CartLine(0, it.id, "111", "Beans", 1.5, 2.0, false)) > 0) }
        assertEquals(1, a.mergeDuplicates().let { a.stores().first().size })
        val survivor = a.stores().first().single()
        // The screen still holds the trips as they were before the merge.
        for (stale in sessions) assertTrue(a.checkout(stale, stockInto = null))
        val trips = a.pastTrips().first()
        assertEquals(2, trips.size)
        assertTrue(trips.all { it.session.storeId == survivor.id && it.lineCount == 1 })
        // Finished: nothing can be added, changed or cleared any more.
        val done = sessions.first()
        val line = a.tripLines(done.id).single()
        assertEquals(0L, a.addCartLine(CartLine(0, done.id, "222", "Late", 1.0, 1.0, false)))
        a.updateCartLine(line.copy(name = "Changed", qty = 9.0))
        a.changeCartLineQty(line.id, -5.0)
        a.deleteCartLine(line.id)
        a.clearCart(done.id)
        assertEquals(listOf(line), a.tripLines(done.id))
        assertFalse(a.checkout(done, stockInto = null))
        both()
        assertEquals(2, b.pastTrips().first().size)
    }

    @Test
    fun mergingStoresThatBothPricedABarcodeKeepsTheNewerPrice() = runBlocking {
        a.seedOpsForExistingState()
        b.seedOpsForExistingState()
        both()
        // The same barcode bought at each of the two "My grocery store"s, at different prices.
        a.stores().first().forEachIndexed { i, store ->
            val session = a.startSession(store.id).let { a.openSession(store.id).first()!! }
            a.addCartLine(CartLine(0, session.id, "111", "Beans", 1.0 + i, 1.0, false))
            assertTrue(a.checkout(session, stockInto = null))
            Thread.sleep(5)
        }
        assertEquals(2, a.pricesFor("111").size)
        a.mergeDuplicates()
        both()
        b.mergeDuplicates()
        both()
        for (repo in listOf(a, b)) {
            assertEquals(1, repo.stores().first().size)
            assertEquals(listOf(2.0), repo.pricesFor("111").map { it.price })
            assertEquals(2, repo.pastTrips().first().size)
        }
    }

    @Test
    fun aMergeAndAPlainDeleteOfTheSameLocationAgreeInEitherOrder() = runBlocking {
        b.dropDefaultsForJoin()
        a.dropDefaultsForJoin()
        var n = 0
        fun op(time: Int, table: String, row: String, kind: String, fields: Map<String, Any?> = emptyMap()) =
            Op("crafted-${++n}", "device-c", n.toLong(), "%013d-0000-device-c".format(time), table, row, kind, JSONObject().apply { fields.forEach { (k, v) -> put(k, v) } })
        val setup = listOf(
            op(1, "locations", "loc-keep", Op.SET, mapOf("name" to "Keep", "sort_order" to 0)),
            op(2, "locations", "loc-dup", Op.SET, mapOf("name" to "Dup", "sort_order" to 1)),
            op(3, "items", "item-1", Op.SET, mapOf("name" to "Jam", "quantity" to 1.0, "location" to "loc-dup", "added_at" to 1)),
        )
        val plain = op(5, "locations", "loc-dup", Op.DELETE)
        val merge = op(6, "locations", "loc-dup", Op.DELETE, mapOf("into" to "loc-keep"))
        a.applyRemote(setup); a.applyRemote(listOf(plain)); a.applyRemote(listOf(merge))
        b.applyRemote(setup); b.applyRemote(listOf(merge)); b.applyRemote(listOf(plain))
        for (repo in listOf(a, b)) {
            assertEquals(listOf("Keep"), repo.locations().first().map { it.name })
            assertEquals(listOf(listOf<Any?>("Jam", null, 1.0, "", "Keep")), repo.view())
        }
        // Two stores with a price each for one barcode; one store is merged into the other, and on A the second
        // price only arrives after the merge. One price per store and barcode: the one seen last.
        val stores = listOf(
            op(10, "stores", "st-keep", Op.SET, mapOf("name" to "Shop", "tax_rate" to 0.0)),
            op(11, "stores", "st-dup", Op.SET, mapOf("name" to "Shop", "tax_rate" to 0.0)),
            op(12, "prices", "p-keep", Op.SET, mapOf("store" to "st-keep", "barcode" to "9", "price" to 1.0, "seen_at" to 10)),
        )
        val dupPrice = op(13, "prices", "p-dup", Op.SET, mapOf("store" to "st-dup", "barcode" to "9", "price" to 2.0, "seen_at" to 20))
        val storeMerge = op(14, "stores", "st-dup", Op.DELETE, mapOf("into" to "st-keep"))
        a.applyRemote(stores); a.applyRemote(listOf(storeMerge)); a.applyRemote(listOf(dupPrice))
        b.applyRemote(stores + dupPrice); b.applyRemote(listOf(storeMerge))
        for (repo in listOf(a, b)) {
            assertEquals(listOf("Shop"), repo.stores().first().map { it.name })
            assertEquals(listOf(2.0), repo.pricesFor("9").map { it.price })
        }
        // And when the plain delete is the newer one, the item goes on both.
        val later = op(9, "locations", "loc-dup", Op.DELETE)
        a.applyRemote(listOf(later)); b.applyRemote(listOf(later))
        for (repo in listOf(a, b)) assertTrue(repo.itemsNow().isEmpty())
    }
}
