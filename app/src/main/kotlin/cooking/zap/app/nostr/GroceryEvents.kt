package cooking.zap.app.nostr

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * Grocery-list events — the Android side of the web's canonical grocery
 * contract (frontend `src/lib/services/groceryService.ts`). Both clients must
 * read each other's events, and neither may drop what the other wrote. The
 * shared cases are in `fixtures/grocery-list.vectors.json`.
 *
 * Event shape:
 *  - kind [KIND] (NIP-78 application data, addressable per d-tag)
 *  - tags `[["d","grocery-{id}"],["client","Zap Cooking"]]` plus one
 *    `["a","30023:..."]` per linked recipe
 *  - content: NIP-44 self-encrypted JSON
 *    `{id,title,items,recipeLinks,notes,createdAt,updatedAt}` plus any field this
 *    app doesn't know, kept as it was read ([GroceryList.extras], [GroceryItem.extras])
 *
 * PRIVACY NOTE: the recipe `a` tags are PLAINTEXT, so any relay operator can see
 * which recipes feed a user's shopping list. `recipeLinks` in the encrypted
 * content replaces them (zapcooking/frontend#549). This is release 1 of two: both
 * copies are written so older apps keep working. Don't drop the tags here without
 * the cross-platform release 2 decision.
 *
 * Grocery has NO decrypt-failed state — an unreadable list is skipped
 * per-list ([decryptListEvent] returns null). That distinction is
 * planner-only, per the mealplan contract.
 */
object GroceryEvents {
    const val KIND = 30078
    const val D_TAG_PREFIX = "grocery-"

    /** Web parity: default title when the payload carries none. */
    const val UNTITLED = "Untitled List"

    /** Web categories (groceryService.ts GroceryCategory). Kept as plain strings
     *  so a future web category never breaks Android reads. */
    val CATEGORIES = listOf("produce", "protein", "dairy", "pantry", "frozen", "other")
    const val CATEGORY_OTHER = "other"

    private const val ID_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz"

    private val NO_EXTRAS = JsonObject(emptyMap())
    private const val RECIPE_LINKS_KEY = "recipeLinks"
    private const val RECIPE_COORDINATE_PREFIX = "30023:"
    private val LIST_KEYS =
        setOf("id", "title", "items", RECIPE_LINKS_KEY, "notes", "createdAt", "updatedAt")
    private val ITEM_KEYS =
        setOf("id", "name", "quantity", "category", "checked", "recipeId", "addedAt")

    // Web parity: readers ignore unknown keys; writers omit null/absent fields
    // (JSON.stringify drops undefined) but DO emit defaults like checked=false.
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /**
     * One grocery item. Field order IS the wire order (web createGroceryItem's
     * object literal): id, name, quantity, category, checked, recipeId, addedAt.
     * All fields defaulted so a sparse/legacy web item still decodes.
     *
     * [extras] holds every other field, untouched (web's `sources`, `unit`,
     * `origin`...). Always derive a changed item with `copy`, so they survive.
     */
    @Serializable
    data class GroceryItem(
        val id: String = "",
        val name: String = "",
        val quantity: String = "",
        val category: String = CATEGORY_OTHER,
        val checked: Boolean = false,
        /** a-coordinate of the recipe this item came from ("30023:pubkey:dTag"). */
        val recipeId: String? = null,
        val addedAt: Long = 0,
        @Transient val extras: JsonObject = NO_EXTRAS,
    )

    /**
     * A decrypted grocery list. See [readRecipeLinks] for where [recipeLinks]
     * come from. [extras] holds the payload fields this app doesn't know, untouched.
     */
    data class GroceryList(
        val id: String,
        val title: String,
        val items: List<GroceryItem>,
        val recipeLinks: List<String>,
        val notes: String? = null,
        val createdAt: Long,
        val updatedAt: Long,
        val extras: JsonObject = NO_EXTRAS,
    )

    /** The payload fields this app knows, except `recipeLinks`, which is read
     *  separately so that a malformed one can't stop the list from opening. */
    @Serializable
    private data class Payload(
        val id: String = "",
        val title: String = "",
        val items: List<GroceryItem> = emptyList(),
        val notes: String? = null,
        val createdAt: Long = 0,
        val updatedAt: Long = 0,
    )

    // ---- ids & d-tags ------------------------------------------------------

    /** Web parity (generateListId): base36 millis + "-" + 6 base36 chars. */
    fun generateListId(): String {
        val timestamp = System.currentTimeMillis().toString(36)
        val random = buildString(6) { repeat(6) { append(ID_ALPHABET.random()) } }
        return "$timestamp-$random"
    }

    fun dTagFor(listId: String): String = "$D_TAG_PREFIX$listId"

    /** List id from a d-tag, or null when it isn't a grocery d-tag. */
    fun listIdFromDTag(dTag: String): String? =
        if (dTag.startsWith(D_TAG_PREFIX)) dTag.removePrefix(D_TAG_PREFIX) else null

    private fun dTagOf(event: NostrEvent): String? =
        event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)

    fun listIdFrom(event: NostrEvent): String? = dTagOf(event)?.let { listIdFromDTag(it) }

    // ---- write side ---------------------------------------------------------

    /**
     * The exact tag array web writes (groceryService.saveGroceryList): d + client,
     * then one plaintext recipe `a` tag per link (see the privacy note above).
     * The client tag is unconditional — part of the contract, not the user's
     * client-tag preference (Nip78 precedent).
     */
    fun buildTags(list: GroceryList): List<List<String>> {
        val tags = mutableListOf(
            listOf("d", dTagFor(list.id)),
            Nip89.clientTag(),
        )
        list.recipeLinks.forEach { tags.add(listOf("a", it)) }
        return tags
    }

    /** The payload JSON: known fields first, then whatever else the list carried. */
    fun encodePayload(list: GroceryList): String {
        val known = LinkedHashMap<String, JsonElement>()
        known["id"] = JsonPrimitive(list.id)
        known["title"] = JsonPrimitive(list.title)
        known["items"] = JsonArray(
            list.items.map { JsonObject(json.encodeToJsonElement(it).jsonObject + it.extras) }
        )
        // Always present, even when empty: a missing field means an older app saved last.
        known[RECIPE_LINKS_KEY] = JsonArray(list.recipeLinks.map(::JsonPrimitive))
        list.notes?.let { known["notes"] = JsonPrimitive(it) }
        known["createdAt"] = JsonPrimitive(list.createdAt)
        known["updatedAt"] = JsonPrimitive(list.updatedAt)
        return JsonObject(known + list.extras).toString()
    }

    /**
     * Build + sign a grocery-list event: NIP-44 self-encrypt the payload, then
     * sign with the contract tag set. Always writes nip44 (web parity — nip04 is
     * a legacy read path only). Timestamps in [list] are the caller's concern;
     * the event's `created_at` is pinned to `list.updatedAt` so replaceable
     * supersession on relays follows the caller's (monotonic) stamp rather than
     * wall-clock ties (NIP-01 same-second tie-break keeps the LOWEST id — two
     * same-second publishes would otherwise coin-flip which version survives).
     */
    suspend fun createListEvent(signer: NostrSigner, list: GroceryList): NostrEvent {
        val encrypted = signer.nip44Encrypt(encodePayload(list), signer.pubkeyHex)
        return signer.signEvent(kind = KIND, content = encrypted, tags = buildTags(list), createdAt = list.updatedAt)
    }

    // ---- read side ----------------------------------------------------------

    /**
     * Web-parity pre-filter (groceryService.fetchGroceryLists "isOurEvent"):
     * accept by client tag OR grocery d-tag prefix. Deliberately broad — a
     * client-tagged mealplan/backup passes this and is then dropped by
     * [decryptListEvent]'s d-tag check, exactly like web.
     */
    fun isGroceryCandidate(event: NostrEvent): Boolean {
        if (event.kind != KIND) return false
        val clientTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "client" }?.get(1)
        if (clientTag == Nip89.CLIENT_NAME) return true
        return dTagOf(event)?.startsWith(D_TAG_PREFIX) == true
    }

    /**
     * Recipe links, from the first of these that exists:
     *  1. `recipeLinks` in the content, if it's a list. Empty means no links, and
     *     bad entries are skipped.
     *  2. The event's `a` tags (the last save was by an app without `recipeLinks`).
     *  3. The items' own recipe ids.
     *
     * Only kind-30023 coordinates count. Repeats are dropped: the list screen
     * keys its chips by coordinate and would crash on a duplicate.
     */
    private fun readRecipeLinks(payload: JsonObject, event: NostrEvent, items: List<GroceryItem>): List<String> {
        val inContent = payload[RECIPE_LINKS_KEY] as? JsonArray
        val links = if (inContent != null) {
            inContent.mapNotNull { entry -> (entry as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull }
        } else {
            event.tags.filter { it.size >= 2 && it[0] == "a" }.map { it[1] }
                .filter { it.startsWith(RECIPE_COORDINATE_PREFIX) }
                .ifEmpty { items.mapNotNull { it.recipeId } }
        }
        return links.filter { it.startsWith(RECIPE_COORDINATE_PREFIX) }.distinct()
    }

    private fun JsonObject.extrasBeyond(known: Set<String>) = JsonObject(filterKeys { it !in known })

    /** A list kept on this phone, from its payload JSON. Throws when [text] isn't one. */
    fun decodePayload(text: String, listId: String, recipeLinks: List<String>): GroceryList =
        decode(text, listId, at = 0) { _, _ -> recipeLinks }

    /** Every field in [text] is kept, known or not. [at] is for lists that don't say when they were made. */
    private fun decode(
        text: String,
        listId: String,
        at: Long,
        links: (payload: JsonObject, items: List<GroceryItem>) -> List<String>,
    ): GroceryList {
        val raw = json.parseToJsonElement(text).jsonObject
        val payload = json.decodeFromJsonElement(Payload.serializer(), raw)
        val rawItems = raw["items"] as? JsonArray ?: JsonArray(emptyList())
        val items = payload.items.mapIndexed { i, item ->
            item.copy(extras = rawItems[i].jsonObject.extrasBeyond(ITEM_KEYS))
        }
        return GroceryList(
            id = payload.id.ifBlank { listId },
            title = payload.title.ifBlank { UNTITLED },
            items = items,
            recipeLinks = links(raw, items),
            notes = payload.notes,
            createdAt = payload.createdAt.takeIf { it > 0 } ?: at,
            updatedAt = payload.updatedAt.takeIf { it > 0 } ?: at,
            extras = raw.extrasBeyond(LIST_KEYS),
        )
    }

    /**
     * Decrypt + parse one grocery event. Returns null for non-grocery d-tags,
     * refused/denied prompts (via [gate]), and any decrypt/parse failure. That
     * one list is locked: it isn't gone or empty, and the others still load.
     *
     * [askAgain]: the cook tapped Try again about this list, so an earlier
     * denial doesn't count.
     *
     * Legacy web lists may be NIP-04 (`?iv=` envelope) — dispatched by
     * [detectEncryptionMethod] to the signer's nip04 path.
     */
    suspend fun decryptListEvent(
        event: NostrEvent,
        signer: NostrSigner,
        gate: SignerDecryptGate? = null,
        askAgain: Boolean = false,
    ): GroceryList? {
        val listId = listIdFrom(event) ?: return null
        if (event.content.isBlank()) return null
        return try {
            val decrypt: suspend () -> String = when (detectEncryptionMethod(event.content)) {
                EncryptionMethod.NIP44 -> {
                    { signer.nip44Decrypt(event.content, event.pubkey) }
                }
                EncryptionMethod.NIP04 -> {
                    { signer.nip04Decrypt(event.content, event.pubkey) }
                }
            }
            val plaintext = (if (gate != null) gate.attempt(event.content, askAgain, decrypt) else decrypt())
                ?: return null
            decode(plaintext, listId, event.created_at) { raw, items -> readRecipeLinks(raw, event, items) }
                // Web stamps the payload before signing, so created_at can be later.
                // The next save has to beat both.
                .let { it.copy(updatedAt = maxOf(it.updatedAt, event.created_at)) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    // ---- deletion -----------------------------------------------------------

    /**
     * NIP-09 kind-5 deletion referencing the addressable coordinate (plus the
     * concrete event id when known) — web parity, NOT Nip78's empty-tombstone
     * style. Content string matches web's deleteGroceryList.
     */
    suspend fun createDeletionEvent(
        signer: NostrSigner,
        listId: String,
        eventId: String? = null,
        createdAt: Long = System.currentTimeMillis() / 1000,
    ): NostrEvent {
        val tags = Nip09
            .buildAddressableDeletionTags(KIND, signer.pubkeyHex, dTagFor(listId))
            .toMutableList()
        if (eventId != null) tags.add(listOf("e", eventId))
        return signer.signEvent(kind = 5, content = "Deleted grocery list", tags = tags, createdAt = createdAt)
    }
}
