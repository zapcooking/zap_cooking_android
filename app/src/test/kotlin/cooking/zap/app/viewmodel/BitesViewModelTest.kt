package cooking.zap.app.viewmodel

import androidx.lifecycle.viewModelScope
import cooking.zap.app.bites.BiteRelays
import cooking.zap.app.bites.BitesFeed
import cooking.zap.app.bites.FreshCooks
import cooking.zap.app.bites.HiddenBites
import cooking.zap.app.fresh.FreshReaderRules
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CompletableDeferred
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

    // Bites as a tab: only clips from cooks in Fresh.

    private val me = "c3".repeat(32)
    @Volatile private var inFresh: Set<String>? = emptySet()
    @Volatile private var account: String? = me
    @Volatile private var clock = 1_000_000_000L
    /** Holds the Fresh relay's answer back until it's completed. */
    @Volatile private var gate: CompletableDeferred<Unit>? = null
    private val asked = java.util.Collections.synchronizedList(ArrayList<List<String>>())
    private val cooks = FreshCooks(
        FakeSharedPreferences(),
        {
            asked.add(it)
            gate?.await()
            inFresh ?: throw java.io.IOException("busy")
        },
        { clock },
    )
    private val tab = sources.let {
        BitesViewModel.Sources(
            it.feed, it.refreshHidden, it.rules, it.rulesChanged, it.reported, it.hasRecipe,
            cooks = cooks, account = { account }, clock = { clock },
        )
    }
    private val hour = 60 * 60 * 1000L

    @Test fun `the tab shows only cooks in Fresh, and reads on past the others`() = runBlocking {
        inFresh = setOf(ana)
        val hers = (31..33).map { clip(it) }
        relay = holds((1..30).map { clip(it, by = ben) } + hers)
        onMain { vm.visit(tab) }
        val ui = until { it.ended }
        assertEquals(hers.map { it.id }, ui.ids)
        assertFalse(ui.failed)
        assertFalse(ui.notInFresh)
    }

    @Test fun `nobody in Fresh is an empty Bites, and a failed lookup isn't`() = runBlocking {
        relay = holds(listOf(clip(1), clip(2, by = ben)))
        onMain { vm.visit(tab) }
        val empty = until { it.ended }
        assertEquals(emptyList<String>(), empty.ids)
        assertFalse("the end message would say you've seen them all", empty.found)
        assertFalse(empty.failed)

        inFresh = null
        clock += hour
        onMain { vm.load() }
        val failed = until { it.ended && it.lookupFailed }
        assertEquals(emptyList<String>(), failed.ids)
        assertTrue(failed.failed)

        inFresh = setOf(ana)
        onMain { vm.tryAgain() }
        assertEquals(listOf(clip(1).id), until { it.ended && it.bites.isNotEmpty() }.ids)
    }

    @Test fun `trying again after half an answer keeps the clips that are here`() = runBlocking {
        inFresh = setOf(ana)
        relay = holds(listOf(clip(1)))
        onMain { vm.visit(tab) }
        until { it.ended }
        inFresh = null
        relay = holds(listOf(clip(1), clip(2, by = ben)), size = 10)
        onMain { vm.load() }
        assertEquals(listOf(clip(1).id), until { it.failed }.ids)
        val loads = retries.size
        inFresh = setOf(ana, ben)
        val held = CompletableDeferred<Unit>().also { gate = it }
        onMain { vm.tryAgain() }
        assertEquals("the message goes at once", listOf(clip(1).id), until { it.checking && !it.failed }.ids)
        held.complete(Unit)
        assertEquals(listOf(clip(1).id, clip(2).id), until { it.bites.size == 2 && it.ended }.ids)
        assertEquals(loads, retries.size)
    }

    @Test fun `creators see their own clip, and the label only after a clear no`() = runBlocking {
        relay = holds(listOf(clip(1, by = me), clip(2, by = ben)), size = 10)
        onMain { vm.visit(tab) }
        val ui = until { it.ended && it.notInFresh }
        assertEquals(listOf(clip(1).id), ui.ids)

        clock += hour
        inFresh = null
        onMain { vm.load() }
        val failed = until { it.failed }
        assertEquals(listOf(clip(1).id), failed.ids)
        assertFalse("we don't know", failed.notInFresh)

        inFresh = setOf(me)
        onMain { vm.tryAgain() }
        assertFalse("in Fresh now", until { it.ended && !it.failed }.notInFresh)

        account = ana
        onMain { vm.visit(tab) }
        assertEquals("another account", listOf(clip(1).id), until { it.ended }.ids)
        inFresh = emptySet()
        clock += hour
        onMain { vm.load() }
        val other = until { it.ended && !it.found }
        assertEquals(emptyList<String>(), other.ids)
        assertFalse(other.notInFresh)
    }

    @Test fun `someone who left Fresh is gone after the next check, but not in the middle of a clip`() = runBlocking {
        inFresh = setOf(ana, ben)
        val clips = listOf(clip(1), clip(2, by = ben), clip(3, by = ben))
        relay = holds(clips, size = 10)
        var visit = 0
        onMain { visit = vm.visit(tab) }
        val keys = until { it.ended && it.bites.size == 3 }.bites.map { it.key }
        onMain { vm.showing(1, keys) }
        inFresh = setOf(ana)
        clock += hour
        onMain { vm.leave(visit); vm.visit(tab) }
        assertEquals(keys.take(2), until { it.bites.size == 2 }.bites.map { it.key })
        onMain { vm.showing(0, keys) }
        assertEquals(keys.take(1), until { it.bites.size == 1 }.bites.map { it.key })
    }

    @Test fun `coming back within an hour keeps the clip, and later or as someone else starts over`() = runBlocking {
        inFresh = setOf(ana)
        relay = holds((1..3).map { clip(it) }, size = 10)
        var visit = 0
        onMain { visit = vm.visit(tab) }
        val keys = until { it.ended && it.bites.size == 3 }.bites.map { it.key }
        onMain { vm.showing(2, keys); vm.leave(visit) }
        clock += hour - 1
        onMain { vm.visit(tab); assertEquals(2, vm.lastPage()) }
        assertEquals(1, retries.size)
        // An hour on screen isn't an hour away.
        clock += 2 * hour
        onMain { visit = vm.visit(tab) }
        assertEquals(1, retries.size)
        onMain { vm.leave(visit) }
        clock += hour
        onMain { vm.visit(tab); assertNull(vm.lastPage()) }
        assertEquals(2, retries.size)
        account = ben
        onMain { vm.visit(tab) }
        assertEquals(3, retries.size)
    }

    @Test fun `coming back to the page after the last clip, or to what took a clip's place`() = runBlocking {
        inFresh = setOf(ana, ben)
        relay = holds(listOf(clip(1), clip(2), clip(3, by = ben)), size = 10)
        var visit = 0
        onMain { visit = vm.visit(tab) }
        val keys = until { it.ended && it.bites.size == 3 }.bites.map { it.key }
        onMain {
            vm.showing(3, keys)
            vm.leave(visit)
        }
        clock += hour - 1
        onMain { visit = vm.visit(tab); assertEquals("you've seen them all", 3, vm.lastPage()) }

        onMain { vm.showing(1, keys); vm.skip(keys[1]) }
        until { it.bites.size == 2 }
        onMain { assertEquals("the next clip", 1, vm.lastPage()) }

        // The last clip leaves while the cook is away from the end page, and another one comes back.
        onMain { vm.showing(2, listOf(keys[0], keys[1])); assertEquals("the first one not seen", 1, vm.lastPage()) }
        onMain { vm.showing(2, listOf(keys[0], keys[2])) }
        blocked = setOf(ben)
        rulesChanged.emit(Unit)
        until { it.bites.size == 1 }
        onMain { assertEquals("still the end", 1, vm.lastPage()) }
    }

    @Test fun `a screen that is still fading out doesn't end the next visit`() = runBlocking {
        inFresh = setOf(ana)
        relay = holds(listOf(clip(1)))
        var old = 0
        var visit = 0
        onMain {
            old = vm.visit(tab)
            vm.leave(old)
            visit = vm.visit(tab)
            vm.leave(old)
        }
        until { it.ended }
        clock += 50 * 60 * 1000
        onMain { vm.leave(visit) }
        clock += 15 * 60 * 1000
        onMain { vm.visit(tab) }
        assertEquals("away for 15 minutes, not 65", 1, retries.size)
    }

    @Test fun `while creators are being asked about, it doesn't read on or say it's the end`() = runBlocking {
        inFresh = setOf(ana)
        val held = CompletableDeferred<Unit>().also { gate = it }
        val pages = java.util.concurrent.atomic.AtomicInteger()
        val clips = holds((1..30).map { clip(it, by = ben) } + clip(31))
        relay = BiteRelays { url, filters, timeout ->
            pages.incrementAndGet()
            clips.ask(url, filters, timeout)
        }
        onMain { vm.visit(tab) }
        until { it.checking }
        delay(300)
        assertTrue("${pages.get()} of 11 pages", pages.get() in 1..4)
        assertFalse(vm.ui.value.ended)
        held.complete(Unit)
        assertEquals(listOf(clip(31).id), until { it.ended }.ids)
    }

    @Test fun `creators start at the newest clip, not at their own while others are being asked about`() = runBlocking {
        inFresh = setOf(ana)
        val held = CompletableDeferred<Unit>().also { gate = it }
        relay = holds(listOf(clip(1), clip(2, by = me), clip(3, by = ben), clip(4, by = me)), size = 10)
        onMain { vm.visit(tab) }
        until { it.checking }
        delay(100)
        assertEquals("nothing to start at yet", emptyList<String>(), vm.ui.value.ids)
        held.complete(Unit)
        assertEquals(listOf(clip(1).id, clip(2).id, clip(4).id), until { it.bites.isNotEmpty() }.ids)

        inFresh = null
        clock += 25 * hour
        onMain { vm.load() }
        assertEquals("their own, once nobody can say", listOf(clip(2).id, clip(4).id), until { it.failed }.ids)
    }

    @Test fun `starting over, an old yes doesn't show a clip before the new answer`() = runBlocking {
        inFresh = setOf(ana)
        relay = holds(listOf(clip(1)))
        onMain { vm.visit(tab) }
        until { it.ended && it.bites.size == 1 }
        val held = CompletableDeferred<Unit>().also { gate = it }
        inFresh = emptySet()
        clock += hour
        asked.clear()
        onMain { vm.load() }
        withTimeout(10_000) { while (asked.isEmpty()) delay(10) }
        delay(100)
        assertTrue(vm.ui.value.bites.isEmpty())
        held.complete(Unit)
        assertTrue(until { it.ended }.bites.isEmpty())
    }

    @Test fun `muted creators aren't asked about`() = runBlocking {
        blocked = setOf(ben)
        inFresh = setOf(ana)
        relay = holds(listOf(clip(1), clip(2, by = ben)), size = 10)
        onMain { vm.visit(tab) }
        assertEquals(1, until { it.ended }.bites.size)
        assertEquals(setOf(ana), asked.flatten().toSet())
    }

    @Test fun `with the tab off Bites is open to everyone`() = runBlocking {
        relay = holds(listOf(clip(1), clip(2, by = ben)), size = 10)
        onMain { vm.open(sources) }
        val ui = until { it.ended }
        assertEquals(2, ui.bites.size)
        assertFalse(ui.notInFresh || ui.lookupFailed || ui.checking)
        assertTrue(asked.isEmpty())
    }
}
