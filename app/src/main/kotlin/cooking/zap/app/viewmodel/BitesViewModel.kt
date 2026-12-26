package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.bites.Bite
import cooking.zap.app.bites.BiteRules
import cooking.zap.app.bites.BitesFeed
import cooking.zap.app.bites.BitesList
import cooking.zap.app.fresh.FreshReaderRules
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.report.isIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BitesUi(
    val bites: List<Bite> = emptyList(),
    /** Nothing more is coming. */
    val ended: Boolean = false,
    /** At least one relay answered. */
    val answered: Boolean = false,
    /** Clips were found, also when they have all left the list since. */
    val found: Boolean = false,
)

/** The Bites screen: the feed, without what the cook muted or reported, or this phone couldn't play. */
class BitesViewModel : ViewModel() {
    /** What the screen needs from the app. */
    class Sources(
        val feed: (scope: CoroutineScope, retry: Boolean) -> BitesFeed,
        val refreshHidden: suspend () -> Unit,
        val rules: () -> FreshReaderRules,
        val rulesChanged: Flow<Unit>,
        /** What was reported on this phone. */
        val reported: StateFlow<Set<String>>,
        val hasRecipe: suspend (Nip71.Coordinate) -> Boolean,
    )

    private var sources: Sources? = null
    private var feed: BitesFeed? = null
    private var reading: Job? = null
    private val skipped = MutableStateFlow<Set<String>>(emptySet())
    private val page = MutableStateFlow(0)
    private val recipes = HashMap<String, Nip71.Coordinate>()

    private val _ui = MutableStateFlow(BitesUi())
    val ui: StateFlow<BitesUi> = _ui

    /** Call whenever the screen opens. Coming back to it keeps the list. */
    fun open(from: Sources) {
        viewModelScope.launch { from.refreshHidden() }
        if (sources != null) return
        sources = from
        load(retry = false)
    }

    /** Start over. [retry]: the cook asked for it, so relays that just failed are tried too. */
    fun load(retry: Boolean = true) {
        val from = sources ?: return
        feed?.stop()
        reading?.cancel()
        skipped.value = emptySet()
        _ui.value = BitesUi()
        val feed = from.feed(viewModelScope, retry).also { feed = it }
        reading = viewModelScope.launch {
            launch {
                combine(feed.state, skipped, from.rulesChanged.onStart { emit(Unit) }, from.reported) { state, gone, _, reported ->
                    val rules = from.rules()
                    BitesUi(
                        bites = state.bites.filter {
                            it.key !in gone && !BitesList.isMuted(it.event, rules) && !it.event.isIn(reported)
                        },
                        ended = state.done && !state.loading,
                        answered = state.answered,
                        found = state.bites.isNotEmpty(),
                    )
                }.collect { _ui.value = it }
            }
            while (true) {
                combine(_ui, page) { ui, page -> !ui.ended && ui.bites.size - page < AHEAD }.first { it }
                feed.more(AHEAD).join()
            }
        }
    }

    /** The clip on screen, so the next ones are read in time. */
    fun showing(index: Int) {
        page.value = index
    }

    /** This clip doesn't play here, or is too long. It stays out until Bites starts over. */
    fun skip(key: String) = skipped.update { it + key }

    /**
     * The recipe a clip links, once it has been found and is one we show. Null says nothing:
     * the relays may be slow, so it's looked for again the next time the clip is on screen.
     */
    suspend fun recipeOf(event: NostrEvent): Nip71.Coordinate? {
        val recipe = BiteRules.linkedRecipe(event) ?: return null
        recipes[recipe.value]?.let { return it }
        if (sources?.hasRecipe?.invoke(recipe) != true) return null
        return recipe.also { recipes[it.value] = it }
    }

    private companion object {
        const val AHEAD = 5
    }
}
