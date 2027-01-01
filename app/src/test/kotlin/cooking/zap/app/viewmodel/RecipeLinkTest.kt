package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.RecipeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** Issue #189: a link doesn't say whether it leads to a recipe or an article, only the event does. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecipeLinkTest {
    private val ownWork = OwnWork(this)
    private val cookKeys = Keys.generate()
    private val cook = cookKeys.pubkey.toHex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var relays: FakeRelays
    private lateinit var recipes: RecipeRepository
    private lateinit var events: EventRepository
    private val vm = ArticleViewModel()

    @Before
    fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        relays = FakeRelays()
        events = EventRepository()
        recipes = RecipeRepository(relays.pool, events, SubscriptionManager(relays.pool), scope)
    }

    @After
    fun down() {
        ownWork.of(vm)
        ownWork.of("scope", scope)
        ownWork.cancel()
        relays.close()
        ownWork.endThenResetMain()
    }

    private fun event(content: String, dTag: String = "pasta") = NostrEvent.create(
        cookKeys.privkey, cookKeys.pubkey, 30023, content,
        listOf(listOf("d", dTag), listOf("title", "Pasta"), listOf("t", "zapcooking")),
    )

    private fun recipe(dTag: String = "pasta") = event("## Ingredients\n- pasta\n\n## Directions\n1. Boil.", dTag)

    private fun open(dTag: String = "pasta") = vm.loadArticle(30023, cook, dTag, events, recipes, relays.pool)

    private fun awaitRecipe() = runBlocking { withTimeout(20_000) { vm.isRecipe.first { it } } }

    @Test
    fun recipeOnThePhone_opensAsARecipe() {
        events.cacheEvent(recipe())
        open()
        awaitRecipe()
        assertNull("a recipe must not be shown as an article", vm.article.value)
    }

    /** nostr.wine is only one of the recipe relays, not one the article request uses here. */
    @Test
    fun recipeOnlyOnARecipeRelay_isFoundAndOpensAsARecipe() {
        val dTag = "https://example.com/pasta?a=b"
        relays.events += "nostr.wine" to recipe(dTag)
        open(dTag)
        awaitRecipe()
        assertNull(vm.article.value)
    }

    /** The tag alone doesn't make it a recipe. */
    @Test
    fun articleAboutCooking_staysAnArticle() {
        val article = event("How I learned to cook.")
        events.cacheEvent(article)
        open()
        runBlocking { withTimeout(20_000) { vm.isLoading.first { !it } } }
        assertEquals(article, vm.article.value)
        assertFalse(vm.isRecipe.value)
    }

    @Test
    fun nothingFound_stopsLoading() {
        open()
        runBlocking { withTimeout(20_000) { vm.isLoading.first { !it } } }
        assertNull(vm.article.value)
        assertFalse(vm.isRecipe.value)
    }
}
