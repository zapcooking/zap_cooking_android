package cooking.zap.app.nostr

import cooking.zap.app.nostr.GroceryEvents.GroceryItem
import cooking.zap.app.nostr.GroceryEvents.GroceryList
import cooking.zap.app.repo.GroceryMutations
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runs the shared grocery list cases (`grocery-list.vectors.json`) through the
 * app's own read, edit and save code. Only the crypto is faked. The file's
 * description says how to read it; `weekList` is web only and `release2` is
 * skipped until the plaintext tags stop.
 */
class GroceryListFormatTest {
    private class PlainSigner(override val pubkeyHex: String) : NostrSigner {
        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long) =
            NostrEvent("ee".repeat(32), pubkeyHex, createdAt, kind, tags, content, "0".repeat(128))

        override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String) = plaintext
        override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String) = ciphertext
        override suspend fun nip04Decrypt(ciphertext: String, peerPubkeyHex: String) = error("not nip04")
    }

    private val vectors = Json.parseToJsonElement(
        javaClass.getResource("/fixtures/grocery-list.vectors.json")!!.readText()
    ).jsonObject
    private val signer = PlainSigner(vectors.text("pubkey"))
    private val createdAt = vectors.getValue("created_at").jsonPrimitive.long

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.textOr(key: String, default: String) = this[key]?.jsonPrimitive?.content ?: default
    private fun JsonElement.strings() = jsonArray.map { it.jsonPrimitive.content }

    private fun cases(section: String) = vectors.getValue(section).jsonArray.map { it.jsonObject }
        .filter { c -> c["clients"]?.strings()?.contains("android") != false }
        .also { assertTrue("no $section cases", it.isNotEmpty()) }

    private fun label(c: JsonObject) = "case ${c.text("case")}, ${c.text("name")}"

    private fun open(c: JsonObject, at: Long = createdAt): GroceryList = runBlocking {
        val event = NostrEvent(
            "cc".repeat(32), signer.pubkeyHex, at, GroceryEvents.KIND,
            c.getValue("tags").jsonArray.map { it.strings() },
            c.getValue("content").toString(), "0".repeat(128),
        )
        val list = GroceryEvents.decryptListEvent(event, signer)
        assertNotNull("${label(c)}: must open", list)
        list!!
    }

    /** Saved with a clock that is behind, so the date rule has to do the work. */
    private fun save(list: GroceryList): NostrEvent =
        runBlocking { GroceryEvents.createListEvent(signer, GroceryMutations.stampForPublish(list, 1)) }

    private fun step(list: GroceryList, step: JsonObject): GroceryList = when (val op = step.text("op")) {
        "rename" -> GroceryMutations.rename(list, step.text("title"))
        "check" -> GroceryMutations.setChecked(list, step.text("id"), step.getValue("checked").jsonPrimitive.boolean)
        "delete" -> GroceryMutations.removeItem(list, step.text("id"))
        "edit" -> {
            val old = list.items.first { it.id == step.text("id") }
            // What EditGroceryItemDialog hands over.
            GroceryMutations.editItem(
                list,
                old.copy(
                    name = step.textOr("name", old.name),
                    quantity = step.textOr("quantity", old.quantity),
                    category = step.textOr("category", old.category),
                ),
            )
        }
        "add" -> {
            val item = step.getValue("item").jsonObject
            val known = Json { ignoreUnknownKeys = true }.decodeFromJsonElement(GroceryItem.serializer(), item)
            GroceryMutations.addItem(list, known.copy(extras = JsonObject(item.filterKeys { it == "origin" })))
        }
        else -> error("unknown step $op")
    }

    @Test
    fun linksAreReadFromTheRightCopy() {
        for (c in cases("read")) {
            assertEquals(label(c), c.getValue("expectedLinks").strings(), open(c).recipeLinks)
        }
    }

    @Test
    fun savesKeepEverythingTheCookDidNotChange() {
        for (c in cases("save")) {
            val edited = c.getValue("steps").jsonArray.fold(open(c)) { list, s -> step(list, s.jsonObject) }
            val event = save(edited)
            val saved = Json.parseToJsonElement(event.content).jsonObject
            val expected = c.getValue("expectedContent").jsonObject
            assertEquals(label(c), JsonObject(expected - "updatedAt"), JsonObject(saved - "updatedAt"))
            assertEquals(
                "${label(c)}: a tags",
                expected.getValue("recipeLinks").strings(),
                event.tags.filter { it[0] == "a" }.map { it[1] },
            )
        }
    }

    /** Saving again without a change must not lose anything either, whoever wrote the list. */
    @Test
    fun everyReadableListSavesBackWithItsOtherFieldsIntact() {
        for (c in cases("read")) {
            val before = JsonObject(c.getValue("content").jsonObject - "updatedAt" - "recipeLinks")
            val saved = Json.parseToJsonElement(save(open(c)).content).jsonObject
            assertEquals(label(c), before, JsonObject(saved - "updatedAt" - "recipeLinks"))
            assertEquals(label(c), c.getValue("expectedLinks"), saved["recipeLinks"] as JsonArray)
        }
    }

    @Test
    fun aSaveIsDatedLaterThanTheEventItReplaces() {
        val c = cases("save").first()
        val payloadStamp = c.getValue("content").jsonObject.getValue("updatedAt").jsonPrimitive.long
        // Web stamps the payload before signing, so the event can be later than its payload.
        for (eventStamp in listOf(payloadStamp - 5, payloadStamp, payloadStamp + 5)) {
            val event = save(open(c, at = eventStamp))
            assertTrue("$eventStamp", event.created_at > maxOf(payloadStamp, eventStamp))
        }
    }
}
