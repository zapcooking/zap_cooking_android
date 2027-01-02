package cooking.zap.app.viewmodel

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.bites.Bite
import cooking.zap.app.bites.BiteRules
import cooking.zap.app.bites.BitesFeed
import cooking.zap.app.bites.BitesList
import cooking.zap.app.bites.FreshCooks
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
import kotlinx.coroutines.flow.flowOf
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
    /** Some creators are still being asked about, so their clips may come. */
    val checking: Boolean = false,
    /** Clips are missing because we couldn't find out whether their creators are in Fresh. */
    val lookupFailed: Boolean = false,
    /** The cook's own clips are here, but others don't see them in the tab. Only after a clear no. */
    val notInFresh: Boolean = false,
) {
    val failed: Boolean get() = ended && (!answered || lookupFailed)
}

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
        /** Null: Bites is open to everyone. */
        val cooks: FreshCooks? = null,
        val account: () -> String? = { null },
        /** Milliseconds, also counting while the phone sleeps. */
        val clock: () -> Long = SystemClock::elapsedRealtime,
    )

    private var sources: Sources? = null
    private var feed: BitesFeed? = null
    private var reading: Job? = null
    private val skipped = MutableStateFlow<Set<String>>(emptySet())
    private val page = MutableStateFlow(0)
    private val recipes = HashMap<String, Nip71.Coordinate>()

    /** The clip on screen, or while Bites is away, the one that was. Null on the page after the last one. */
    private val watching = MutableStateFlow<String?>(null)
    /** The clips as they were on screen, and the page the cook was on. */
    private var place: Pair<List<String>, Int>? = null
    private val creators = MutableStateFlow<Set<String>>(emptySet())
    private var account: String? = null
    private var here = false
    private var visits = 0
    private var leftAt = 0L

    private val _ui = MutableStateFlow(BitesUi())
    val ui: StateFlow<BitesUi> = _ui

    /** Call whenever the screen opens. Coming back to it keeps the list. */
    fun open(from: Sources) {
        viewModelScope.launch { from.refreshHidden() }
        if (sources != null) return
        sources = from
        load(retry = false)
    }

    /**
     * The tab is on screen. Coming back within an hour keeps the list and the clip; after that,
     * or for another account, Bites starts over.
     *
     * @return the number of this visit, for [leave].
     */
    fun visit(from: Sources): Int {
        val visit = ++visits
        val who = from.account()
        val same = sources != null && who == account
        if (here && same) return visit
        val away = if (here || sources == null) 0 else from.clock() - leftAt
        here = true
        viewModelScope.launch { from.refreshHidden() }
        if (same && away < FreshCooks.HOUR_MS) {
            askAgain()
            return visit
        }
        sources = from
        account = who
        load(retry = false)
        return visit
    }

    /**
     * The tab isn't on screen anymore, whatever is in front of it. Only the newest visit can end:
     * a screen that is still fading out may say so after the next one has come.
     */
    fun leave(visit: Int) {
        if (!here || visit != visits) return
        here = false
        leftAt = sources?.clock?.invoke() ?: 0L
    }

    /**
     * The page to come back to: the same clip, or the next one if it's gone. After the last clip,
     * that page again, or the first clip that came since. Null when Bites started over.
     */
    fun lastPage(): Int? = place?.let { (keys, page) -> BitesList.pageAfter(keys, _ui.value.bites.map { it.key }, page) }

    /** After a failure. Clips that are already here stay. */
    fun tryAgain() {
        if (_ui.value.let { it.answered && it.bites.isNotEmpty() }) {
            sources?.cooks?.forgetFailures()
            askAgain()
        } else load()
    }

    private fun askAgain() {
        val cooks = sources?.cooks ?: return
        viewModelScope.launch { cooks.check(creators.value) }
    }

    /** Start over. [retry]: the cook asked for it, so relays that just failed are tried too. */
    fun load(retry: Boolean = true) {
        val from = sources ?: return
        feed?.stop()
        reading?.cancel()
        skipped.value = emptySet()
        watching.value = null
        place = null
        creators.value = emptySet()
        val cooks = from.cooks?.also { it.startOver() }
        _ui.value = BitesUi()
        val feed = from.feed(viewModelScope, retry).also { feed = it }
        reading = viewModelScope.launch {
            launch {
                val limit = combine(cooks?.answers ?: flowOf(emptyMap<String, FreshCooks.Answer>()), watching, ::Pair)
                combine(feed.state, skipped, from.rulesChanged.onStart { emit(Unit) }, from.reported, limit) { state, gone, _, reported, (answers, watched) ->
                    val rules = from.rules()
                    val kept = state.bites.filter {
                        it.key !in gone && !BitesList.isMuted(it.event, rules) && !it.event.isIn(reported)
                    }
                    val by: Set<String> = if (cooks == null) emptySet() else kept.mapTo(HashSet()) { it.event.pubkey }
                    val ui = BitesUi(
                        bites = kept,
                        ended = state.done && !state.loading,
                        answered = state.answered,
                        found = state.bites.isNotEmpty(),
                    )
                    (if (cooks == null) ui else ui.onlyFresh(
                        by, answers, from.account(), watched,
                        someHidden = kept.size < state.bites.size, starting = _ui.value.bites.isEmpty(),
                    )) to by
                }.collect { (ui, asked) ->
                    _ui.value = ui
                    creators.value = asked
                }
            }
            if (cooks != null) launch { creators.collect { cooks.check(it) } }
            while (true) {
                combine(_ui, page) { ui, page -> !ui.ended && !ui.checking && ui.bites.size - page < AHEAD }.first { it }
                feed.more(AHEAD).join()
            }
        }
    }

    /** The page on screen, so the next clips are read in time. [keys]: the clips as the screen has them. */
    fun showing(index: Int, keys: List<String> = emptyList()) {
        page.value = index
        watching.value = keys.getOrNull(index)
        place = keys to index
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

/**
 * Only what the Bites tab shows: clips from cooks in Fresh, and the cook's own. The clip on
 * screen stays until the cook moves on, also when its creator just left Fresh.
 *
 * [starting]: nothing is on screen yet. The first clip shown is where the cook starts, so it waits
 * until we know about everyone with a newer one.
 */
private fun BitesUi.onlyFresh(
    creators: Set<String>,
    answers: Map<String, FreshCooks.Answer>,
    account: String?,
    watching: String?,
    someHidden: Boolean,
    starting: Boolean,
): BitesUi {
    val others = creators.filter { it != account }
    val known = if (starting) bites.takeWhile { it.event.pubkey == account || it.event.pubkey in answers } else bites
    val shown = known.filter {
        it.event.pubkey == account || answers[it.event.pubkey] == FreshCooks.Answer.YES || it.key == watching
    }
    val checking = others.any { it !in answers }
    return copy(
        bites = shown,
        ended = ended && !checking,
        // Clips that aren't shown to anyone here don't count as Bites the cook has seen.
        found = shown.isNotEmpty() || someHidden,
        checking = checking,
        lookupFailed = others.any { answers[it] == FreshCooks.Answer.FAILED },
        notInFresh = account != null && answers[account] == FreshCooks.Answer.NO,
    )
}
