package cooking.zap.app.report

import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.nostr.RecipeFormats
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.recipeCoordinate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What was reported on this phone, so it stays hidden here. Kept for the phone and not per
 * account, and never published. Apart from [cooking.zap.app.repo.DeletedEventsRepository]'s
 * own list, which is emptied when the account changes.
 *
 * Holds ids, and for a post that can be edited its address too ("kind:author:name"), so an
 * edit doesn't bring it back.
 */
class ReportedPosts(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("reported_posts", Context.MODE_PRIVATE))

    private val _hidden = MutableStateFlow(prefs.getStringSet(KEY, null)?.toSet() ?: emptySet())
    val hidden: StateFlow<Set<String>> = _hidden

    @Synchronized
    fun hide(eventId: String, address: String?) {
        val next = _hidden.value + listOfNotNull(eventId, address)
        if (next == _hidden.value) return
        _hidden.value = next
        prefs.edit().putStringSet(KEY, next.toSet()).apply()
    }

    fun isHidden(idOrAddress: String): Boolean = idOrAddress in _hidden.value

    fun isHidden(event: NostrEvent): Boolean = event.isIn(_hidden.value)

    companion object {
        private const val KEY = "hidden"

        /** The address of a post its author can edit, or null for any other post. */
        fun addressOf(event: NostrEvent): String? =
            if (event.kind in 30000..39999) recipeCoordinate(event) else null
    }
}

/** For screens, which collect [ReportedPosts.hidden] and so redraw when it changes. */
fun NostrEvent.isIn(hidden: Set<String>): Boolean =
    hidden.isNotEmpty() && (id in hidden || ReportedPosts.addressOf(this)?.let { it in hidden } == true)

fun RecipeParser.Recipe.isIn(hidden: Set<String>): Boolean =
    hidden.isNotEmpty() && (id in hidden || RecipeFormats.active.any { "${it.kind}:$author:$dTag" in hidden })

/** For grids and lists that draw posts themselves instead of with a card that checks. */
fun List<NostrEvent>.withoutReported(hidden: Set<String>): List<NostrEvent> = filterNot { it.isIn(hidden) }

@JvmName("recipesWithoutReported")
fun List<RecipeParser.Recipe>.withoutReported(hidden: Set<String>): List<RecipeParser.Recipe> =
    filterNot { it.isIn(hidden) }
