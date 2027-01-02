package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.db.DmPersistence
import cooking.zap.app.nostr.DmMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.MessageCopy
import cooking.zap.app.relay.MessageState
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.relayListsFor
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.GroupRepository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.PrivateMessages
import cooking.zap.app.repo.PrivateReplyPublisher
import kotlinx.coroutines.CoroutineScope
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * What the chat says about a message, and what happens to one no relay took (issue #430). The app's
 * own screens and relay pool, with relays in this test and shorter waits. All accounts are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UnsentMessagesTest {
    @get:Rule val limit: Timeout = Timeout.seconds(90)

    private class Person(val name: String) {
        val keys = Keys.generate()
        val pubkey = keys.pubkey.toHex()
        val inbox = "$name-inbox.example.com"
    }

    private val me = Keys.generate()
    private val myKey = me.pubkey.toHex()
    private val signer = LocalSigner(me.privkey, me.pubkey)
    private val ann = Person("ann")
    private val bob = Person("bob")
    /** No relay has a list of his. */
    private val cem = Person("cem")
    private val roomHost = "rooms.example.com"
    private val room = "wss://$roomHost"
    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("unsent-messages").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = synchronized(files) { files.getOrPut(name) { FakeSharedPreferences() } }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }
    private val relays = FakeRelays()
    private val pool get() = relays.pool
    private val sends get() = pool.messageSends
    private val written = Channel<Pair<String, DmMessage>>(Channel.UNLIMITED)
    private val messages = DmRepository(pubkeyHex = myKey, persistence = withoutConstructor(
        DmPersistence::class.java, "writeChannel" to written, "scope" to CoroutineScope(Dispatchers.IO),
        "deleted" to ConcurrentHashMap.newKeySet<String>(), "writeLock" to Any(),
    ))
    private val lists = relayListsFor()
    private val ownWork = OwnWork(this)

    /** What a host says to an event. */
    private val says = ConcurrentHashMap<String, Boolean>()

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        KeyRepository(app).saveKeypair(me)
        for (person in listOf(ann, bob)) relays.events += "*" to NostrEvent.create(
            person.keys.privkey, person.keys.pubkey, Nip51.KIND_DM_RELAYS, "", listOf(listOf("relay", "wss://${person.inbox}")), 1_700_000_000,
        )
        relays.takes = { host, _ -> says[host] }
        pool.updateRelays(RelayConfig.DEFAULTS)
        runBlocking { withTimeout(10_000) { pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } } }
        sends.slowMs = 300
        sends.giveUpMs = 2_000
    }

    @After fun down() {
        ownWork.cancel()
        sends.clear()
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try { withTimeout(15_000) { while (!check()) delay(10) } } catch (e: Exception) { throw AssertionError("never: $what", e) }
    }

    private fun copiesFor(pubkey: String) = relays.published.filter { (_, e) -> e.kind == 1059 && listOf("p", pubkey) in e.tags }.map { it.second }
    private fun Person.got() = copiesFor(pubkey)
    /** The member's own copies, each counted once: every relay of theirs gets it. */
    private fun own() = copiesFor(myKey).distinctBy { it.id }
    private fun saved(): List<DmMessage> = generateSequence { written.tryReceive().getOrNull()?.second }.toList()

    private fun chat(vararg with: Person) = ownWork.of(DmConversationViewModel(app)).also {
        it.init(with[0].pubkey, messages, lists, pool, myPubkeyHex = myKey, participantPubkeys = with.map { p -> p.pubkey })
    }

    /** Sends one, and waits until it's signed and in the chat. */
    private fun DmConversationViewModel.says(text: String = "Soup at seven?", with: NostrSigner? = null): DmMessage {
        updateMessageText(text)
        sendMessage(pool, with)
        until("signed") { !sending.value }
        assertEquals("", messageText.value)
        assertNull(sendError.value)
        until("in the chat") { messages.value.isNotEmpty() }
        return messages.value.last()
    }

    private fun answersFromNotifications(person: Person): DmMessage {
        val screen = ownWork.of(NotificationsViewModel(app))
        for ((name, value) in listOf("relayPool" to pool, "dmRepo" to messages, "relayListRepo" to lists)) {
            NotificationsViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(screen, value)
        }
        screen.sendDm(person.pubkey, "Soup?")
        until("signed") { !screen.dmSending.value }
        return messages.getConversation(DmRepository.conversationKey(listOf(person.pubkey, myKey))).single()
    }

    private fun state(id: String) = sends.states.value[id]
    private fun untilNotSent(id: String): MessageState.NotSent {
        until("it says it wasn't sent") { state(id) is MessageState.NotSent }
        return state(id) as MessageState.NotSent
    }

    @Test fun `a message a relay takes says nothing, and only then is saved and copied to the member`() {
        says[ann.inbox] = true
        val chat = chat(ann)
        val message = chat.says()
        until("the member's own copy") { own().isNotEmpty() }
        assertNull(state(message.id))
        until("the relay that has it is known") { chat.messages.value.single().relayUrls == setOf("wss://${ann.inbox}") }
        assertEquals(listOf(message.id), saved().map { it.id })
        delayed(2_500)
        assertNull("nor later", state(message.id))
        assertEquals(1, ann.got().size)
    }

    private fun delayed(ms: Long) = runBlocking { delay(ms) }

    @Test fun `without an answer it says sending, then not sent, and the text stays in the chat only`() {
        val chat = chat(ann)
        val message = chat.says()
        assertNull("nothing at first", state(message.id))
        until("sending") { state(message.id) == MessageState.Sending }
        val state = untilNotSent(message.id)
        assertTrue(state.canRetry())
        assertEquals(1, state.people)
        assertEquals(listOf(message.id), chat.messages.value.map { it.id })
        assertEquals("", chat.messageText.value)
        assertNull(chat.sendError.value)
        assertEquals("no copy for the member", 0, own().size)
        assertEquals("not on the phone as if it was sent", emptyList<DmMessage>(), saved())
    }

    @Test fun `it says so at once when every relay refuses`() {
        sends.giveUpMs = 20_000
        says[ann.inbox] = false
        val message = chat(ann).says()
        untilNotSent(message.id)
        assertEquals(0, own().size)
    }

    @Test fun `trying again sends the same event, and a yes clears it`() {
        says[ann.inbox] = false
        val chat = chat(ann)
        val message = chat.says()
        untilNotSent(message.id)
        says[ann.inbox] = true
        sends.retry(message.id)
        assertNull("waiting again", state(message.id))
        until("the member's own copy") { own().isNotEmpty() }
        delayed(500)
        assertNull(state(message.id))
        assertEquals("one event, sent twice", listOf(2, 1), ann.got().let { listOf(it.size, it.distinctBy { e -> e.id }.size) })
        assertEquals(1, own().size)
        assertEquals(1, chat.messages.value.size)
        assertEquals(listOf(message.id), saved().map { it.id })
        sends.retry(message.id)
        delayed(500)
        assertEquals("nothing to try again", 2, ann.got().size)
    }

    @Test fun `once it says not sent it doesn't go out by itself`() {
        says[ann.inbox] = true
        relays.modes[ann.inbox] = FakeRelays.Mode.DOWN
        val message = chat(ann).says()
        untilNotSent(message.id)
        relays.modes.remove(ann.inbox)
        // The relay is back, and the app connects to it for something else.
        pool.clearCooldown("wss://${ann.inbox}")
        pool.sendToRelayOrEphemeral("wss://${ann.inbox}", """["REQ","else",{"kinds":[1]}]""", skipBadCheck = true)
        until("connected") { ann.inbox to "else" in relays.requests }
        delayed(1_000)
        assertEquals(0, ann.got().size)
        assertNotNull(state(message.id))
        sends.retry(message.id)
        until("sent now") { own().isNotEmpty() }
        assertEquals(1, ann.got().size)
        assertNull(state(message.id))
    }

    @Test fun `trying again reaches a relay that just refused the connection`() {
        says[ann.inbox] = true
        relays.downCode = 403 // The app leaves such a relay alone for a minute.
        relays.modes[ann.inbox] = FakeRelays.Mode.DOWN
        val message = chat(ann).says()
        untilNotSent(message.id)
        relays.modes.remove(ann.inbox)
        sends.retry(message.id)
        until("sent now") { own().isNotEmpty() }
        assertNull(state(message.id))
        assertEquals(1, ann.got().size)
    }

    @Test fun `when nobody says where someone gets messages, trying again still uses the relay that was known`() {
        RelayConfig.DEFAULTS.forEach { says[it.url.removePrefix("wss://")] = true }
        says[ann.inbox] = true
        relays.modes[ann.inbox] = FakeRelays.Mode.DOWN
        val message = chat(ann).says()
        untilNotSent(message.id)
        // As just after airplane mode.
        relays.all = FakeRelays.Mode.SILENT
        sends.giveUpMs = 6_000
        sends.retry(message.id)
        untilNotSent(message.id)
        assertEquals("not to the member's own relays", emptyList<String>(), relays.published.map { it.first })
        assertEquals(emptyList<DmMessage>(), saved())

        relays.modes[ann.inbox] = FakeRelays.Mode.SILENT
        sends.retry(message.id)
        until("the member's own copy") { own().isNotEmpty() }
        assertEquals(listOf(ann.inbox), relays.published.filter { listOf("p", ann.pubkey) in it.second.tags }.map { it.first })
        assertNull(state(message.id))
    }

    /** The member's own relays take everything, and [cem] gets messages at his inbox once relays say so. */
    private fun ownRelaysTakeAll() {
        RelayConfig.DEFAULTS.forEach { says[it.url.removePrefix("wss://")] = true }
        listOf(ann, bob, cem).forEach { says[it.inbox] = true }
    }

    private fun Person.chose(kind: Int = Nip51.KIND_DM_RELAYS, tag: String = "relay") {
        relays.events += "*" to NostrEvent.create(keys.privkey, keys.pubkey, kind, "", listOf(listOf(tag, "wss://$inbox")), 1_700_000_000)
    }

    private fun Person.gotAt() = relays.published.filter { (_, e) -> e.kind == 1059 && listOf("p", pubkey) in e.tags }.map { it.first }.toSet()

    @Test fun `when no relay says where someone gets messages it isn't sent, and trying again delivers it`() {
        ownRelaysTakeAll()
        relays.all = FakeRelays.Mode.SILENT
        val chat = chat(cem)
        val message = chat.says()
        val state = untilNotSent(message.id)
        assertEquals(listOf(cem.pubkey), state.missing)
        assertTrue(state.canRetry())
        until("the relay panel is ready") { cem.pubkey in chat.allParticipantRelays.value }
        assertEquals("nor does the relay panel name the member's own", emptyList<String>(), chat.peerDeliveryRelays.value.urls)
        assertEquals("nothing went out", emptyList<String>(), relays.published.map { it.first })
        assertEquals(emptyList<DmMessage>(), saved())

        sends.retry(message.id)
        untilNotSent(message.id)
        assertEquals("nor after another try", emptyList<String>(), relays.published.map { it.first })

        relays.all = FakeRelays.Mode.ANSWERS
        cem.chose()
        sends.retry(message.id)
        until("the member's own copy") { own().isNotEmpty() }
        assertEquals(setOf(cem.inbox), cem.gotAt())
        assertNull(state(message.id))
        assertEquals(listOf(message.id), saved().map { it.id })
    }

    @Test fun `a relay that refuses to look says nothing about someone either`() {
        ownRelaysTakeAll()
        relays.all = FakeRelays.Mode.REFUSES
        untilNotSent(chat(cem).says().id)
        assertEquals(emptyList<String>(), relays.published.map { it.first })
    }

    @Test fun `when only one of the two questions gets an answer it isn't sent`() {
        ownRelaysTakeAll()
        for (kind in listOf(Nip51.KIND_DM_RELAYS, 10002)) {
            relays.silentKind = kind
            val someone = Person("someone")
            val chat = chat(someone)
            untilNotSent(chat.says("no answer about $kind").id)
            until("the relay panel is ready") { someone.pubkey in chat.allParticipantRelays.value }
            assertEquals("$kind", emptyList<String>(), chat.peerDeliveryRelays.value.urls)
            assertEquals("$kind", emptyList<String>(), relays.published.map { it.first })
        }
    }

    @Test fun `when relays say that someone has no list it goes to the member's own relays`() {
        ownRelaysTakeAll()
        val chat = chat(cem)
        val message = chat.says()
        until("sent") { own().isNotEmpty() }
        assertEquals(RelayConfig.DEFAULTS.map { it.url.removePrefix("wss://") }.toSet(), cem.gotAt())
        assertNull(state(message.id))
        until("the relay panel is ready") { cem.pubkey in chat.allParticipantRelays.value }
        assertEquals(DeliveryRelaySource.OWN_RELAYS, chat.peerDeliveryRelays.value.source)
        assertEquals(RelayConfig.DEFAULTS.map { it.url }, chat.peerDeliveryRelays.value.urls)
    }

    @Test fun `without an answer the relays someone was known to read still count`() {
        ownRelaysTakeAll()
        lists.updateFromEvent(NostrEvent.create(cem.keys.privkey, cem.keys.pubkey, 10002, "", listOf(listOf("r", "wss://${cem.inbox}")), 1_700_000_000))
        relays.all = FakeRelays.Mode.SILENT
        chat(cem).says()
        until("sent") { own().isNotEmpty() }
        assertEquals(setOf(cem.inbox), cem.gotAt())
    }

    @Test fun `in a group only the one nobody knows about is missing`() {
        ownRelaysTakeAll()
        for (person in listOf(ann, bob)) messages.cacheDmRelays(person.pubkey, listOf("wss://${person.inbox}"))
        relays.all = FakeRelays.Mode.SILENT
        val message = chat(ann, cem, bob).says()
        val state = untilNotSent(message.id)
        assertEquals(listOf(cem.pubkey) to 3, state.missing to state.people)
        until("the others have it") { own().isNotEmpty() && ann.got().isNotEmpty() && bob.got().isNotEmpty() }
        assertEquals(emptySet<String>(), cem.gotAt())

        relays.all = FakeRelays.Mode.ANSWERS
        cem.chose(10002, "r")
        sends.retry(message.id)
        until("he has it") { cem.gotAt().isNotEmpty() }
        delayed(500)
        assertNull(state(message.id))
        assertEquals(setOf(cem.inbox), cem.gotAt())
        assertEquals("the others don't get it twice", listOf(1, 1), listOf(ann.got().size, bob.got().size))
    }

    @Test fun `an answer from notifications isn't sent either while nobody knows`() {
        ownRelaysTakeAll()
        relays.all = FakeRelays.Mode.SILENT
        val message = answersFromNotifications(cem)
        untilNotSent(message.id)
        assertEquals(emptyList<String>(), relays.published.map { it.first })
        relays.all = FakeRelays.Mode.ANSWERS
        cem.chose()
        sends.retry(message.id)
        until("the member's own copy") { own().isNotEmpty() }
        assertEquals(setOf(cem.inbox), cem.gotAt())
    }

    @Test fun `no answer is lost when a large group's relays all answer at once`() {
        val hosts = List(3) { "busy$it.example.com" }.onEach { says[it] = true }
        for (host in hosts) pool.sendToRelayOrEphemeral("wss://$host", """["REQ","else",{"kinds":[1]}]""", skipBadCheck = true)
        until("connected") { relays.requests.map { it.first }.containsAll(hosts) }
        val copies = List(60) { n ->
            val person = Keys.generate().pubkey.toHex()
            MessageCopy(person, NostrEvent.create(me.privkey, me.pubkey, 1059, "$n", emptyList()), hosts.map { "wss://$it" })
        }
        sends.send("group", copies)
        until("all sent") { relays.published.size == copies.size * hosts.size }
        delayed(2_500)
        assertEquals(emptyMap<String, MessageState>(), sends.states.value)
    }

    @Test fun `one that reached a relay without an answer isn't sent again after a lost connection`() {
        val message = chat(ann).says()
        untilNotSent(message.id)
        assertEquals(1, ann.got().size)
        pool.reconnectAll()
        pool.sendToRelayOrEphemeral("wss://${ann.inbox}", """["REQ","else",{"kinds":[1]}]""", skipBadCheck = true)
        until("connected again") { ann.inbox to "else" in relays.requests }
        delayed(1_000)
        assertEquals(1, ann.got().size)
    }

    @Test fun `a late yes still counts`() {
        relays.takes = { host, _ -> if (host == ann.inbox) { Thread.sleep(3_000); true } else null }
        val message = chat(ann).says()
        untilNotSent(message.id)
        until("cleared") { state(message.id) == null }
        until("the member's own copy") { own().isNotEmpty() }
        assertEquals(listOf(message.id), saved().map { it.id })
        assertEquals(1, ann.got().size)
    }

    @Test fun `in a group it names who is missing, and only they get it again`() {
        says[ann.inbox] = true
        says[bob.inbox] = false
        val message = chat(ann, bob).says()
        val state = untilNotSent(message.id)
        assertEquals(listOf(bob.pubkey) to 2, state.missing to state.people)
        until("the member's own copy, as Ann has it") { own().size == 1 }
        assertEquals(1, ann.got().size)
        says[bob.inbox] = true
        sends.retry(message.id)
        until("Bob has it") { bob.got().size == 2 }
        delayed(1_000)
        assertNull(state(message.id))
        assertEquals("Ann doesn't get it twice", 1, ann.got().size)
        assertEquals(1, own().size)
    }

    @Test fun `a large group can be tried again too`() {
        val people = List(8) { "wss://host$it.example.com" }.associateBy { Keys.generate().pubkey.toHex() }
        val copies = people.map { (person, url) -> MessageCopy(person, NostrEvent.create(me.privkey, me.pubkey, 1059, person, emptyList()), listOf(url)) }
        people.values.forEach { says[it.removePrefix("wss://")] = false }
        sends.send("group", copies, relaysNow = { delay(1_000); listOf(people.getValue(it)) })
        untilNotSent("group")
        people.values.forEach { says[it.removePrefix("wss://")] = true }
        val before = System.currentTimeMillis()
        sends.retry("group")
        until("everyone has it") { relays.events.count { it.second.kind == 1059 } == people.size }
        assertTrue("they're looked up side by side", System.currentTimeMillis() - before < 4_000)
        until("cleared") { state("group") == null }
    }

    @Test fun `nobody in a group got it`() {
        says[ann.inbox] = false
        says[bob.inbox] = false
        val state = untilNotSent(chat(ann, bob).says().id)
        assertEquals(setOf(ann.pubkey, bob.pubkey) to 2, state.missing.toSet() to state.people)
        assertEquals(0, own().size)
    }

    @Test fun `everyone gets the message the chat shows`() {
        says[ann.inbox] = true
        says[bob.inbox] = true
        val message = chat(ann, bob).says()
        until("sent") { own().isNotEmpty() && ann.got().isNotEmpty() && bob.got().isNotEmpty() }
        val opened = listOf(ann.keys to ann.got(), bob.keys to bob.got(), me to own()).map { (keys, got) -> Nip17.unwrapGiftWrap(keys.privkey, got.single())!! }
        assertEquals(setOf(message.rumorId), opened.map(Nip17::computeRumorId).toSet())
        assertEquals(setOf("Soup at seven?"), opened.map { it.content }.toSet())
        assertEquals("its own copy is known", message.giftWrapId, own().single().id)
        val people = setOf(ann.pubkey, bob.pubkey)
        opened.forEach { assertEquals(people, Nip17.getConversationParticipants(it, myKey).toSet()) }
    }

    @Test fun `after a day it can't be sent again`() {
        sends.retryForMs = 1_000
        says[ann.inbox] = false
        val message = chat(ann).says()
        val state = untilNotSent(message.id)
        until("too late") { !state.canRetry() }
        says[ann.inbox] = true
        sends.retry(message.id)
        delayed(1_000)
        assertEquals(1, ann.got().size)
        assertEquals(state, state(message.id))
    }

    @Test fun `a deleted message is gone, and nothing of it goes out later`() {
        relays.takes = { host, _ -> if (host == ann.inbox) { Thread.sleep(3_500); true } else null }
        val chat = chat(ann)
        val message = chat.says()
        untilNotSent(message.id)
        chat.deleteUnsent(message, pool)
        until("gone") { chat.messages.value.isEmpty() }
        assertNull(state(message.id))
        delayed(2_500)
        assertEquals("also after a late yes", 0, own().size)
        assertEquals(emptyList<DmMessage>(), chat.messages.value)
        assertEquals(emptyList<DmMessage>(), saved())
    }

    @Test fun `a relay that wants a login gets it again after the login`() {
        relays.asksOnWrite += ann.inbox
        says[ann.inbox] = true
        pool.setAuthSigner { relay, challenge -> signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge))) }
        pool.autoApproveRelayAuth("wss://${ann.inbox}")
        val message = chat(ann).says()
        until("sent") { own().isNotEmpty() }
        assertTrue("it was refused first", relays.refused.isNotEmpty())
        assertNull(state(message.id))
        assertEquals(1, ann.got().size)
    }

    @Test fun `a relay that still refuses after the login is asked only once more`() {
        sends.giveUpMs = 20_000
        relays.asksOnWrite += ann.inbox
        says[ann.inbox] = false
        relays.reason = "auth-required: not for you"
        pool.setAuthSigner { relay, challenge -> signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge))) }
        pool.autoApproveRelayAuth("wss://${ann.inbox}")
        val message = chat(ann).says()
        untilNotSent(message.id)
        assertEquals(1, ann.got().size)
    }

    @Test fun `without that login it isn't sent`() {
        relays.asksOnWrite += ann.inbox
        val message = chat(ann).says()
        delayed(500)
        assertEquals("the member may still be asked", MessageState.Sending, state(message.id))
        untilNotSent(message.id)
    }

    @Test fun `nothing is left of it for another account`() {
        relays.takes = { host, _ -> if (host == ann.inbox) { Thread.sleep(1_000); true } else null }
        val message = chat(ann).says()
        until("sending") { state(message.id) != null }
        sends.clear()
        messages.clear()
        delayed(2_500)
        assertEquals(emptyMap<String, MessageState>(), sends.states.value)
        assertEquals(0, own().size)
        assertEquals(emptyList<DmMessage>(), saved())
    }

    @Test fun `one that was signed after the account changed isn't sent`() {
        says[ann.inbox] = true
        val slow = object : NostrSigner by signer {
            override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String): String {
                messages.reload(bob.pubkey)
                return signer.nip44Encrypt(plaintext, peerPubkeyHex)
            }
        }
        val sent = runBlocking { PrivateMessages(pool, messages, lists).send(slow, mapOf(ann.pubkey to listOf("wss://${ann.inbox}")), "Soup?") }
        assertFalse(sent)
        delayed(500)
        assertEquals(0, ann.got().size + own().size)
    }

    @Test fun `when it can't be signed the text comes back and the chat stays as it was`() {
        val refuses = object : NostrSigner by signer {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent = throw Exception("no")
        }
        val chat = chat(ann)
        chat.updateMessageText("Soup?")
        chat.sendMessage(pool, refuses)
        until("told") { chat.sendError.value != null && !chat.sending.value }
        assertEquals("Soup?", chat.messageText.value)
        assertEquals(emptyList<DmMessage>(), chat.messages.value)
        assertEquals(0, ann.got().size)
    }

    @Test fun `an answer from notifications that isn't sent says so in the chat`() {
        says[ann.inbox] = false
        val message = answersFromNotifications(ann)
        untilNotSent(message.id)
        assertEquals(0, own().size)
    }

    @Test fun `a private reply is copied to the member once a relay has it, and not sent any later`() {
        val post = NostrEvent.create(ann.keys.privkey, ann.keys.pubkey, 1, "made-up words", emptyList(), 1_700_000_000)
        fun reply() = runBlocking {
            PrivateReplyPublisher.send(signer, pool, messages, lists, null, post, ann.pubkey, "Yes!", listOf(listOf("e", post.id, "", "root")))
        }
        assertEquals(1, reply().sentCount)
        until("it arrived") { ann.got().size == 1 }
        delayed(2_500)
        assertEquals("no relay took it", 0, own().size)
        says[ann.inbox] = true
        reply()
        until("the member's own copy") { own().size == 1 }
        assertEquals("the chat says nothing about it", emptyMap<String, MessageState>(), sends.states.value)

        relays.modes[bob.inbox] = FakeRelays.Mode.DOWN
        says[bob.inbox] = true
        runBlocking {
            val theirs = NostrEvent.create(bob.keys.privkey, bob.keys.pubkey, 1, "made-up words", emptyList(), 1_700_000_000)
            PrivateReplyPublisher.send(signer, pool, messages, lists, null, theirs, bob.pubkey, "Yes!", listOf(listOf("e", theirs.id, "", "root")))
        }
        delayed(2_500)
        relays.modes.remove(bob.inbox)
        pool.clearCooldown("wss://${bob.inbox}")
        pool.sendToRelayOrEphemeral("wss://${bob.inbox}", """["REQ","else",{"kinds":[1]}]""", skipBadCheck = true)
        until("connected") { bob.inbox to "else" in relays.requests }
        delayed(500)
        assertEquals(0, bob.got().size)
    }

    // ---- chat rooms --------------------------------------------------------------------

    private val rooms = GroupRepository(app, myKey)
    private fun inRoom() = relays.published.filter { (host, e) -> host == roomHost && e.kind == 9 }.map { it.second }

    private fun roomScreen(): GroupRoomViewModel {
        rooms.addGroup(room, "soup")
        pool.ensureGroupRelay(room)
        return ownWork.of(GroupRoomViewModel(app)).also { it.init("soup", room, rooms, pool, myKey) }
    }

    private fun GroupRoomViewModel.says(text: String = "Hello"): String {
        updateText(text)
        sendMessage(pool, signer)
        until("in the room") { messageText.value.isEmpty() && !sending.value }
        return messages.value.single { it.content == text }.id
    }

    @Test fun `a room's message says nothing when its relay takes it`() {
        says[roomHost] = true
        val id = roomScreen().says()
        until("it arrived") { inRoom().isNotEmpty() }
        delayed(2_500)
        assertNull(state(id))
        assertEquals(1, inRoom().size)
    }

    @Test fun `a room's message that isn't taken can be sent again or deleted`() {
        says[roomHost] = false
        val screen = roomScreen()
        val id = screen.says()
        assertEquals(1, untilNotSent(id).people)
        assertNull("said in one place", screen.sendError.value)
        says[roomHost] = true
        sends.retry(id)
        until("sent again") { inRoom().size == 2 }
        until("cleared") { state(id) == null }
        assertEquals(setOf(id), inRoom().map { it.id }.toSet())

        says[roomHost] = false
        val other = screen.says("Anyone?")
        untilNotSent(other)
        screen.deleteUnsent(other, pool)
        until("gone") { screen.messages.value.map { it.id } == listOf(id) }
        assertNull(state(other))
    }

    @Test fun `a room's message signed after the account changed isn't sent`() {
        says[roomHost] = true
        val screen = roomScreen()
        val slow = object : NostrSigner by signer {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
                rooms.reload(bob.pubkey)
                rooms.addGroup(room, "soup")
                return signer.signEvent(kind, content, tags, createdAt)
            }
        }
        screen.updateText("Hello")
        screen.sendMessage(pool, slow)
        until("done") { screen.messageText.value.isEmpty() && !screen.sending.value }
        delayed(500)
        assertEquals(0, inRoom().size)
        assertEquals(emptyList<String>(), rooms.getRoom(room, "soup")!!.messages.map { it.id })
    }

    @Test fun `a room's message that comes back from the relay was sent`() {
        val list = ownWork.of(GroupListViewModel(app))
        list.init(rooms, pool)
        val screen = roomScreen()
        val id = screen.says()
        untilNotSent(id)
        relays.events += roomHost to inRoom().single()
        list.subscribeToGroup(room, "soup")
        until("cleared") { state(id) == null }
        assertEquals(1, screen.messages.value.size)
    }
}
