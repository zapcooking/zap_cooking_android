package cooking.zap.app.viewmodel

import androidx.lifecycle.viewModelScope
import cooking.zap.app.bites.BiteRelays
import cooking.zap.app.bites.BitesFeed
import cooking.zap.app.bites.HiddenBites
import cooking.zap.app.fresh.FreshReaderRules
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Made-up relays and clips. */
@OptIn(ExperimentalCoroutinesApi::class)
class BitesViewModelTest {
    private val now = 1_800_000_000L
    private val ana = "a1".repeat(32)
    private val ben = "b2".repeat(32)

    @Volatile private var relay: BiteRelays = BiteRelays { _, _, _ -> BiteRelays.Answer(emptyList()) }
    @Volatile private var blocked = emptySet<String>()
    @Volatile private var recipeFound = false
    private val rulesChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val reported = MutableStateFlow<Set<String>>(emptySet())
    private var hiddenAsked = 0
    private val retries = ArrayList<Boolean>()
    private var recipeAsked = 0
    private val vm = BitesViewModel()

    @Before fun up() = Dispatchers.setMain(Dispatchers.Default.limitedParallelism(1))
    @After fun down() {
        // Or the screen goes on reading without a main thread, and a later test gets the blame.
        runBlocking { vm.viewModelScope.coroutineContext.job.cancelAndJoin() }
        Dispatchers.resetMain()
    }

    private val sources = BitesViewModel.Sources(
        feed = { scope, retry ->
            retries += retry
            BitesFeed(
                scope, { url, filters, timeoutMs -> relay.ask(url, filters, timeoutMs) }, MutableStateFlow(HiddenBites.NONE),
                listOf(BitesFeed.Source("wss://a.example", listOf("foodstr"))), { now }, graceMs = 20,
            )
        },
        refreshHidden = { hiddenAsked++ },
        rules = { FreshReaderRules(isUserBlocked = { it in blocked }) },
        rulesChanged = rulesChanged,
        reported = reported,
        hasRecipe = { recipeAsked++; recipeFound },
    )

    private fun clip(n: Int, by: String = ana, vararg tags: List<String>) = NostrEvent(
        n.toString(16).padStart(64, '0'), by, now - n, 34236,
        listOf(listOf("d", "c$n"), listOf("t", "foodstr"), listOf("imeta", "url https://v.example/$n.mp4", "m video/mp4")) + tags, "", "",
    )

    /** Answers clip requests a page of [size] at a time, newest first. */
    private fun holds(clips: List<NostrEvent>, size: Int = 3) = BiteRelays { _, filters, _ ->
        BiteRelays.Answer(filters.flatMap { f ->
            if (f.tTags == null) emptyList() else clips.filter { it.created_at <= f.until!! }.take(size)
        })
    }

    private suspend fun onMain(what: () -> Unit) = withContext(Dispatchers.Main) { what() }
    private suspend fun until(what: (BitesUi) -> Boolean) = withTimeout(10_000) { vm.ui.first(what) }
    private val BitesUi.ids get() = bites.map { it.event.id }

    @Test fun `clips are read a few ahead, and more as the cook goes on`() = runBlocking {
        val clips = (1..40).map { clip(it) }
        relay = holds(clips)
        onMain { vm.open(sources) }
        until { it.bites.size >= 5 }
        delay(300)
        val first = vm.ui.value.bites.size
        assertTrue("$first", first in 5..15)
        onMain { vm.showing(first - 1) }
        until { it.bites.size >= first + 4 }
        onMain { vm.showing(39) }
        assertEquals(clips.map { it.id }, until { it.ended }.ids)
    }

    @Test fun `reading goes on past clips the cook muted`() = runBlocking {
        blocked = setOf(ben)
        val mine = (31..33).map { clip(it) }
        relay = holds((1..30).map { clip(it, by = ben) } + mine)
        onMain { vm.open(sources) }
        assertEquals(mine.map { it.id }, until { it.ended }.ids)
    }

    @Test fun `blocking takes all of that creator's clips away at once`() = runBlocking {
        relay = holds(listOf(clip(1), clip(2, by = ben), clip(3), clip(4, by = ben)), size = 10)
        onMain { vm.open(sources) }
        until { it.bites.size == 4 && it.ended }
        blocked = setOf(ben)
        rulesChanged.emit(Unit)
        assertEquals(setOf(ana), until { it.bites.size == 2 }.bites.map { it.event.pubkey }.toSet())
        blocked = setOf(ana, ben)
        rulesChanged.emit(Unit)
        assertTrue("clips were found, so this isn't an empty Bites", until { it.bites.isEmpty() }.found)
    }

    @Test fun `a reported clip leaves at once, and stays out after it is edited and Bites starts over`() = runBlocking {
        val clips = listOf(clip(1), clip(2), clip(3, by = ben))
        relay = holds(clips, size = 10)
        onMain { vm.open(sources) }
        until { it.bites.size == 3 && it.ended }
        reported.value = setOf(clips[0].id, "34236:$ana:c1")
        assertEquals(listOf(clips[1].id, clips[2].id), until { it.bites.size == 2 }.ids)
        relay = holds(listOf(clips[0].copy(id = "f".repeat(64), created_at = now), clips[1], clips[2]), size = 10)
        onMain { vm.load() }
        assertEquals("the creator's other clips stay", listOf(clips[1].id, clips[2].id), until { it.ended }.ids)
    }

    @Test fun `a clip without an address is hidden by its id`() = runBlocking {
        val short = clip(1).copy(kind = 22)
        relay = holds(listOf(short, clip(2)), size = 10)
        reported.value = setOf(short.id)
        onMain { vm.open(sources) }
        assertEquals(listOf(clip(2).id), until { it.ended }.ids)
    }

    @Test fun `a clip that can't play leaves until Bites starts over`() = runBlocking {
        val clips = listOf(clip(1), clip(2))
        relay = holds(clips)
        onMain { vm.open(sources) }
        val key = until { it.bites.size == 2 }.bites[0].key
        onMain { vm.skip(key) }
        assertEquals(listOf(clips[1].id), until { it.bites.size == 1 }.ids)
        onMain { vm.load() }
        until { it.bites.size == 2 }
        assertEquals(listOf(false, true), retries)
    }

    @Test fun `coming back keeps the list, and asks for the hidden list again`() = runBlocking {
        relay = holds(listOf(clip(1)))
        onMain { vm.open(sources) }
        until { it.ended }
        onMain { vm.open(sources) }
        assertEquals(1, vm.ui.value.bites.size)
        assertEquals(1, retries.size)
        onMain { assertEquals(2, hiddenAsked) }
    }

    @Test fun `no answer is told apart from no clips`() = runBlocking {
        relay = BiteRelays { _, _, _ -> BiteRelays.Answer(emptyList(), finished = false) }
        onMain { vm.open(sources) }
        assertFalse(until { it.ended }.answered)
        relay = holds(emptyList())
        onMain { vm.load() }
        val ui = until { it.ended }
        assertTrue(ui.answered)
        assertFalse(ui.found)
    }

    @Test fun `a recipe that wasn't found is looked for again, and one that was isn't`() = runBlocking {
        onMain { vm.open(sources) }
        val clip = clip(1, ana, listOf("a", "30023:$ben:soup"))
        assertNull(vm.recipeOf(clip))
        recipeFound = true
        assertEquals("30023:$ben:soup", vm.recipeOf(clip)?.value)
        assertEquals("30023:$ben:soup", vm.recipeOf(clip)?.value)
        assertEquals(2, recipeAsked)
        assertNull("no recipe linked", vm.recipeOf(clip(2)))
        assertEquals(2, recipeAsked)
    }
}
