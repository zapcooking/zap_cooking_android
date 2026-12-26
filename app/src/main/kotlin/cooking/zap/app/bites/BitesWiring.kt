package cooking.zap.app.bites

import android.content.Context
import cooking.zap.app.fresh.FreshFeedWiring
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.RecipeRepository
import cooking.zap.app.viewmodel.BiteDeleteViewModel
import cooking.zap.app.viewmodel.BitesViewModel
import cooking.zap.app.viewmodel.FeedViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/** The app's repositories behind the Bites screen. */
object BitesWiring {
    private val _deleted = MutableStateFlow<List<NostrEvent>>(emptyList())
    /** The deletions sent since the app started. */
    val deleted: StateFlow<List<NostrEvent>> = _deleted

    fun deletion(app: FeedViewModel) = BiteDeletion(PoolBiteRelays(app.relayPool, retry = true), PoolBiteSender(app.relayPool))

    fun deleteSources(app: FeedViewModel) = BiteDeleteViewModel.Sources(
        deletion = deletion(app),
        account = app::getUserPubkey,
        signer = { app.signer },
        onDeleted = { request ->
            _deleted.update { it + request }
            // The app's other feeds and saved posts drop it too.
            app.eventRepo.addEvent(request)
        },
    )

    /** The clip a link names by id. Not one the cook just deleted: a relay can go on serving it. */
    suspend fun findClip(app: FeedViewModel, deletion: BiteDeletion, id: String, linkRelays: List<String>): NostrEvent? {
        if (deleted.value.any { BiteRules.names(it, id) }) return null
        val found = deletion.findClip(id, linkRelays) ?: return null
        app.eventRepo.addEventRelay(id, found.url)
        return found.clip
    }

    private val linkRelays = ConcurrentHashMap<String, List<String>>()

    /** A post was opened by a link naming these relays. Deleting it from any screen has to reach them. */
    fun openedByLink(id: String, relays: List<String>) {
        if (relays.isNotEmpty()) linkRelays[id] = relays
    }

    fun relaysInLink(id: String): List<String> = linkRelays[id].orEmpty()

    /** Where a clip was seen, and what its link names. */
    fun seenOn(app: FeedViewModel, clip: NostrEvent, hint: String? = null): List<String> =
        listOfNotNull(hint) + relaysInLink(clip.id) + app.eventRepo.getEventRelays(clip.id)

    fun sources(context: Context, app: FeedViewModel): BitesViewModel.Sources {
        val hidden = hiddenList(context, app)
        return BitesViewModel.Sources(
            feed = { scope, retry -> BitesFeed(scope, PoolBiteRelays(app.relayPool, retry), hidden.hidden, deleted = deleted) },
            refreshHidden = hidden::refresh,
            rules = { FreshFeedWiring.readerRules(app.muteRepo) },
            rulesChanged = FreshFeedWiring.rulesChanged(app.muteRepo),
            reported = app.reporter.reported.hidden,
            hasRecipe = { hasRecipe(app.recipeRepo, it) },
        )
    }

    /** Found, tagged as a recipe, and not one we hide. */
    suspend fun hasRecipe(recipes: RecipeRepository, recipe: Nip71.Coordinate): Boolean =
        recipes.requestRecipe(recipe.pubkey, recipe.dTag) != null

    /** One for the app, so a list fetched while Bites is open reaches the feed on screen. */
    private var list: HiddenBitesList? = null

    @Synchronized
    private fun hiddenList(context: Context, app: FeedViewModel) = list ?: HiddenBitesList(
        context.applicationContext.getSharedPreferences("hidden_bites", Context.MODE_PRIVATE),
        app.zapCookingApi::getHiddenBites,
    ).also { list = it }
}
