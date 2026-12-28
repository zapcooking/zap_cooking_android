package cooking.zap.app.repo

import android.content.Context
import cooking.zap.app.nostr.GroceryEvents.GroceryItem
import cooking.zap.app.nostr.GroceryEvents.GroceryList
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/**
 * What the cook changed in one list, and relays have, while older changes waiting on the phone
 * couldn't be read. Once those can be, [appliedTo] keeps them from undoing it.
 *
 * It's kept outside the encrypted storage, as that's what couldn't be read. So it only says
 * which parts changed: items and recipes are hashes, and no name or amount is in it.
 */
@Serializable
data class LaterGroceryChanges(
    val title: Boolean = false,
    val notes: Boolean = false,
    val items: Map<String, Item> = emptyMap(),
    /** Recipes linked or unlinked. */
    val links: Set<String> = emptySet(),
) {
    @Serializable
    data class Item(
        /** Added or removed. */
        val whole: Boolean = false,
        val name: Boolean = false,
        val quantity: Boolean = false,
        val category: Boolean = false,
        val recipe: Boolean = false,
        /** What the tick was changed to. */
        val checked: Boolean? = null,
    ) {
        operator fun plus(later: Item) = Item(
            whole || later.whole, name || later.name, quantity || later.quantity,
            category || later.category, recipe || later.recipe, later.checked ?: checked,
        )
    }

    operator fun plus(later: LaterGroceryChanges) = LaterGroceryChanges(
        title || later.title,
        notes || later.notes,
        items + later.items.mapValues { (id, item) -> items[id]?.plus(item) ?: item },
        links + later.links,
    )

    /**
     * [waiting] without what was changed again since. A part counts as changed when it differs
     * from the version before it, so those are given the same value. An item added or removed
     * since is left out everywhere, and then the relays' version of it stays.
     */
    fun appliedTo(waiting: UnsentList): UnsentList {
        if (this == NONE) return waiting
        val mine = waiting.mine.withoutLater().let { list ->
            list.copy(items = list.items.map { it.copy(checked = items[key(it.id)]?.checked ?: it.checked) })
        }
        val here = mine.items.associateBy { it.id }
        fun before(list: GroceryList) = list.withoutLater().let { was ->
            was.copy(
                title = if (title) mine.title else was.title,
                notes = if (notes) mine.notes else was.notes,
                items = was.items.map { item -> before(item, here[item.id] ?: return@map item) },
            )
        }
        return waiting.copy(
            mine = mine,
            base = waiting.base?.let(::before),
            sent = waiting.sent.map { it.copy(list = before(it.list)) },
        )
    }

    private fun GroceryList.withoutLater() = copy(
        items = items.filterNot { this@LaterGroceryChanges.items[key(it.id)]?.whole == true },
        recipeLinks = recipeLinks.filterNot { key(it) in links },
    )

    private fun before(was: GroceryItem, mine: GroceryItem): GroceryItem {
        val later = items[key(was.id)] ?: return was
        val item = was.copy(
            name = if (later.name) mine.name else was.name,
            quantity = if (later.quantity) mine.quantity else was.quantity,
            category = if (later.category) mine.category else was.category,
            recipeId = if (later.recipe) mine.recipeId else was.recipeId,
        )
        val tick = later.checked ?: return item
        // A tick goes with its amount. When the waiting change has another one, the tick has to
        // count as changed too, or it would be cleared with the amount it was made on.
        return item.copy(checked = if (item.quantity.trim() == mine.quantity.trim()) tick else !tick)
    }

    companion object {
        val NONE = LaterGroceryChanges()
        private val json = Json { ignoreUnknownKeys = true }

        private fun key(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .take(12).joinToString("") { "%02x".format(it) }

        private fun same(a: String?, b: String?) = a.orEmpty().trim() == b.orEmpty().trim()

        /** What differs from [was] in [now], the same list with only the cook's changes on top. */
        fun between(was: GroceryList, now: GroceryList): LaterGroceryChanges {
            val before = was.items.associateBy { it.id }
            val after = now.items.associateBy { it.id }
            val items = HashMap<String, Item>()
            for (id in before.keys + after.keys) {
                val a = before[id]
                val b = after[id]
                val item = if (a == null || b == null) Item(whole = true) else Item(
                    name = !same(a.name, b.name),
                    quantity = !same(a.quantity, b.quantity),
                    category = a.category != b.category,
                    recipe = a.recipeId != b.recipeId,
                    checked = b.checked.takeIf { it != a.checked },
                )
                if (item != Item()) items[key(id)] = item
            }
            val links = (was.recipeLinks - now.recipeLinks.toSet()) + (now.recipeLinks - was.recipeLinks.toSet())
            return LaterGroceryChanges(!same(was.title, now.title), !same(was.notes, now.notes), items, links.mapTo(HashSet(), ::key))
        }

        /** By list id. */
        fun encode(lists: Map<String, LaterGroceryChanges>): String? =
            if (lists.isEmpty()) null else json.encodeToString(lists)

        /** Throws when [text] can't be read. */
        fun decode(text: String): Map<String, LaterGroceryChanges> = json.decodeFromString(text)
    }
}

/** For [LaterGroceryChanges], in a plain file per account. */
class PlainGroceryStore(private val context: Context) : UnsentGroceryStore {
    private fun prefs(author: String) =
        context.getSharedPreferences("wisp_grocery_later_$author", Context.MODE_PRIVATE)

    override fun read(author: String): String? = prefs(author).getString(KEY, null)

    override fun write(author: String, text: String?) {
        check(prefs(author).edit().putString(KEY, text).commit()) { "not written" }
    }

    private companion object {
        const val KEY = "lists"
    }
}
