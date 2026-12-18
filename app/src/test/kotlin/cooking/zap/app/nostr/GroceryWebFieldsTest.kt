package cooking.zap.app.nostr

import cooking.zap.app.repo.GroceryMutations
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * A list saved by web, opened here, with one item ticked and saved again.
 * Everything the cook didn't touch must come back unchanged.
 *
 * The payload has every field web writes today (frontend a2751565,
 * `groceryService.ts` saveGroceryList, `requirements.ts` itemFromRequirement),
 * plus one made-up field standing in for whatever web adds next. The path is
 * the app's own: decryptListEvent, GroceryMutations, createListEvent. Only the
 * crypto is faked.
 */
class GroceryWebFieldsTest {
    private val pubkey = "ab".repeat(32)
    private val bread = "30023:$pubkey:bread"
    private val soup = "30023:$pubkey:soup"

    private class PlainSigner(override val pubkeyHex: String) : NostrSigner {
        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long) =
            NostrEvent("ee".repeat(32), pubkeyHex, createdAt, kind, tags, content, "0".repeat(128))

        override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String) = plaintext
        override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String) = ciphertext
        override suspend fun nip04Decrypt(ciphertext: String, peerPubkeyHex: String) = error("not nip04")
    }

    private val webPayload = """
        {"id":"m3abc-x1y2z3","title":"Week 51","items":[
          {"id":"i1","name":"flour","quantity":"3 cups","category":"pantry","checked":false,
           "recipeId":"$bread","addedAt":1700000001,"normalizedName":"flour","unit":"cup","origin":"recipe",
           "sources":[{"recipeId":"$bread","recipeTitle":"Bread","occurrenceId":"mon:dinner","quantity":"2 cups"},
                      {"recipeId":"$soup","recipeTitle":"Soup","occurrenceId":"tue:dinner","quantity":"1 cup"}],
           "pantryOverride":true},
          {"id":"i2","name":"candles","quantity":"","category":"other","checked":false,
           "addedAt":1700000002,"origin":"manual"}],
         "notes":"from web",
         "pantryCovered":[{"name":"olive oil","quantity":"2 tbsp","normalizedName":"olive oil","category":"pantry"}],
         "pantryOverrides":["flour"],"sourceWeekId":"2026-W51",
         "stats":{"totalIngredients":2,"pantryCoveredCount":1,"addedCount":1},
         "unresolvedRecipes":[{"a":"30023:$pubkey:gone","title":"Gone"}],
         "futureField":{"keep":"me"},
         "createdAt":1700000000,"updatedAt":1700000123}
    """.trimIndent()

    private val before: JsonObject = Json.parseToJsonElement(webPayload).jsonObject

    /** Open web's list, tick the candles, save. Returns the saved payload. */
    private fun tickCandlesAndSave(): JsonObject = runBlocking {
        val signer = PlainSigner(pubkey)
        val event = NostrEvent(
            "cc".repeat(32), pubkey, 1_700_000_123, GroceryEvents.KIND,
            listOf(
                listOf("d", "grocery-m3abc-x1y2z3"),
                listOf("client", "Zap Cooking"),
                listOf("a", bread),
                listOf("a", soup),
            ),
            webPayload, "0".repeat(128),
        )
        val opened = GroceryEvents.decryptListEvent(event, signer)
        assertNotNull("web's list must open", opened)
        val ticked = GroceryMutations.setChecked(opened!!, "i2", true)
        val saved = GroceryEvents.createListEvent(signer, GroceryMutations.stampForPublish(ticked, 1_700_000_200))
        assertEquals("recipe links", event.tags, saved.tags)
        Json.parseToJsonElement(saved.content).jsonObject
    }

    private fun JsonObject.items(): JsonArray = getValue("items").jsonArray

    private fun lost(was: JsonObject, now: JsonObject) =
        was.keys.filter { was[it] != now[it] }

    /** Control: proves the path runs and the edit is saved. */
    @Test
    fun theEditIsSavedAndKnownFieldsSurvive() {
        val after = tickCandlesAndSave()
        for (key in listOf("id", "title", "notes", "createdAt")) assertEquals(key, before[key], after[key])
        assertEquals("true", after.items()[1].jsonObject.getValue("checked").jsonPrimitive.content)
        for (key in listOf("id", "name", "quantity", "category", "checked", "recipeId", "addedAt")) {
            assertEquals(key, before.items()[0].jsonObject[key], after.items()[0].jsonObject[key])
        }
    }

    @Test
    fun listFieldsWebSavedSurviveAnEdit() {
        val changed = lost(before, tickCandlesAndSave()) - setOf("items", "updatedAt", "futureField")
        assertEquals("list fields lost", emptyList<String>(), changed)
    }

    @Test
    fun itemFieldsWebSavedSurviveAnEditToAnotherItem() {
        val changed = lost(before.items()[0].jsonObject, tickCandlesAndSave().items()[0].jsonObject)
        assertEquals("fields lost on the untouched item", emptyList<String>(), changed)
    }

    @Test
    fun aFieldThisAppDoesNotKnowSurvivesAnEdit() {
        assertEquals(before["futureField"], tickCandlesAndSave()["futureField"])
    }
}
