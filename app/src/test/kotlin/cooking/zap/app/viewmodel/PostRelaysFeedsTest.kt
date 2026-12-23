package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.PostRelays
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.ProfileRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Hashtag pages, OnlyFood, trending and For You on the relays that replaced nostrarchives. */
@OptIn(ExperimentalCoroutinesApi::class)
class PostRelaysFeedsTest {
    private val primal = "relay.primal.net"
    private val ditto = "relay.ditto.pub"
    // Older than the six hours OnlyFood's untagged search covers, so only the hashtag request finds these.
    private val now = System.currentTimeMillis() / 1000 - 100_000
    private val cook = Keys.generate()
    private val muted = Keys.generate()

    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("post-relays").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
        override fun getFilesDir(): File = dir
    }
    private val relays = FakeRelays().apply { pages = true }
    private val mutes = MuteRepository(app)
    private val repo = EventRepository(ProfileRepository(app), mutes)
    private val screens = mutableListOf<ViewModel>()

    @Before fun up() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun down() {
        screens.forEach { it.viewModelScope.cancel() }
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun post(at: Long, by: Keys.Keypair = cook, content: String = "made-up food post $at", tags: List<List<String>> = emptyList()) =
        NostrEvent.create(by.privkey, by.pubkey, 1, content, listOf(listOf("t", "foodstr")) + tags, at)

    private fun hold(host: String, vararg posts: NostrEvent) = posts.forEach { relays.events += host to it }

    /** Drop every connection, so a relay that is now down can't answer on an old one. */
    private fun startOver() = PostRelays.HASHTAGS.forEach { relays.pool.disconnectRelay(it); relays.pool.clearCooldown(it) }

    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try { withTimeout(9_000) { while (!check()) delay(20) } } catch (e: Exception) { throw AssertionError("never: $what", e) }
    }

    private fun hashtagPage() = HashtagFeedViewModel(app).also { screens += it; it.loadHashtag("foodstr", relays.pool, repo, mutes) }
    private fun onlyFood() = OnlyFoodFeedViewModel().also { screens += it; it.init(relays.pool, repo, mutes, ContactRepository(app)) }

    // ---- hashtag pages ----------------------------------------------------------

    @Test fun `a hashtag page shows both relays' posts once, newest first`() {
        val shared = post(now - 1)
        val a = post(now)
        val b = post(now - 2)
        hold(primal, shared, a)
        hold(ditto, b, shared)
        val vm = hashtagPage()
        until("three posts") { vm.notes.value.size == 3 && !vm.isLoading.value }
        assertEquals(listOf(a, shared, b), vm.notes.value)
        assertFalse(vm.loadFailed.value)
    }

    @Test fun `a hashtag page loads with either relay down, and doesn't wait for a silent one`() {
        val p = post(now)
        hold("*", p)
        for ((broken, how) in listOf(primal to FakeRelays.Mode.DOWN, ditto to FakeRelays.Mode.DOWN, primal to FakeRelays.Mode.SILENT, ditto to FakeRelays.Mode.SILENT)) {
            relays.modes.clear()
            relays.modes[broken] = how
            startOver()
            val vm = hashtagPage()
            until("$broken $how") { vm.notes.value == listOf(p) && !vm.isLoading.value }
            assertFalse(vm.loadFailed.value)
        }
    }

    @Test fun `a hashtag page says when nothing was reached, and trying again works`() {
        val p = post(now)
        hold("*", p)
        relays.all = FakeRelays.Mode.DOWN
        val vm = hashtagPage()
        until("failed") { vm.loadFailed.value && !vm.isLoading.value }
        assertTrue(vm.notes.value.isEmpty())
        relays.all = FakeRelays.Mode.ANSWERS
        vm.retry()
        until("loaded") { vm.notes.value == listOf(p) }
        assertFalse(vm.loadFailed.value)
    }

    @Test fun `a hashtag nobody used isn't a failure`() {
        val vm = hashtagPage()
        until("answered") { !vm.isLoading.value }
        assertFalse(vm.loadFailed.value)
    }

    @Test fun `a hashtag page opened from another one gets its own posts`() {
        hold("*", post(now))
        relays.modes[ditto] = FakeRelays.Mode.SILENT // keeps the first page's request open
        val first = hashtagPage()
        until("first") { first.notes.value.size == 1 }
        val second = hashtagPage()
        until("second") { second.notes.value.size == 1 && !second.isLoading.value }
    }

    @Test fun `muted accounts, words and threads stay off a hashtag page`() {
        val ok = post(now)
        val root = "a".repeat(64)
        mutes.blockUser(muted.pubkey.toHex())
        mutes.addMutedWord("cilantro")
        mutes.muteThread(root)
        hold(
            "*", post(now - 1, muted), post(now - 2, content = "made-up cilantro post"),
            post(now - 3, tags = listOf(listOf("e", root, "", "root"))), ok,
        )
        val vm = hashtagPage()
        until("loaded") { !vm.isLoading.value && vm.notes.value.isNotEmpty() }
        runBlocking { delay(300) }
        assertEquals(listOf(ok), vm.notes.value)
        // Muting someone while the page is open takes their posts off it.
        mutes.blockUser(cook.pubkey.toHex())
        until("gone") { vm.notes.value.isEmpty() }
    }

    // ---- OnlyFood ---------------------------------------------------------------

    @Test fun `OnlyFood loads with either relay down, each post once`() {
        val p = post(now)
        hold("*", p)
        for (broken in listOf(null, primal, ditto)) {
            relays.modes.clear()
            if (broken != null) relays.modes[broken] = FakeRelays.Mode.DOWN
            startOver()
            val vm = OnlyFoodFeedViewModel().also { screens += it }
            // A new store each time, or the saved post would be shown without any relay.
            vm.init(relays.pool, EventRepository(null, mutes), mutes, ContactRepository(app))
            until("OnlyFood without $broken") { vm.notes.value == listOf(p) && !vm.isLoading.value }
            assertFalse(vm.loadFailed.value)
        }
    }

    @Test fun `OnlyFood says when nothing was reached, and trying again works`() {
        val p = post(now)
        hold("*", p)
        relays.all = FakeRelays.Mode.DOWN
        val vm = onlyFood()
        until("failed") { vm.loadFailed.value && !vm.isLoading.value }
        assertTrue(vm.notes.value.isEmpty())
        relays.all = FakeRelays.Mode.ANSWERS
        vm.refresh()
        until("loaded") { vm.notes.value == listOf(p) && !vm.isRefreshing.value }
        assertFalse(vm.loadFailed.value)
    }

    @Test fun `muted accounts and words stay out of OnlyFood`() {
        val ok = post(now)
        mutes.blockUser(muted.pubkey.toHex())
        mutes.addMutedWord("cilantro")
        hold("*", post(now - 1, muted), post(now - 2, content = "made-up cilantro post"), ok)
        val vm = onlyFood()
        until("loaded") { !vm.isLoading.value && vm.notes.value.isNotEmpty() }
        assertEquals(listOf(ok), vm.notes.value)
    }

    /** Scrolls until nothing new comes. After each page the list must be in date order, with the old rows unmoved. */
    private fun scrollToEnd(vm: OnlyFoodFeedViewModel) {
        repeat(12) {
            val before = vm.notes.value
            vm.loadMore()
            runBlocking { delay(300) }
            until("page $it") { !vm.isPaging.value }
            val after = vm.notes.value
            assertEquals("page $it moved rows", before, after.take(before.size))
            assertEquals("page $it order", after.sortedByDescending { p -> p.created_at }, after)
        }
    }

    // Primal's newest 100 cover 100 minutes. Ditto's cover far more, but it lacks Primal's.
    private val busy by lazy { (0 until 160).map { post(now - it * 60L) } }
    private val sparse by lazy { (0 until 105).map { post(now - it * 600L - 7) } }

    @Test fun `scrolling OnlyFood shows every post of both relays, in date order`() {
        hold(primal, *busy.toTypedArray())
        hold(ditto, *sparse.toTypedArray())
        val vm = onlyFood()
        until("first page") { busy[0] in vm.notes.value && !vm.isLoading.value }
        // Only the hours both have covered: Ditto's older posts wait for the next pages.
        assertEquals((busy.take(100) + sparse.filter { it.created_at >= busy[99].created_at }).sortedByDescending { it.created_at }, vm.notes.value)
        scrollToEnd(vm)
        assertEquals((busy + sparse).sortedByDescending { it.created_at }, vm.notes.value)

        // Both have sent everything, so the end of the list on screen asks for nothing more.
        fun asked() = relays.requests.count { (_, sub) -> sub.startsWith("onlyfood-") && !sub.startsWith("onlyfood-disc-") }
        val before = asked()
        repeat(5) {
            vm.loadMore()
            runBlocking { delay(100) }
            until("nothing loading") { !vm.isPaging.value }
        }
        assertEquals("requests after the end", 0, asked() - before)
    }

    @Test fun `OnlyFood keeps date order and every post with 24 hours saved, and after a refresh`() {
        hold(primal, *busy.toTypedArray())
        hold(ditto, *sparse.toTypedArray())
        val saved = (0 until 48).map { post(now - it * 1800L - 11) }
        saved.forEach(repo::cacheEvent)
        val all = (busy + sparse + saved).sortedByDescending { it.created_at }
        val vm = onlyFood()
        until("first page") { busy[0] in vm.notes.value && !vm.isLoading.value }
        scrollToEnd(vm)
        assertEquals(all, vm.notes.value)
        vm.refresh()
        runBlocking { delay(300) }
        until("refreshed") { !vm.isRefreshing.value }
        assertEquals(all.take(vm.notes.value.size), vm.notes.value)
        scrollToEnd(vm)
        assertEquals(all, vm.notes.value)
    }

    @Test fun `scrolling OnlyFood goes on with one relay down`() {
        hold(primal, *busy.toTypedArray())
        hold(ditto, *sparse.toTypedArray())
        relays.modes[primal] = FakeRelays.Mode.DOWN
        val vm = onlyFood()
        until("first page") { sparse[0] in vm.notes.value && !vm.isLoading.value }
        scrollToEnd(vm)
        assertEquals(sparse, vm.notes.value)
    }

    @Test fun `OnlyFood stops asking at the end with one relay down, until a refresh`() {
        val few = (0 until 5).map { post(now - it * 60L) }
        val others = (0 until 5).map { post(now - it * 60L - 30) }
        val saved = post(now - 90_000)
        hold(primal, *few.toTypedArray())
        hold(ditto, *others.toTypedArray())
        repo.cacheEvent(saved)
        relays.modes[ditto] = FakeRelays.Mode.DOWN
        val vm = onlyFood()
        until("first page") { few[0] in vm.notes.value && !vm.isLoading.value }
        fun pages() = relays.requests.count { (host, sub) -> host == primal && sub.startsWith("onlyfood-") && !sub.startsWith("onlyfood-disc-") }
        val first = pages()
        // The screen asks again each time the spinner comes and goes.
        repeat(20) {
            vm.loadMore()
            runBlocking { delay(100) }
            until("page $it") { !vm.isPaging.value }
        }
        assertEquals("requests for older posts", 1, pages() - first)
        assertEquals(few + saved, vm.notes.value)

        relays.modes.clear()
        vm.refresh()
        until("the other relay's posts") { others[0] in vm.notes.value && !vm.isRefreshing.value }
        scrollToEnd(vm)
        assertEquals((few + others + saved).sortedByDescending { it.created_at }, vm.notes.value)
    }

    // ---- trending ---------------------------------------------------------------

    @Test fun `hot has no dates, and top has the chosen timeframe`() {
        for (time in TrendingTimeframe.entries) {
            val hot = trendingFilter(TrendingSort.HOT, time, 1_000_000_000)
            assertEquals("sort:hot", hot.search)
            assertNull(hot.since)
        }
        fun since(time: TrendingTimeframe) = trendingFilter(TrendingSort.TOP, time, 1_000_000_000).also { assertEquals("sort:top", it.search) }.since
        assertEquals(1_000_000_000L - 86_400, since(TrendingTimeframe.TODAY))
        assertEquals(1_000_000_000L - 7 * 86_400, since(TrendingTimeframe.WEEK))
        assertEquals(1_000_000_000L - 30 * 86_400, since(TrendingTimeframe.MONTH))
        assertEquals(1_000_000_000L - 365 * 86_400, since(TrendingTimeframe.YEAR))
        assertNull(since(TrendingTimeframe.ALL))
    }

    @Test fun `trending keeps the relay's order and leaves out what the cook muted`() = runBlocking {
        mutes.blockUser(muted.pubkey.toHex())
        mutes.addMutedWord("cilantro")
        val feed = EventRepository(null, mutes)
        val ranked = listOf(post(now - 500), post(now), post(now - 900))
        val byMuted = post(now - 1, muted)
        val repost = NostrEvent.create(
            cook.privkey, cook.pubkey, 6, ClientMessage.event(byMuted).removePrefix("[\"EVENT\",").removeSuffix("]"),
            listOf(listOf("e", byMuted.id)), now,
        )
        (listOf(byMuted, post(now - 2, content = "made-up Cilantro post"), repost) + ranked).forEach(feed::addTrendingFeedEvent)
        assertEquals(ranked, withTimeout(5_000) { feed.relayFeed.first { it.size >= 3 } })
    }

    // ---- For You, search ----------------------------------------------------------

    @Test fun `the router leaves For You's extra posts for the feed to add`() = runBlocking {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val router = type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, EventRouter::class.java) as EventRouter
        fun set(name: String, value: Any) = EventRouter::class.java.getDeclaredField(name).apply { isAccessible = true }.set(router, value)
        set("eventRepo", repo)
        set("muteRepo", mutes)
        set("getUserPubkey", { null as String? })
        set("getFeedSubId", { "feed-1" })
        set("getRelayFeedSubId", { "relay-feed" })
        val p = post(now)
        for (sub in listOf("foryou-trending-1", "foryou-hashtags-1-0")) router.processRelayEvent(p, PostRelays.DITTO, sub)
        assertNull(repo.getEvent(p.id))
        repo.addEvent(p)
        assertEquals(listOf(p), withTimeout(5_000) { repo.feed.first { it.isNotEmpty() } })
    }

    @Test fun `a saved search list doesn't use a relay that closed`() {
        val old = "wss://search.nostrarchives.com"
        assertEquals(listOf("wss://search.example.com"), SearchViewModel.workingSearchRelays(listOf(old, "wss://search.example.com")))
        assertEquals(SearchViewModel.DEFAULT_SEARCH_RELAYS, SearchViewModel.workingSearchRelays(listOf(old)))
        assertEquals(emptyList<String>(), SearchViewModel.workingSearchRelays(emptyList()))
    }
}
