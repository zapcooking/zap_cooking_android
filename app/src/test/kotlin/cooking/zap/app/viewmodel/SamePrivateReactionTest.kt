package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.db.DmPersistence
import cooking.zap.app.nostr.DmMessage
import cooking.zap.app.nostr.DmReaction
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.relayListsFor
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.KeyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * The same reaction to a private message goes to each person once, from the chat and Notifications
 * together, and again only to who it failed for (issue #570). The app's own screen models and relay
 * pool, with relays in this test. All accounts are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SamePrivateReactionTest {
    private class Person(name: String) {
        val keys = Keys.generate()
        val pubkey = keys.pubkey.toHex()
        val inbox = "$name-inbox.example.com"
    }

    private val me = Keys.generate()
    private val myKey = me.pubkey.toHex()
    private val signer = LocalSigner(me.privkey, me.pubkey)
    private val ann = Person("ann")
    private val bob = Person("bob")
    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("same-private-reaction").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = synchronized(files) { files.getOrPut(name) { FakeSharedPreferences() } }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }
    private val relays = FakeRelays()
    private val pool get() = relays.pool
    private val written = Channel<Pair<String, DmMessage>>(Channel.UNLIMITED)
    private val messages = repository()
    private val lists = relayListsFor()
    private val ownWork = OwnWork(this)

    private fun repository() = DmRepository(pubkeyHex = myKey, persistence = withoutConstructor(DmPersistence::class.java, "writeChannel" to written))

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        KeyRepository(app).saveKeypair(me)
        for (person in listOf(ann, bob)) relays.events += "*" to NostrEvent.create(
            person.keys.privkey, person.keys.pubkey, Nip51.KIND_DM_RELAYS, "", listOf(listOf("relay", "wss://${person.inbox}")), 1_700_000_000,
        )
        pool.updateRelays(RelayConfig.DEFAULTS)
        runBlocking { withTimeout(10_000) { pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } } }
    }

    @After fun down() {
        ownWork.cancel()
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try { withTimeout(20_000) { while (!check()) delay(20) } } catch (e: Exception) { throw AssertionError("never: $what", e) }
    }

    /** Longer than looking up someone's relays takes. */
    private fun nothingMoreComes() = runBlocking { delay(5_000) }

    private fun copiesFor(pubkey: String, keys: Keys.Keypair) = relays.published.map { it.second }.distinctBy { it.id }
        .filter { it.kind == 1059 && listOf("p", pubkey) in it.tags }.map { Nip17.unwrapGiftWrap(keys.privkey, it)!!.content }
    private fun Person.got() = copiesFor(pubkey, keys)
    private fun own() = copiesFor(myKey, me)

    private val rumorId = "ab".repeat(32)
    private fun message(vararg with: Person, reactions: List<DmReaction> = emptyList()) = DmMessage(
        "m1", ann.pubkey, "Soup at seven?", 1_700_000_000, "w1", rumorId = rumorId, participants = with.map { it.pubkey }, reactions = reactions,
    )
    private fun chatKey(vararg with: Person) = DmRepository.conversationKey(with.map { it.pubkey } + myKey)
    private fun arrived(vararg with: Person, reactions: List<DmReaction> = emptyList()) =
        messages.addMessage(message(*with, reactions = reactions), chatKey(*with))
    private fun shown(vararg with: Person) = messages.getConversation(chatKey(*with)).single().reactions.map { it.authorPubkey to it.emoji }
    /** What the phone keeps of the member's reactions. */
    private fun saved() = generateSequence { written.tryReceive().getOrNull()?.second }.lastOrNull()
        ?.reactions?.filter { it.authorPubkey == myKey }?.map { it.emoji }

    private fun chat(vararg with: Person) = ownWork.of(DmConversationViewModel(app)).also {
        it.init(with[0].pubkey, messages, lists, pool, myPubkeyHex = myKey, participantPubkeys = with.map { p -> p.pubkey })
        until("the chat is open") { it.messages.value.isNotEmpty() }
    }
    private fun DmConversationViewModel.react(emoji: String = "🍲", with: NostrSigner? = null) = sendReaction(rumorId, emoji, pool, with)

    private fun notifications() = ownWork.of(NotificationsViewModel(app)).also {
        for ((name, value) in listOf("relayPool" to pool, "dmRepo" to messages, "relayListRepo" to lists)) {
            NotificationsViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(it, value)
        }
    }
    private fun NotificationsViewModel.react(emoji: String = "🍲") = sendDmReaction(ann.pubkey, rumorId, ann.pubkey, emoji)

    @Test fun `from notifications, then in the chat`() {
        arrived(ann)
        val (notifications, chat) = notifications() to chat(ann)
        // Also while the first one is still being sent.
        repeat(3) { notifications.react() }
        chat.react()
        until("it arrived") { ann.got().isNotEmpty() && own().isNotEmpty() }
        assertEquals(listOf(myKey to "🍲"), shown(ann))
        notifications.react()
        chat.react()
        nothingMoreComes()
        assertEquals(listOf("🍲") to listOf("🍲"), ann.got() to own())
        assertEquals(listOf("🍲"), saved())
    }

    @Test fun `in the chat, then from notifications, with another emoji in between`() {
        arrived(ann)
        val (notifications, chat) = notifications() to chat(ann)
        chat.react()
        until("it arrived") { ann.got().size == 1 && own().size == 1 }
        chat.react("🔥")
        until("the other one too") { ann.got().size == 2 && own().size == 2 }
        notifications.react()
        notifications.react("🔥")
        nothingMoreComes()
        assertEquals(listOf("🍲", "🔥"), ann.got())
        assertEquals(listOf("🍲", "🔥"), own())
    }

    @Test fun `tapping someone else's adds the member's own, once`() {
        arrived(ann, reactions = listOf(DmReaction(ann.pubkey, "🍲", 1_700_000_001)))
        val chat = chat(ann)
        chat.react()
        until("it arrived") { ann.got().isNotEmpty() }
        chat.react()
        nothingMoreComes()
        assertEquals(listOf("🍲"), ann.got())
        assertEquals(setOf(ann.pubkey to "🍲", myKey to "🍲"), shown(ann).toSet())
    }

    @Test fun `after a start one that came back with the message isn't sent again`() {
        arrived(ann, reactions = listOf(DmReaction(myKey, "🍲", 1_700_000_001)))
        chat(ann).react()
        notifications().react()
        nothingMoreComes()
        assertEquals(emptyList<String>(), ann.got() + own())
    }

    @Test fun `one that failed can be sent again, and isn't kept as if it was sent`() {
        arrived(ann)
        saved()
        pool.updateBlockedUrls(listOf("wss://${ann.inbox}"))
        val chat = chat(ann)
        chat.react()
        until("it's shown") { shown(ann).isNotEmpty() }
        nothingMoreComes()
        assertEquals("nobody has it, so no copy for the member", 0, own().size)
        assertEquals("nor on the phone", emptyList<String>(), saved())
        pool.updateBlockedUrls(emptyList())
        notifications().react()
        until("it arrived") { ann.got().isNotEmpty() && own().isNotEmpty() }
        until("and is kept") { saved() == listOf("🍲") }
        chat.react()
        nothingMoreComes()
        assertEquals(listOf("🍲") to listOf("🍲"), ann.got() to own())
    }

    @Test fun `when no relay says where to send it, it isn't kept as sent, and can be sent again`() {
        arrived(ann)
        // Before the chat is opened: that looks up her relays as well.
        relays.all = FakeRelays.Mode.SILENT
        val (notifications, chat) = notifications() to chat(ann)
        for ((place, react) in listOf<Pair<String, () -> Unit>>("chat" to { chat.react() }, "notifications" to { notifications.react() })) {
            saved()
            react()
            until("$place: it started") { shown(ann).isNotEmpty() }
            runBlocking { delay(300) }
            until("$place: it gave up") { messages.startReaction(myKey, rumorId, "🍲")?.also(messages::endReaction) != null }
            assertEquals("$place: nobody has it", 0, relays.published.count { it.second.kind == 1059 })
            assertEquals("$place: nor does the phone keep it", null, saved()?.takeIf { it.isNotEmpty() })
        }
        relays.all = FakeRelays.Mode.ANSWERS
        notifications.react()
        until("it arrived") { ann.got().isNotEmpty() && own().isNotEmpty() }
        until("and is kept") { saved() == listOf("🍲") }
        chat.react()
        nothingMoreComes()
        assertEquals(listOf("🍲") to listOf("🍲"), ann.got() to own())
    }

    @Test fun `in a group only the people it failed for get it again`() {
        arrived(ann, bob)
        pool.updateBlockedUrls(listOf("wss://${bob.inbox}"))
        val chat = chat(ann, bob)
        chat.react()
        until("Ann has it") { ann.got().isNotEmpty() && own().isNotEmpty() }
        pool.updateBlockedUrls(emptyList())
        chat.react()
        until("Bob has it") { bob.got().isNotEmpty() }
        chat.react()
        nothingMoreComes()
        assertEquals(List(3) { listOf("🍲") }, listOf(ann.got(), bob.got(), own()))
    }

    @Test fun `one that wasn't signed can be tried again`() {
        arrived(ann)
        val chat = chat(ann)
        var asked = 0
        val refuses = object : NostrSigner by signer {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
                asked++
                throw Exception("no")
            }
        }
        chat.react(with = refuses)
        until("asked") { asked == 1 }
        runBlocking { delay(300) }
        chat.react(with = signer)
        until("it arrived") { ann.got().isNotEmpty() && own().isNotEmpty() }
        assertEquals(listOf("🍲"), ann.got())
    }

    @Test fun `another account starts afresh`() {
        arrived(ann)
        assertEquals(true, messages.startReaction(myKey, rumorId, "🍲") != null)
        assertEquals(null, messages.startReaction(myKey, rumorId, "🍲"))
        val other = withoutPersistence().also { it.startReaction(myKey, rumorId, "🍲") }
        other.clear()
        assertEquals(true, other.startReaction(bob.pubkey, rumorId, "🍲") != null)
    }
    private fun withoutPersistence() = DmRepository(pubkeyHex = myKey)
}
