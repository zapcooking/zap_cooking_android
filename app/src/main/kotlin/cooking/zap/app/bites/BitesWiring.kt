package cooking.zap.app.bites

import android.content.Context
import cooking.zap.app.fresh.FreshFeedWiring
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.repo.RecipeRepository
import cooking.zap.app.viewmodel.BitesViewModel
import cooking.zap.app.viewmodel.FeedViewModel

/** The app's repositories behind the Bites screen. */
object BitesWiring {
    fun sources(context: Context, app: FeedViewModel): BitesViewModel.Sources {
        val hidden = hiddenList(context, app)
        return BitesViewModel.Sources(
            feed = { scope, retry -> BitesFeed(scope, PoolBiteRelays(app.relayPool, retry), hidden.hidden) },
            refreshHidden = hidden::refresh,
            rules = { FreshFeedWiring.readerRules(app.muteRepo) },
            rulesChanged = FreshFeedWiring.rulesChanged(app.muteRepo),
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
