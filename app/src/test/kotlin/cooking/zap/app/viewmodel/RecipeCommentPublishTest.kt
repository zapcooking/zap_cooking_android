package cooking.zap.app.viewmodel

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cooking.zap.app.R
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip13
import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.KeptPost
import cooking.zap.app.repo.PowPreferences
import cooking.zap.app.repo.UnsentGroceryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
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

/** The reply screen's own sending code, with the switch on, against made-up relays. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecipeCommentPublishTest {
    private val cook = "c".repeat(64)
    private val ann = Keys.generate()
    private val signer = LocalSigner(ann.privkey, ann.pubkey)
    private val recipe = NostrEvent.createUnsigned(
        cook, 30023, "## Ingredients\n- pasta\n\n## Directions\n1. Boil.",
        listOf(listOf("d", "pasta"), listOf("title", "Pasta"), listOf("t", "zapcooking")), 100,
    ).withSignature("0".repeat(128))

    private val dir: File = kotlin.io.path.createTempDirectory("recipe-comment").toFile()
    private val relays = FakeRelays()
    /** The kept posts' file. */
    private val store = object : UnsentGroceryStore {
        val files = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(author: String): String? = files[author]
        override fun write(author: String, text: String?) { if (text == null) files.remove(author) else files[author] = text }
    }
    private val phone = OwnListsPhone(relays, signer, dir = dir)
    private val app get() = phone.app
    private val events get() = phone.events
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val powPrefs = PowPreferences(app).apply { setNoteDifficulty(8) }
    private val router = relays.outboxRouter(cook)
    private val pow = PowManager(powPrefs, relays.pool, router, events, scope)
    private val screens = mutableListOf<ComposeViewModel>()

    @Before fun up() = Dispatchers.setMain(Dispatchers.Default)

    @After fun down() {
        screens.forEach { it.viewModelScope.cancel() }
        scope.cancel()
        phone.close()
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun composer(text: String = "") = ComposeViewModel(
        app, SavedStateHandle(mapOf("draft_content" to text)), phone.keys, phone.blossom, store, confirmMs = 500,
    ) { id, _ -> "$id" }.apply {
        init(phone.profiles, phone.contacts, relays.pool, events)
        recipeComments = true
        recipeCommentTimeoutMs = 1_500
        screens += this
    }

    private fun connect() {
        relays.pool.updateRelays(listOf(RelayConfig("wss://nos.lol", read = true, write = true)))
        runBlocking { withTimeout(20_000) { relays.pool.ensureWriteRelaysConnected(10_000) } }
    }

    private fun ComposeViewModel.send() = publish(
        relays.pool, replyTo = recipe, outboxRouter = router, signer = signer, powManager = pow, powPrefs = powPrefs,
    )

    private fun ComposeViewModel.awaitError() = runBlocking { withTimeout(20_000) { error.first { it != null } } }
    private fun ComposeViewModel.awaitSent() = runBlocking { withTimeout(20_000) { content.first { it.text.isEmpty() } } }
    private fun sentIds() = relays.published.map { it.second }.filter { it.kind == Nip22.KIND_COMMENT }.map { it.id }.toSet()

    private fun failThenRetry(powOn: Boolean): NostrEvent {
        connect()
        val vm = composer("nice")
        vm.initPowState(powOn)
        vm.send()
        assertEquals("${R.string.recipe_comment_not_sent}", vm.awaitError())
        assertEquals("nice", vm.content.value.text)
        assertEquals(1, sentIds().size)
        assertNull("not shown before a relay has it", events.getEvent(sentIds().single()))

        relays.takes = { _, _ -> true }
        vm.send()
        vm.awaitSent()
        assertEquals("the same comment again", 1, sentIds().size)
        assertTrue("no ordinary note", relays.published.none { it.second.kind == 1 })
        val sent = events.getEvent(sentIds().single())!!
        assertTrue(sent.verifySignature())
        return sent
    }

    @Test fun `with proof of work on, a failed comment keeps its text and is sent again as it was`() {
        val sent = failThenRetry(powOn = true)
        assertTrue(sent.tags.any { it[0] == "nonce" })
        assertTrue(Nip13.countLeadingZeroBits(sent.id) >= 8)
        assertEquals(PowStatus.Idle, pow.status.value)
    }

    @Test fun `with proof of work off, a failed comment keeps its text and is sent again as it was`() {
        assertTrue(failThenRetry(powOn = false).tags.none { it[0] == "nonce" })
    }

    @Test fun `a comment that failed offline doesn't go out later by itself`() = failOffline(inbox = false)

    /** Such a relay has two connections, one for posts and one for messages. */
    @Test fun `nor from a relay that is also the cook's inbox`() = failOffline(inbox = true)

    private fun failOffline(inbox: Boolean) {
        relays.all = FakeRelays.Mode.DOWN
        relays.pool.updateRelays(listOf(RelayConfig("wss://nos.lol", read = true, write = true)))
        if (inbox) relays.pool.updateDmRelays(listOf("wss://nos.lol"))
        val vm = composer("nice")
        vm.initPowState(false)
        vm.send()
        assertEquals("${R.string.recipe_comment_not_sent}", vm.awaitError())
        relays.all = FakeRelays.Mode.ANSWERS
        assertTrue(runBlocking { relays.pool.ensureWriteRelaysConnected(10_000) } > 0)
        runBlocking { delay(500) }
        assertEquals(emptySet<String>(), sentIds())
    }

    @Test fun `the text of a comment is kept until a relay has it`() {
        connect()
        val vm = composer("nice")
        vm.initPowState(false)
        vm.send()
        vm.awaitError()
        fun ComposeViewModel.kept() = keptPosts.forComposer(signer.pubkeyHex, recipe.id, null)
        val kept = runBlocking { withTimeout(5_000) { while (vm.kept() == null) delay(20); vm.kept()!! } }
        assertEquals("a relay was given it", KeptPost.State.NOT_CONFIRMED, kept.state)
        assertEquals("nice", kept.text)
        assertEquals(sentIds().single(), kept.eventId)

        relays.takes = { _, _ -> true }
        vm.send()
        vm.awaitSent()
        runBlocking { withTimeout(5_000) { while (vm.kept() != null || store.files.isNotEmpty()) delay(20) } }
        assertEquals("the same comment again", 1, sentIds().size)
    }

    @Test fun `stopping the mining gives the text back without a message`() {
        connect()
        powPrefs.setNoteDifficulty(32)
        val vm = composer("nice")
        vm.initPowState(true)
        vm.keptPosts.show(signer.pubkeyHex)
        vm.send()
        runBlocking { withTimeout(5_000) { pow.status.first { it is PowStatus.Mining } } }
        pow.cancel()
        runBlocking { withTimeout(5_000) { vm.publishing.first { !it } }; delay(700) }
        assertEquals("nice", vm.content.value.text)
        assertNull(vm.error.value)
        assertNull(vm.keptPosts.notice.value)
        assertEquals(emptySet<String>(), sentIds())
    }

    /** The comment is sent again once one relay is back, so one still down holds it twice. */
    @Test fun `a refused comment is taken back completely from a relay that was down`() {
        relays.all = FakeRelays.Mode.DOWN
        relays.takes = { _, _ -> false }
        relays.pool.updateRelays(listOf("wss://nos.lol", "wss://relay.damus.io").map { RelayConfig(it, read = true, write = true) })
        val comment = NostrEvent.create(ann.privkey, ann.pubkey, Nip22.KIND_COMMENT, "nice", Nip22.buildRecipeCommentTags(recipe, "")!!, 200)
        val msg = ClientMessage.event(comment)
        var sends = 0
        val sent = runBlocking {
            sendRecipeComment(
                event = comment,
                eventRepo = events,
                results = relays.pool.publishResults,
                send = { sends++; relays.pool.sendToWriteRelays(msg) },
                reconnect = {
                    relays.modes["nos.lol"] = FakeRelays.Mode.ANSWERS
                    relays.pool.ensureWriteRelaysConnected(10_000)
                },
                trackPublish = relays.pool::trackPublish,
                queued = relays.pool.followQueued(msg),
                timeoutMs = 1_500,
            )
        }
        assertEquals(0, sent)
        assertEquals("queued, then sent again", 2, sends)
        assertTrue("nos.lol was asked", relays.published.any { it.first == "nos.lol" })

        relays.all = FakeRelays.Mode.ANSWERS
        assertEquals(2, runBlocking { relays.pool.ensureAllRelaysConnected(10_000) })
        runBlocking { delay(500) }
        assertEquals(emptyList<String>(), relays.published.map { it.first }.filter { it == "relay.damus.io" })
    }

    @Test fun `a private reply saved as a draft opens as a private one`() {
        connect()
        fun saved(private: Boolean): Nip37.Draft {
            relays.published.clear()
            val vm = composer("just for you")
            if (private) vm.togglePrivateReply()
            vm.saveDraft(relays.pool, recipe, signer, outboxRouter = router)
            return runBlocking {
                withTimeout(20_000) { while (relays.published.isEmpty()) delay(50) }
                val wrapper = relays.published.first().second
                assertTrue("only the encrypted part says so", wrapper.tags.none { it[0].startsWith("private") })
                Nip37.parseDraft(wrapper, signer.nip44Decrypt(wrapper.content, signer.pubkeyHex))!!
            }
        }
        val vm = composer()
        vm.loadDraft(saved(private = true))
        assertTrue(vm.privateReply.value)
        vm.loadDraft(saved(private = false))
        assertFalse(vm.privateReply.value)
    }
}
