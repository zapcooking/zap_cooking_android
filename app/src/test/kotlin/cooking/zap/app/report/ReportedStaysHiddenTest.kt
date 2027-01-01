package cooking.zap.app.report

import android.content.Context
import android.content.ContextWrapper
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.RecipeRepository
import cooking.zap.app.viewmodel.FakeSharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** After a report, relays still send the same recipe or article, and later its edits. All made up. */
class ReportedStaysHiddenTest {
    private val files = HashMap<String, FakeSharedPreferences>()
    private val folder = kotlin.io.path.createTempDirectory("reported").toFile().also { it.deleteOnExit() }
    private val context: Context = object : ContextWrapper(null) {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
        override fun getFilesDir() = folder
    }
    private val keys = Keys.generate()
    private val author = keys.pubkey.toHex()
    private val reported = ReportedPosts.of(context)
    private val events = EventRepository().also {
        it.deletedEventsRepo = DeletedEventsRepository(context, "one", reported)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relays = FakeRelays()
    private val recipes = RecipeRepository(relays.pool, events, SubscriptionManager(relays.pool), scope)

    private val soup = recipe("soup", 1_700_000_000L)
    private val editedSoup = recipe("soup", 1_700_000_500L)
    private val bread = recipe("bread", 1_700_000_100L)

    @After
    fun down() {
        scope.cancel()
        relays.close()
    }

    private fun longForm(name: String, at: Long, content: String, vararg tags: List<String>) =
        NostrEvent.create(keys.privkey, keys.pubkey, 30023, content, listOf(listOf("d", name), listOf("title", name)) + tags, at)

    private fun recipe(name: String, at: Long) =
        longForm(name, at, "## Ingredients\n- water\n\n## Directions\n1. Boil at $at.", listOf("t", "zapcooking"))

    private fun report(event: NostrEvent) {
        reported.hide(event.id, ReportedPosts.addressOf(event))
        events.removeEvent(event.id)
    }

    private fun EventRepository.feedIsEmpty() = getNewestFeedEventTimestamp() == null

    @Test
    fun `the recipe page doesn't get it from a relay again`() = runBlocking {
        events.cacheEvent(soup)
        events.cacheEvent(bread)
        assertNotNull(recipes.requestRecipe(author, "soup"))
        report(soup)
        relays.events += listOf("*" to soup, "*" to editedSoup)
        assertNull(recipes.requestRecipe(author, "soup"))
        assertTrue("it isn't even asked for", relays.requests.isEmpty())
        assertNotNull(recipes.requestRecipe(author, "bread"))
    }

    @Test
    fun `packs, cookbooks, the planner and grocery lists don't get it either`() = runBlocking {
        relays.events += listOf("*" to soup, "*" to editedSoup, "*" to bread)
        report(soup)
        assertNull(recipes.requestRecipeEventByCoordinate(30023, author, "soup"))
        assertEquals(bread.id, recipes.requestRecipeEventByCoordinate(30023, author, "bread")?.id)
    }

    @Test
    fun `it doesn't return to the author's Recipes tab, and the others are there`() = runBlocking {
        relays.events += listOf("*" to soup, "*" to editedSoup, "*" to bread)
        report(soup)
        recipes.loadProfileAuthoredRecipes(author)
        withTimeout(30_000) { recipes.isProfileAuthoredLoading.first { !it } }
        assertEquals(listOf("bread"), recipes.profileAuthoredRecipes.value.map { it.dTag })
    }

    @Test
    fun `an edited article doesn't return to a feed`() {
        val article = longForm("story", 1_700_000_000L, "first")
        val edited = longForm("story", 1_700_000_500L, "second")
        events.addEvent(article)
        assertFalse(events.feedIsEmpty())
        report(article)
        assertTrue(events.feedIsEmpty())

        events.addEvent(article)
        events.addEvent(edited)
        assertTrue(events.feedIsEmpty())
        // Another screen can have kept a copy, and a feed can be rebuilt from those.
        events.cacheEvent(edited)
        events.rebuildFeedFromCache(sinceTimestamp = 0)
        assertTrue(events.feedIsEmpty())

        events.addEvent(longForm("other story", 1_700_000_100L, "third"))
        assertFalse(events.feedIsEmpty())
    }

    @Test
    fun `a recipe card already on screen knows it was reported, also after an edit`() {
        assertFalse(RecipeParser.parse(soup).isIn(reported.hidden.value))
        report(soup)
        assertTrue(RecipeParser.parse(soup).isIn(reported.hidden.value))
        assertTrue(RecipeParser.parse(editedSoup).isIn(reported.hidden.value))
        assertFalse(RecipeParser.parse(bread).isIn(reported.hidden.value))
    }

    @Test
    fun `a search relay that sends it again, or its edit, adds nothing to the results`() {
        val results = listOf(soup, editedSoup, bread).map { RecipeParser.parse(it) }
        assertEquals(3, results.withoutReported(reported.hidden.value).size)
        report(soup)
        assertEquals(listOf("bread"), results.withoutReported(reported.hidden.value).map { it.dTag })
    }

    @Test
    fun `whoever watches the reports hears of a new one`() {
        val before = recipes.reportedHere.value
        report(soup)
        assertEquals(setOf(soup.id, "30023:$author:soup"), recipes.reportedHere.value - before)
    }
}
