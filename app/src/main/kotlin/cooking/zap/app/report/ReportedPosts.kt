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
 *
 * The app can be open more than once, for example after a link opens it again. Get this from
 * [of], so every open copy hides the same posts.
 */
class ReportedPosts(private val prefs: SharedPreferences) {
    private val _hidden = MutableStateFlow(saved())
    val hidden: StateFlow<Set<String>> = _hidden

    @Synchronized
    fun hide(eventId: String, address: String?) {
        // Added to what is saved now, so nothing saved since this was loaded is lost.
        val next = saved() + _hidden.value + listOfNotNull(eventId, address)
        if (next == _hidden.value) return
        _hidden.value = next
        prefs.edit().putStringSet(KEY, next.toSet()).apply()
    }

    private fun saved(): Set<String> = prefs.getStringSet(KEY, null)?.toSet() ?: emptySet()

    fun isHidden(idOrAddress: String): Boolean = idOrAddress in _hidden.value

    fun isHidden(event: NostrEvent): Boolean = event.isIn(_hidden.value)

    companion object {
        private const val KEY = "hidden"
        private var shared: ReportedPosts? = null

        /** The one list for the whole app. Android gives every caller the same [SharedPreferences]. */
        @Synchronized
        fun of(context: Context): ReportedPosts {
            val prefs = context.getSharedPreferences("reported_posts", Context.MODE_PRIVATE)
            return shared?.takeIf { it.prefs === prefs } ?: ReportedPosts(prefs).also { shared = it }
        }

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
