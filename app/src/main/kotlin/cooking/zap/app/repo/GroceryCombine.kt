package cooking.zap.app.repo

import cooking.zap.app.nostr.GroceryEvents.GroceryItem
import cooking.zap.app.nostr.GroceryEvents.GroceryList

/** One version of a list: its date (seconds) and event id. */
data class ListVersion(val at: Long, val id: String) {
    /** Decided as relays do: by date, then the lowest id. */
    fun isNewerThan(other: ListVersion): Boolean =
        at > other.at || (at == other.at && id.isNotEmpty() && id < other.id)

    companion object {
        /** Nothing on relays yet. */
        val NONE = ListVersion(0, "")
    }
}

/** A save that was signed and sent, whether or not any relay is known to have it. */
data class SentList(
    val version: ListVersion,
    val list: GroceryList,
    /** Ids of the items that were in no version before this one. */
    val added: List<String>,
)

/**
 * Puts the cook's changes on top of a newer version of a grocery list, saved somewhere
 * else. Same rules as web's `grocery/combine.ts`.
 *
 * Their changes are the difference between `base`, the version they started from, and
 * `mine`. Items are matched by their fixed id, so doing this twice changes nothing. Always
 * builds on the newer version, so whatever it holds that isn't compared here is kept, and so
 * are fields this app doesn't know.
 */
object GroceryCombine {

    data class Combined(
        val list: GroceryList,
        /** Ids of items removed here, but kept because they were changed somewhere else. */
        val kept: List<String>,
        /** The result differs from the newer version, so it has to be saved. */
        val changed: Boolean,
    )

    private fun sameText(a: String?, b: String?) = a.orEmpty().trim() == b.orEmpty().trim()

    /**
     * A tick only means anything for the amount it was made on. `unit` isn't compared: the
     * text already has it, and an edit drops the field, which would clear a tick for no reason.
     */
    private fun sameAmount(a: GroceryItem, b: GroceryItem) = sameText(a.quantity, b.quantity)

    /** Its name, its amount or its recipe changed. A tick, a category or a date isn't a change. */
    private fun isChanged(was: GroceryItem, item: GroceryItem) =
        !sameText(was.name, item.name) || !sameAmount(was, item) || was.recipeId != item.recipeId

    /** The newer item, with only what the cook changed. */
    private fun applyEdit(was: GroceryItem?, mine: GroceryItem, theirs: GroceryItem): GroceryItem {
        // Nothing to compare with, so nothing says the cook changed it.
        if (was == null) return theirs
        // An edited name or amount is the cook's own, so web's sums for it don't come back.
        val isEdited = !sameText(was.name, mine.name) || !sameAmount(was, mine)
        val item = (if (isEdited) GroceryMutations.withEditedFields(theirs, mine) else theirs).copy(
            name = if (sameText(was.name, mine.name)) theirs.name else mine.name,
            quantity = if (sameAmount(was, mine)) theirs.quantity else mine.quantity,
            category = if (was.category == mine.category) theirs.category else mine.category,
            recipeId = if (was.recipeId == mine.recipeId) theirs.recipeId else mine.recipeId,
        )
        val (tick, other) = if (was.checked != mine.checked) mine to theirs else theirs to mine
        return item.copy(
            checked = tick.checked && (sameAmount(item, tick) || (other.checked && sameAmount(item, other))),
        )
    }

    /** The same list, whatever its date. */
    private fun sameList(a: GroceryList, b: GroceryList) =
        a.copy(updatedAt = 0, notes = a.notes.orEmpty()) == b.copy(updatedAt = 0, notes = b.notes.orEmpty())

    fun combine(base: GroceryList, mine: GroceryList, newer: GroceryList): Combined {
        val before = base.items.associateBy { it.id }
        val here = mine.items.associateBy { it.id }
        val there = newer.items.mapTo(HashSet()) { it.id }
        val kept = ArrayList<String>()
        val items = ArrayList<GroceryItem>()

        for (theirs in newer.items) {
            val was = before[theirs.id]
            val now = here[theirs.id]
            when {
                now != null -> items += applyEdit(was, now, theirs)
                was == null -> items += theirs // added there
                isChanged(was, theirs) -> {
                    items += theirs
                    kept += theirs.id
                }
            }
        }
        for (now in mine.items) {
            if (now.id in there) continue
            val was = before[now.id]
            // Added here, or removed there and changed here.
            if (was == null || isChanged(was, now)) items += now
        }

        val removedLinks = base.recipeLinks.toSet() - mine.recipeLinks.toSet() - items.mapNotNullTo(HashSet()) { it.recipeId }
        val links = newer.recipeLinks.filterNot { it in removedLinks } + (mine.recipeLinks - base.recipeLinks.toSet())
        val list = newer.copy(
            title = if (base.title == mine.title) newer.title else mine.title,
            notes = if (sameText(base.notes, mine.notes)) newer.notes else mine.notes,
            items = items,
            recipeLinks = links.distinct(),
        )
        if (sameList(list, newer)) return Combined(newer, kept, changed = false)
        return Combined(list.copy(updatedAt = maxOf(mine.updatedAt, newer.updatedAt)), kept, changed = true)
    }

    /** A save, with the items first added in it. [confirmed] and [sent] are what came before. */
    fun sentList(version: ListVersion, list: GroceryList, confirmed: GroceryList?, sent: List<SentList>): SentList {
        val earlier = (sent.map { it.list } + listOfNotNull(confirmed)).flatMapTo(HashSet()) { l -> l.items.map { it.id } }
        return SentList(version, list, list.items.map { it.id }.filterNot { it in earlier })
    }

    /**
     * What the newer version was built on. A save can reach a relay even though it looked
     * like it failed. If the newer version is one of those, or holds an item first added in
     * one, the cook's changes are the ones made since. An item in the confirmed version says
     * nothing: the newer version can have it from there.
     */
    fun baseFor(newerId: String, newer: GroceryList, confirmed: GroceryList?, sent: List<SentList>): GroceryList {
        val ids = newer.items.mapTo(HashSet()) { it.id }
        val known = confirmed?.items.orEmpty().mapTo(HashSet()) { it.id }
        for (save in sent.asReversed()) {
            if (save.version.id == newerId) return save.list
            if (save.added.any { it in ids && it !in known }) return save.list
        }
        // Nothing known: everything here counts as the cook's, except what can only be one or the other.
        return confirmed ?: newer.copy(items = emptyList(), recipeLinks = emptyList(), notes = null)
    }
}
