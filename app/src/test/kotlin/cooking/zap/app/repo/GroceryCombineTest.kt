package cooking.zap.app.repo

import cooking.zap.app.nostr.GroceryEvents.GroceryItem
import cooking.zap.app.nostr.GroceryEvents.GroceryList
import cooking.zap.app.relay.SilentRelays
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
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

    // ---- fields web saved that this app doesn't know ------------------------------------

    private fun fields(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject
    private fun GroceryItem.with(json: String) = copy(extras = fields(json))
    private fun GroceryList.with(json: String) = copy(extras = fields(json))

    private val flour = item("Flour", "2 cups", recipe = "r")
        .with("""{"origin":"recipe","sources":[{"recipeId":"r","quantity":"2 cups"}],"unit":"cup","normalizedName":"flour","future":1}""")
    private val moreFlour = flour.copy(quantity = "3 cups")
        .with("""{"origin":"recipe","sources":[{"recipeId":"r","quantity":"3 cups"}],"unit":"cup","normalizedName":"flour","future":2,"pantryOverride":true}""")

    /** The list as the cook leaves it after editing Flour here, as the app does it. */
    private fun edited(change: GroceryItem.() -> GroceryItem) = GroceryMutations.editItem(list(flour), flour.change())

    @Test
    fun unknownFields_comeFromTheNewerVersion() {
        val base = list(flour).with("""{"sourceWeekId":"w1","future":{"a":1}}""")
        val mine = base.copy(items = base.items.map { it.copy(checked = true) } + item("Tea"))
        val newer = list(flour.with("""{"future":[2]}"""), item("Oil").with("""{"x":1}""")).with("""{"sourceWeekId":"w2","other":null}""")
        val result = combine(base, mine, newer).list
        assertEquals(newer.extras, result.extras)
        assertEquals(newer.items.map { it.extras } + item("Tea").extras, result.items.map { it.extras })
        assertTrue(result.items.first().checked)
    }

    @Test
    fun onlyUnknownFieldsChangedThere_nothingToSave() {
        val base = list(flour)
        val newer = list(moreFlour.copy(quantity = flour.quantity)).with("""{"future":1}""")
        val result = combine(base, base, newer)
        assertFalse(result.changed)
        assertEquals(newer, result.list)
    }

    /** Web would add the amount up from its recipes again, over what the cook typed. */
    @Test
    fun nameOrAmountEditedHere_staysTheCooks_andKeepsTheOtherFields() {
        val cooks = fields("""{"origin":"manual","future":2,"pantryOverride":true}""")
        val amount = combine(list(flour), edited { copy(quantity = "1 bag") }, list(moreFlour)).list.items.single()
        assertEquals(moreFlour.copy(quantity = "1 bag", extras = cooks), amount)
        val name = combine(list(flour), edited { copy(name = "Rye") }, list(moreFlour)).list.items.single()
        assertEquals(moreFlour.copy(name = "Rye", extras = cooks), name)
    }

    @Test
    fun tickOrCategoryChangedHere_keepsItsRecipes() {
        val mine = GroceryMutations.setChecked(edited { copy(category = "pantry") }, "Flour", true)
        val same = flour.with("""{"origin":"recipe","sources":[],"future":2}""")
        assertEquals(same.copy(category = "pantry", checked = true), combine(list(flour), mine, list(same)).list.items.single())
    }

    @Test
    fun editedThere_tickedHere_staysTheirs() {
        val theirs = GroceryMutations.editItem(list(flour), flour.copy(name = "Rye"))
        val mine = list(flour.copy(checked = true))
        assertEquals(theirs.items.single().copy(checked = true), combine(list(flour), mine, theirs).list.items.single())
    }

    /** A rename in this app drops `unit`. The text still says cups, so the tick stands. */
    @Test
    fun unitIsNotCompared() {
        val noUnit = flour.copy(extras = JsonObject(flour.extras - "unit"))
        val ticked = flour.copy(checked = true)
        assertTrue(combine(list(flour), list(ticked), list(noUnit)).list.items.single().checked)
        assertTrue(combine(list(flour), list(noUnit), list(ticked)).list.items.single().checked)
        val result = combine(list(flour), list(), list(noUnit))
        assertEquals("not a change, so it stays removed", emptyList<GroceryItem>(), result.list.items)
        assertTrue(result.kept.isEmpty())
        assertEquals(emptyList<GroceryItem>(), combine(list(flour), list(noUnit), list()).list.items)
    }

    @Test
    fun editedHere_removedThere_comesBackWithItsFields() {
        val mine = edited { copy(quantity = "1 bag") }
        assertEquals(mine.items, combine(list(flour), mine, list()).list.items)
    }

    // ---- what the newer version was built on ----------------------------------------

    private val milk = list(item("Milk"))
    private val eggs = list(item("Milk"), item("Eggs"))
    private val tea = list(item("Milk"), item("Eggs"), item("Tea"))
    private val bread = list(item("Milk"), item("Eggs"), item("Bread"))

    /** Saves sent one after the other, with [confirmed] the same throughout. */
    private fun send(confirmed: GroceryList?, vararg saves: GroceryList) =
        saves.foldIndexed(emptyList<SentList>()) { i, sent, save ->
            sent + GroceryCombine.sentList(ListVersion(i + 1L, "save${i + 1}"), save, confirmed, sent)
        }

    private fun result(
        newer: GroceryList,
        mine: GroceryList,
        confirmed: GroceryList,
        sent: List<SentList>,
        id: String = "elsewhere",
    ) = combine(GroceryCombine.baseFor(id, newer, confirmed, sent), mine, newer).list.items

    @Test
    fun eachSave_knowsWhichItemsWereFirstAddedInIt() {
        assertEquals(
            listOf(listOf("Eggs"), listOf("Tea"), emptyList()),
            send(milk, eggs, tea, list(item("Tea"))).map { it.added },
        )
        assertEquals(listOf("Milk"), send(null, milk).single().added)
    }

    @Test
    fun aSaveThatIsTheNewerVersionItself_isTheBase_evenWhenItAddedNothing() {
        val ticked = list(item("Milk", checked = true))
        val sent = send(milk, eggs, ticked)
        assertEquals(ticked, GroceryCombine.baseFor("save2", ticked, milk, sent))
        assertEquals(eggs, GroceryCombine.baseFor("save1", eggs, milk, sent))
        // Milk was ticked in that save, and unticked here since.
        assertEquals(milk.items, result(ticked, milk, milk, sent, "save2"))
        // Also when everything it added is confirmed by now.
        assertEquals(eggs, GroceryCombine.baseFor("save1", eggs, bread, sent))
    }

    @Test
    fun onlyWhatWasThereBefore_theBaseIsTheConfirmedVersion() {
        assertEquals(milk, GroceryCombine.baseFor("elsewhere", list(item("Milk"), item("Oil")), milk, send(milk, eggs)))
    }

    /** Bread was removed there, which was taken in here, and then it was put back. */
    @Test
    fun anItemFromBeforeASave_removedThereAndPutBack_isNotOneThatSaveAdded() {
        val before = list(item("Milk"), item("Bread"))
        val sent = send(before, list(item("Milk"), item("Bread"), item("Eggs")))
        assertEquals(before.items + item("Eggs"), result(before, eggs, milk, sent))
    }

    @Test
    fun c21_builtOnTheFirstSave_whatTheSecondAddedStays() =
        assertEquals(bread.items + item("Tea"), result(bread, tea, milk, send(milk, eggs, tea)))

    @Test
    fun c22_builtOnTheSecond_andOneThingItAddedWasRemoved_staysRemoved() {
        val both = list(item("Milk"), item("Eggs"), item("Tea"), item("Rice"))
        val there = list(item("Milk"), item("Eggs"), item("Rice"))
        assertEquals(there.items, result(there, both, milk, send(milk, eggs, both)))
    }

    @Test
    fun c23_theSecondWasFoundHereBeforeItsItemWasRemoved_staysRemoved() {
        val sent = send(milk, eggs, tea)
        assertEquals(tea, GroceryCombine.baseFor("save2", tea, milk, sent))
        assertEquals(eggs.items, result(eggs, tea, tea, sent))
    }

    @Test
    fun c24_builtOnTheFirst_aTickInTheSecondStays() {
        val ticked = list(item("Milk", checked = true), item("Eggs"))
        assertEquals(ticked.items + item("Bread"), result(bread, ticked, milk, send(milk, eggs, ticked)))
    }

    @Test
    fun c25_tenMoreAfterThem_andOnlyTheLastTenAreKnown() {
        val sent = send(milk, eggs, *Array(11) { tea })
        assertEquals(bread.items + item("Tea"), result(bread, tea, milk, sent.takeLast(10)))
    }

    @Test
    fun c26_c27_anEarlierSaveThatWentThrough_doesNotBringBackWhatWasRemoved() {
        val sent = send(milk, eggs)
        val ticked = item("Milk", checked = true)
        val tickedBread = list(ticked, item("Eggs"), item("Bread"))
        val expected = listOf(ticked, item("Eggs"))
        assertEquals("C26: Bread removed here, Milk ticked there", expected, result(tickedBread, eggs, bread, sent))
        assertEquals("C27: Milk ticked here, Bread removed there", expected, result(eggs, tickedBread, bread, sent))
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
        val mine = list(item("Milk", "2", checked = true, recipe = "r"), flour, notes = "n", links = listOf("r"))
            .with("""{"sourceWeekId":"w","future":{"a":[1,null,"x"]}}""")
        val unsent = UnsentList(
            mine, list(item("Milk").with("""{"unit":"l"}""")).with("""{"stats":{"addedCount":1}}"""), ListVersion(5, "v"),
            listOf(SentList(ListVersion(6, "w"), mine, added = listOf("Milk"))), keptAfter = 4, keptItems = listOf("Milk"),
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
