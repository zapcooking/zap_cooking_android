package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.viewModelScope
import cooking.zap.app.api.BlockLists
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.PostReader
import cooking.zap.app.repo.CommentBlockList
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.report.ReportedPosts
import cooking.zap.app.viewmodel.RecipeCommentsViewModel.State
import cooking.zap.app.viewmodel.RecipeCommentsViewModel.Status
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
import org.junit.Before
import org.junit.Test

/** The app's real relay pool against made-up relays. All comments are made up. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecipeCommentsViewModelTest {
    private val cook = "c".repeat(64)
    private val recipe = "30023:$cook:pasta"
    private val ann = Keys.generate()
    private val bob = Keys.generate()
    private val now = System.currentTimeMillis() / 1000 - 1000

    private val relays = FakeRelays()
    private val hosts = listOf("wss://relay.primal.net", "wss://relay.ditto.pub")
    private val files = HashMap<String, SharedPreferences>()
    private val mutes = MuteRepository(object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
    })
    private val events = EventRepository()
    private var lists = BlockLists(emptyList(), emptyList())
    private var deletedHere = emptySet<String>()
    private val vm = RecipeCommentsViewModel()

    @Before fun up() = Dispatchers.setMain(Dispatchers.Default)

    @After fun down() {
        vm.viewModelScope.cancel()
        relays.close()
        Dispatchers.resetMain()
    }

    private fun comment(by: Keys.Keypair, text: String, at: Long, parent: NostrEvent? = null, root: String = recipe) =
        NostrEvent.create(
            by.privkey, by.pubkey, 1111, text,
            listOf(listOf("A", root), listOf("K", "30023"), listOf("P", cook)) +
                if (parent == null) listOf(listOf("a", root), listOf("k", "30023"), listOf("p", cook))
                else listOf(listOf("e", parent.id), listOf("k", "1111"), listOf("p", parent.pubkey)),
            at,
        )

    private fun delete(by: Keys.Keypair, id: String) =
        NostrEvent.create(by.privkey, by.pubkey, 5, "", listOf(listOf("e", id)), now)

    private fun open() = vm.open(
        cook, "pasta", relays.pool, events, mutes,
        CommentBlockList(FakeSharedPreferences(), { lists }), { hosts }, { it in deletedHere },
        PostReader(relays.pool, connectMs = 2_000, timeoutMs = 3_000),
    )

    private fun await(what: (State) -> Boolean) = runBlocking { withTimeout(20_000) { vm.state.first(what) } }
    private fun State.texts() = comments.map { it.event.content }

    private val first = comment(ann, "first", now)
    private val reply = comment(bob, "reply", now + 10, first)

    @Test fun `comments from several relays show once each, in order`() {
        relays.events += "relay.primal.net" to reply
        relays.events += "*" to first
        relays.events += "*" to comment(ann, "other recipe", now, root = "30023:$cook:soup")
        open()
        val state = await { it.status == Status.LOADED }
        assertEquals(listOf("first", "reply"), state.texts())
        assertEquals(listOf(0, 1), state.comments.map { it.depth })
    }

    @Test fun `no comments is not a failure, even when one relay is down`() {
        relays.modes["relay.ditto.pub"] = FakeRelays.Mode.DOWN
        open()
        assertEquals(emptyList<String>(), await { it.status != Status.LOADING }.texts())
        assertEquals(Status.LOADED, vm.state.value.status)
    }

    @Test fun `no answer is a failure, and trying again works`() {
        relays.events += "*" to first
        relays.all = FakeRelays.Mode.DOWN
        open()
        await { it.status == Status.FAILED }
        relays.all = FakeRelays.Mode.ANSWERS
        vm.retry()
        assertEquals(listOf("first"), await { it.status == Status.LOADED }.texts())
    }

    @Test fun `only its own author can delete a comment`() {
        val kept = comment(ann, "kept", now + 20)
        for (event in listOf(first, reply, kept, delete(bob, reply.id), delete(bob, kept.id))) relays.events += "*" to event
        open()
        assertEquals(listOf("first", "kept"), await { it.comments.size == 2 && reply.id !in it.comments.map { c -> c.event.id } }.texts())
        // Bob's request about Ann's comment came in the same answer and changed nothing.
        runBlocking { delay(500) }
        assertEquals(listOf("first", "kept"), vm.state.value.texts())
    }

    @Test fun `blocking or muting takes comments away at once`() {
        relays.events += "*" to first
        relays.events += "*" to reply
        open()
        await { it.comments.size == 2 }
        mutes.blockUser(reply.pubkey)
        assertEquals(listOf("first"), await { it.comments.size == 1 }.texts())
        mutes.addMutedWord("FIRST")
        await { it.comments.isEmpty() }
    }

    @Test fun `a reported comment goes at once, and its replies stay`() {
        val reported = ReportedPosts(FakeSharedPreferences())
        val app = object : Application() {
            override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
            override fun getFilesDir() = kotlin.io.path.createTempDirectory("reported").toFile().also { it.deleteOnExit() }
        }
        events.deletedEventsRepo = DeletedEventsRepository(app, "me", reported)
        relays.events += "*" to first
        relays.events += "*" to reply
        open()
        await { it.comments.size == 2 }
        reported.hide(first.id, null)
        assertEquals(listOf("reply"), await { it.comments.size == 1 }.texts())
    }

    @Test fun `the site's block list applies`() {
        lists = BlockLists(listOf(reply.pubkey), emptyList())
        relays.events += "*" to first
        relays.events += "*" to reply
        open()
        assertEquals(listOf("first"), await { it.status == Status.LOADED && it.comments.size == 1 }.texts())
    }

    @Test fun `a comment sent from this phone shows at once, and only once`() {
        open()
        await { it.status == Status.LOADED }
        events.announcePublished(comment(ann, "other recipe", now, root = "30023:$cook:soup"))
        events.announcePublished(first)
        events.announcePublished(first)
        assertEquals(listOf("first"), await { it.comments.isNotEmpty() }.texts())
    }

    @Test fun `a comment deleted on this phone stays gone when no relay has the request`() {
        deletedHere = setOf(first.id)
        relays.events += "*" to first
        relays.events += "*" to reply
        open()
        assertEquals(listOf("reply"), await { it.status == Status.LOADED }.texts())
    }
}
