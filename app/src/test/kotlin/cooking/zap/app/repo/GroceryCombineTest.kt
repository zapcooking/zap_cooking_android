package cooking.zap.app.repo

import cooking.zap.app.nostr.GroceryEvents.GroceryItem
import cooking.zap.app.nostr.GroceryEvents.GroceryList
import cooking.zap.app.relay.SilentRelays
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same cases as web's `combine.test.ts`, for what Android's lists hold. */
class GroceryCombineTest {
    private fun item(
        name: String,
        quantity: String = "",
        checked: Boolean = false,
        category: String = "other",
        recipe: String? = null,
        id: String = name,
    ) = GroceryItem(id, name, quantity, category, checked, recipe)

    private fun list(vararg items: GroceryItem, title: String = "Party", notes: String? = null, links: List<String> = emptyList()) =
        GroceryList("a", title, items.toList(), links, notes, 1, 10)

    /** Doing it again must change nothing. */
    private fun combine(base: GroceryList, mine: GroceryList, newer: GroceryList): GroceryCombine.Combined {
        val result = GroceryCombine.combine(base, mine, newer)
        assertEquals(result.list, GroceryCombine.combine(newer, result.list, newer).list)
        assertFalse(GroceryCombine.combine(base, result.list, result.list).changed)
        return result
    }

    @Test
    fun addsEditsAndRemovalsFromBoth_areKept() {
        val base = list(item("Milk"), item("Eggs", "6"), item("Tea"), item("Salt"))
        val mine = list(item("Milk", "2"), item("Eggs", "6"), item("Salt"), item("Rice"))
        val newer = list(item("Milk"), item("Eggs", "12"), item("Tea"), item("Bread"))
        val result = combine(base, mine, newer)
        assertEquals(
            listOf(item("Milk", "2"), item("Eggs", "12"), item("Bread"), item("Rice")),
            result.list.items,
        )
        assertTrue(result.kept.isEmpty())
        assertTrue(result.changed)
    }

    @Test
    fun nothingToSave_whenTheNewerOneHasItAll() {
        val base = list(item("Milk"))
        val newer = list(item("Milk"), item("Eggs")).copy(updatedAt = 99)
        val result = combine(base, list(item("Milk"), item("Eggs")), newer)
        assertFalse(result.changed)
        assertEquals(newer, result.list)
    }

    @Test
    fun onlyTheFieldsTheCookChanged_win() {
        val base = list(item("Milk", "1"))
        val mine = list(item("Milk", "1", category = "dairy"))
        val newer = list(item("Milk", "1").copy(name = "Oat milk", addedAt = 7))
        assertEquals(
            listOf(item("Milk", "1", category = "dairy").copy(name = "Oat milk", addedAt = 7)),
            combine(base, mine, newer).list.items,
        )
    }

    @Test
    fun theSameThingTypedOnBoth_staysAsTwoRows() {
        val mine = list(item("Milk", id = "1"))
        val newer = list(item("Milk", id = "2"))
        assertEquals(listOf("2", "1"), combine(list(), mine, newer).list.items.map { it.id })
    }

    @Test
    fun titleNotesAndLinks() {
        val base = list(title = "Party", notes = "n", links = listOf("x"))
        val mine = list(title = "Big party", notes = "n", links = listOf("x", "y"))
        val newer = list(title = "Party", notes = "other", links = listOf("x", "z"))
        val result = combine(base, mine, newer).list
        assertEquals("Big party", result.title)
        assertEquals("other", result.notes)
        assertEquals(listOf("x", "z", "y"), result.recipeLinks)
        assertEquals(null, combine(base, base.copy(notes = null), newer.copy(notes = "n")).list.notes)
    }

    // ---- ticks ----------------------------------------------------------------

    /** Whether it's ticked, after a tick and an amount changed here and there. */
    private fun tick(was: GroceryItem, mine: GroceryItem, newer: GroceryItem) =
        combine(list(was), list(mine), list(newer)).list.items.single().let { it.quantity to it.checked }

    @Test
    fun ticks() {
        val one = item("Milk", "1")
        val oneTicked = item("Milk", "1", checked = true)
        val two = item("Milk", "2")
        val twoTicked = item("Milk", "2", checked = true)
        assertEquals("ticked here", "1" to true, tick(one, oneTicked, one))
        assertEquals("ticked there", "1" to true, tick(one, one, oneTicked))
        assertEquals("ticked here, changed there", "2" to false, tick(one, oneTicked, two))
        assertEquals("ticked there, changed here", "2" to false, tick(one, two, oneTicked))
        assertEquals("ticked there at the new amount", "2" to true, tick(one, one, twoTicked))
        assertEquals("on both, the new amount is there", "2" to true, tick(one, oneTicked, twoTicked))
        assertEquals("ticked here at the amount changed here", "2" to true, tick(one, twoTicked, one))
        assertEquals("ticked before, changed there", "2" to true, tick(oneTicked, oneTicked, twoTicked))
        assertEquals("ticked before, changed here", "2" to true, tick(oneTicked, twoTicked, oneTicked))
        assertEquals("taken off here", "1" to false, tick(oneTicked, one, oneTicked))
        assertEquals("taken off there", "1" to false, tick(oneTicked, oneTicked, one))
    }

    // ---- removed on one, changed on the other -------------------------------------

    @Test
    fun removedHere_changedThere_isKeptAndNamed() {
        val was = item("Milk", "1", recipe = "r")
        for (changed in listOf(was.copy(name = "Oat milk"), was.copy(quantity = "2"), was.copy(recipeId = "s"))) {
            val result = combine(list(was), list(), list(changed))
            assertEquals(listOf(changed), result.list.items)
            assertEquals(listOf("Milk"), result.kept)
            assertFalse(result.changed)
        }
    }

    @Test
    fun removedThere_changedHere_comesBack() {
        val was = item("Milk", "1", recipe = "r")
        for (changed in listOf(was.copy(name = "Oat milk"), was.copy(quantity = "2"), was.copy(recipeId = "s"))) {
            assertEquals(listOf(changed), combine(list(was), list(changed), list()).list.items)
        }
    }

    @Test
    fun aTickOrACategoryAlone_isNotAChange() {
        val was = item("Milk", "1")
        for (changed in listOf(was.copy(checked = true), was.copy(category = "dairy"), was.copy(addedAt = 5))) {
            val here = combine(list(was), list(), list(changed))
            assertEquals(emptyList<GroceryItem>(), here.list.items)
            assertEquals(emptyList<String>(), here.kept)
            assertEquals(emptyList<GroceryItem>(), combine(list(was), list(changed), list()).list.items)
        }
    }

    // ---- what the newer version was built on ----------------------------------------

    @Test
    fun baseIsOurOwnSave_orOneWithAnItemOnlyOursHad() {
        val confirmed = list(item("Milk"))
        val sent = listOf(
            SentList(ListVersion(1, "one"), list(item("Milk"), item("Eggs"))),
            SentList(ListVersion(2, "two"), list(item("Milk"), item("Eggs"), item("Tea"))),
        )
        fun base(id: String, vararg items: GroceryItem) = GroceryCombine.baseFor(id, list(*items), confirmed, sent)
        assertEquals(sent[0].list, base("one"))
        assertEquals(sent[1].list, base("other", item("Tea")))
        assertEquals(sent[1].list, base("other", item("Eggs")))
        assertEquals(confirmed, base("other", item("Milk")))
    }

    @Test
    fun nothingKnown_everythingHereCountsAsTheCooks() {
        val newer = list(item("Oil"), title = "Other")
        val mine = list(item("Milk"))
        val base = GroceryCombine.baseFor("x", newer, null, emptyList())
        val result = GroceryCombine.combine(base, mine, newer).list
        assertEquals("Party", result.title)
        assertEquals(listOf("Oil", "Milk"), result.items.map { it.name })
    }

    // ---- what waits on the phone ------------------------------------------------------

    @Test
    fun unsentChanges_areTheSameWhenReadBack() {
        val mine = list(item("Milk", "2", checked = true, recipe = "r"), notes = "n", links = listOf("r"))
        val unsent = UnsentList(
            mine, list(item("Milk")), ListVersion(5, "v"),
            listOf(SentList(ListVersion(6, "w"), mine)), keptAfter = 4, keptItems = listOf("Milk"),
        )
        val new = UnsentList(list(), null, ListVersion.NONE, emptyList(), 0, emptyList())
        assertEquals(listOf(unsent, new), UnsentList.decode(UnsentList.encode(listOf(unsent, new))!!))
        assertEquals(null, UnsentList.encode(emptyList()))
        assertThrows(Exception::class.java) { UnsentList.decode("{}") }
    }

    // ---- relays that never answer --------------------------------------------------------

    @Test
    fun silentRelays_areSkippedOnlyAfterTryAgain() {
        val relays = SilentRelays()
        assertTrue(relays.goOn(true, emptyList(), false))
        assertFalse(relays.goOn(true, listOf("a"), false))
        assertFalse("a retry by itself", relays.goOn(true, listOf("a"), false))
        assertFalse("another one is quiet now", relays.goOn(true, listOf("a", "b"), true))
        assertFalse("too few answered", relays.goOn(false, listOf("a", "b"), true))
        assertFalse(relays.goOn(true, listOf("a", "b"), true))
        assertTrue(relays.goOn(true, listOf("a", "b"), true))
        assertEquals(setOf("a", "b"), relays.skipped())
        assertTrue("for good", relays.goOn(true, listOf("a"), false))
        relays.clear()
        assertFalse(relays.goOn(true, listOf("a"), false))
    }
}
