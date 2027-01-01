package cooking.zap.app.viewmodel

import cooking.zap.app.api.MealPlanResult
import cooking.zap.app.mealplan.MealPlanGeneration
import cooking.zap.app.mealplan.Schema
import cooking.zap.app.mealplan.SlotEligibility
import cooking.zap.app.nostr.FakeNip98Signer
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NourishParser
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.FakeRelays.Mode
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MealPlanCandidateSource
import cooking.zap.app.repo.NourishRepository
import cooking.zap.app.repo.RecipeBookmarkRepository
import cooking.zap.app.repo.RecipePackRepository
import cooking.zap.app.repo.RecipeRepository
import cooking.zap.app.viewmodel.RecipeDetailViewModel.NourishUi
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Issue #345, through the real repositories and relay pool. A relay that stays silent,
 * refuses or is down hasn't said "there is none".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CouldNotLoadTest {
    private val ownWork = OwnWork(this)
    private val keys = Keys.generate()
    private val me = keys.pubkey.toHex()
    private val cookKeys = Keys.generate()
    private val cook = cookKeys.pubkey.toHex()
    private val week = "2026-W29"
    private val pantry = RelayConfig.MEMBERS_RELAY.removePrefix("wss://")
    private val source = MealPlanGeneration.RecipeSource.ALL

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var relays: FakeRelays
    private lateinit var recipes: RecipeRepository
    private lateinit var bookmarks: RecipeBookmarkRepository
    private lateinit var candidates: MealPlanCandidateSource
    private lateinit var subs: SubscriptionManager
    private lateinit var events: EventRepository
    private val cheffy = CheffyPlanViewModel()

    @Before
    fun up() {
        // Not a test dispatcher: its clock stands still, so no timeout would ever end.
        Dispatchers.setMain(Dispatchers.Default)
        relays = FakeRelays()
        subs = SubscriptionManager(relays.pool)
        events = EventRepository()
        recipes = RecipeRepository(relays.pool, events, subs, scope)
        bookmarks = RecipeBookmarkRepository(
            relayPool = relays.pool, outboxRouter = relays.outboxRouter(), eventRepo = events,
            subManager = subs, scope = scope, userPubkeyProvider = { me }, signerProvider = { null },
        )
        candidates = MealPlanCandidateSource(recipes, events, bookmarks, relays.pool, subs, scope)
        cheffy.open(week, signedIn = true, readOnly = false)
    }

    @After
    fun down() {
        cheffy.cancelInFlight()
        ownWork.of(cheffy)
        ownWork.of("scope", scope)
        ownWork.cancel()
        relays.close()
        ownWork.endThenResetMain()
    }

    private fun event(kind: Int, author: String, content: String, vararg tags: List<String>) =
        if (author == cook) NostrEvent.create(cookKeys.privkey, cookKeys.pubkey, kind, content, tags.toList())
        else NostrEvent.createUnsigned(author, kind, content, tags.toList()).withSignature("0".repeat(128))

    private fun recipe(dTag: String, author: String = cook) = event(
        30023, author, "## Ingredients\n- pasta\n\n## Directions\n1. Boil.",
        listOf("d", dTag), listOf("title", "Pasta"), listOf("t", "zapcooking"), listOf("t", "dinner"),
    )

    /** Really signed: a member's own list is checked before it's used. */
    private fun savedList(vararg dTags: String) = NostrEvent.create(
        keys.privkey, keys.pubkey, 30001, "",
        listOf(listOf("d", RecipeBookmarkRepository.DEFAULT_LIST_DTAG)) + dTags.map { listOf("a", "30023:$cook:$it") },
    )

    /** Runs Plan with Cheffy for dinners, up to the point of sending. Returns the recipes it would send. */
    private fun plan(from: MealPlanGeneration.RecipeSource = source): List<String> = runBlocking {
        var sent = emptyList<String>()
        cheffy.setSource(from)
        assertEquals("the source can only change on the form", from, cheffy.state.value.source)
        withTimeout(60_000) {
            cheffy.generateOnce(
                plan = Schema.createEmptyMealPlan(week),
                pubkey = me,
                signer = FakeNip98Signer(me),
                discover = { src, pk -> candidates.collect(src, pk, Int.MAX_VALUE) },
                request = { req, _, _ ->
                    sent = req.candidates.map { it.a }
                    MealPlanResult.Ok(emptyList())
                },
            )
        }
        sent
    }

    private fun message() = cheffy.state.value.message
    private val none = SlotEligibility.noEligibleRecipesMessage(listOf("dinner"))
    private val notLoaded = "Cheffy couldn't load your recipes. Check your connection and try again."

    // ---- 1. Recipes with a colon in their d-tag ------------------------------

    @Test
    fun cheffy_usesARecipeWithAColonInItsDTag() {
        relays.events += "*" to recipe("https://example.com/pasta")
        assertEquals(listOf("30023:$cook:https://example.com/pasta"), plan())
    }

    @Test
    fun cheffy_leavesOutARecipeWithABadSignature() {
        relays.events += "*" to recipe("pasta")
        relays.events += "*" to recipe("soup").withSignature("0".repeat(128))
        assertEquals(listOf("30023:$cook:pasta"), plan(MealPlanGeneration.RecipeSource.EXPLORE))
    }

    // ---- 2. Recipes that couldn't be loaded ----------------------------------

    @Test
    fun cheffy_relaysAnswerWithNone_saysNoneWereFound() {
        assertEquals(emptyList<String>(), plan())
        assertEquals(none, message())
    }

    @Test
    fun cheffy_relaysSilent_saysRecipesWereNotLoaded_andTryAgainWorks() {
        relays.all = Mode.SILENT
        plan(MealPlanGeneration.RecipeSource.SAVED)
        assertEquals(CheffyPlanViewModel.Phase.ERROR, cheffy.state.value.phase)
        assertEquals(notLoaded, message())

        relays.all = Mode.ANSWERS
        relays.events += "*" to recipe("pasta")
        relays.events += "*" to savedList("pasta")
        assertEquals(listOf("30023:$cook:pasta"), plan(MealPlanGeneration.RecipeSource.SAVED))
    }

    @Test
    fun cheffy_relaysRefuse_saysRecipesWereNotLoaded() {
        relays.all = Mode.REFUSES
        plan()
        assertEquals(notLoaded, message())
    }

    @Test
    fun cheffy_onlySavedRecipesFail_saysRecipesWereNotLoaded() {
        bookmarks.applyEvent(savedList("pasta"))
        relays.all = Mode.SILENT
        plan(MealPlanGeneration.RecipeSource.SAVED)
        assertEquals(notLoaded, message())
    }

    @Test
    fun cheffy_oneSilentRelay_doesNotLoseASavedRecipeAnotherOneSent() {
        // Connect first. A new connection is asked twice, and its extra answer stands in for the silent relay's.
        plan(MealPlanGeneration.RecipeSource.EXPLORE)
        cheffy.backToForm()
        bookmarks.applyEvent(savedList("pasta"))
        relays.events += "*" to recipe("pasta")
        relays.modes["nos.lol"] = Mode.SILENT
        assertEquals(listOf("30023:$cook:pasta"), plan(MealPlanGeneration.RecipeSource.SAVED))
    }

    /** Another search has just asked every relay, and none has connected yet. */
    private fun relaysAreConnecting() {
        relays.connectMs = 1_000
        val urls = RelayConfig.ARTICLES_RELAYS + RelayConfig.DEFAULT_INDEXER_RELAYS + RelayConfig.DEFAULTS.map { it.url }
        for (url in urls.toSet()) relays.pool.sendToRelayOrEphemeral(url, """["REQ","other",{"kinds":[1],"limit":1}]""")
    }

    @Test
    fun cheffy_relaysStillConnecting_waitsForRecipes() {
        relays.events += "*" to recipe("pasta")
        relaysAreConnecting()
        assertEquals(listOf("30023:$cook:pasta"), plan(MealPlanGeneration.RecipeSource.EXPLORE))
    }

    @Test
    fun cheffy_relaysStillConnecting_waitsForSavedLists() {
        relaysAreConnecting()
        plan(MealPlanGeneration.RecipeSource.SAVED)
        assertEquals("they answered that there are no lists", none, message())
    }

    @Test
    fun cheffy_relaysStillConnecting_waitsForASavedRecipe() {
        bookmarks.applyEvent(savedList("pasta"))
        relays.events += "*" to recipe("pasta")
        relaysAreConnecting()
        assertEquals(listOf("30023:$cook:pasta"), plan(MealPlanGeneration.RecipeSource.SAVED))
    }

    // ---- 3. The Nourish button -----------------------------------------------

    private fun nourish(mode: Mode, score: String? = null, canSign: Boolean = true): NourishUi = runBlocking {
        relays.modes[pantry] = mode
        relays.events += "*" to recipe("pasta")
        if (score != null) {
            relays.events += pantry to event(
                NourishParser.KIND, NourishParser.SERVICE_PUBKEY, score,
                listOf("d", NourishParser.dTag(cook, "pasta")),
            )
        }
        val vm = ownWork.of(RecipeDetailViewModel())
        vm.load(cook, "pasta", recipes, NourishRepository(relays.pool), hasSigningKey = canSign)
        withTimeout(60_000) { vm.nourishUi.first { it != NourishUi.Loading } }
    }

    private val score = """{"overall":{"score":7,"label":"Strong"},"gut":{"score":5},"improvements":[]}"""

    @Test
    fun nourish_pantryHasNone_offersScoring() {
        assertEquals(NourishUi.NotScored, nourish(Mode.ANSWERS))
    }

    @Test
    fun nourish_pantryHasNone_accountCannotSign_showsNothing() {
        assertEquals(NourishUi.Hidden, nourish(Mode.ANSWERS, canSign = false))
    }

    @Test
    fun nourish_pantryHasOne_showsIt() {
        assertTrue(nourish(Mode.ANSWERS, score) is NourishUi.Scored)
    }

    @Test
    fun nourish_pantrySilent_doesNotOfferScoring() {
        assertEquals(NourishUi.Hidden, nourish(Mode.SILENT, score))
    }

    @Test
    fun nourish_pantryRefuses_doesNotOfferScoring() {
        assertEquals(NourishUi.Hidden, nourish(Mode.REFUSES, score))
    }

    @Test
    fun nourish_pantryDown_doesNotOfferScoring() {
        assertEquals(NourishUi.Hidden, nourish(Mode.DOWN, score))
    }

    @Test
    fun nourish_unreadableScore_doesNotOfferScoring() {
        assertEquals(NourishUi.Hidden, nourish(Mode.ANSWERS, "not a score"))
    }

    // ---- 4. Explore page lists aren't recipe packs ---------------------------

    @Test
    fun packs_discoverLeavesOutExplorePageLists() = runBlocking {
        fun list(dTag: String, author: String, vararg t: String) = event(
            30004, author, "", listOf("d", dTag), listOf("title", dTag), listOf("a", "30023:$cook:pasta"),
            *t.map { listOf("t", it) }.toTypedArray(),
        )
        val org = RecipePackRepository.OFFICIAL_PACKS_PUBKEY
        relays.events += "*" to list("explore-hero", org)
        relays.events += "*" to list("explore-reads", org, "zap-cooking", "recipe-pack")
        relays.events += "*" to list("weeknights", org)
        relays.events += "*" to list("lets-explore-soup", cook, "zap-cooking", "recipe-pack")

        val packs = RecipePackRepository(relays.pool, relays.outboxRouter(org), events, subs, scope, isGenuine = { it.pubkey == org || it.verifySignature() })
        packs.loadDiscover()
        withTimeout(60_000) {
            packs.isDiscoverLoading.first { it }
            packs.isDiscoverLoading.first { !it }
        }
        assertEquals(setOf("weeknights", "lets-explore-soup"), packs.discoverPacks.value.map { it.dTag }.toSet())
    }

    // ---- ZC-SEC-127: only a pack with a good signature counts -------------------

    private fun packTags(title: String) = listOf(
        listOf("d", "soups"), listOf("title", title), listOf("a", "30023:$cook:pasta"),
        listOf("t", "zap-cooking"), listOf("t", "recipe-pack"),
    )
    private val pack = NostrEvent.create(cookKeys.privkey, cookKeys.pubkey, 30004, "", packTags("Soups"), 1_000)
    private val badPack = NostrEvent.createUnsigned(cook, 30004, "", packTags("Sand"), 2_000).withSignature("0".repeat(128))

    private fun packs() = RecipePackRepository(relays.pool, relays.outboxRouter(cook), events, subs, scope)

    private suspend fun RecipePackRepository.discovered(): List<String> {
        loadDiscover()
        withTimeout(60_000) {
            isDiscoverLoading.first { it }
            isDiscoverLoading.first { !it }
        }
        return discoverPacks.value.map { it.title }
    }

    @Test
    fun packs_newerCopyWithABadSignature_theRealPackIsUsed() = runBlocking {
        relays.events += listOf("nos.lol" to badPack, "relay.primal.net" to pack)
        assertEquals(pack.id, packs().requestPackEvent(cook, "soups")?.id)
        assertEquals(pack.id, events.findAddressableEvent(30004, cook, "soups")?.id)
    }

    @Test
    fun packs_newerCopyWithABadSignature_theRealPackIsListed() = runBlocking {
        relays.events += listOf("nos.lol" to badPack, "relay.primal.net" to pack)
        assertEquals(listOf("Soups"), packs().discovered())
        assertEquals(pack.id, events.findAddressableEvent(30004, cook, "soups")?.id)
    }

    @Test
    fun packs_badCopyInMemory_theRealPackIsUsed() = runBlocking {
        events.cacheEvent(badPack)
        relays.events += "nos.lol" to pack
        assertEquals(pack.id, packs().requestPackEvent(cook, "soups")?.id)
    }

    @Test
    fun packs_onlyACopyWithABadSignature_isNotFound() = runBlocking {
        relays.events += "*" to badPack
        val packs = packs()
        assertEquals(null, packs.requestPackEvent(cook, "soups"))
        assertEquals(emptyList<String>(), packs.discovered())
        assertEquals(null, events.findAddressableEvent(30004, cook, "soups"))
    }
}
