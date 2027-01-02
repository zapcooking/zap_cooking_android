package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.db.DmPersistence
import cooking.zap.app.nostr.DmMessage
import cooking.zap.app.nostr.EncryptedMedia
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip29
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.MessageState
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.relayListsFor
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.GroupMessage
import cooking.zap.app.repo.GroupRepository
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.PrivateMessages
import cooking.zap.app.repo.RoomMessages
import cooking.zap.app.repo.WaitingList
import cooking.zap.app.repo.WaitingMessages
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The member's own messages that didn't reach everyone are still there after the app was closed
 * (issue #430), over the app's own relay pool and chats. All accounts are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeptMessagesTest {
    @get:Rule val limit: Timeout = Timeout.seconds(90)

    private class Person(name: String) {
        val keys = Keys.generate()
        val pubkey = keys.pubkey.toHex()
        val inbox = "$name-inbox.example.com"
    }

    private val me = Person("me")
    private val ann = Person("ann")
    private val bob = Person("bob")
    private val roomHost = "rooms.example.com"
    private val roomUrl = "wss://$roomHost"
    private val relays = FakeRelays()
    private val sends get() = relays.pool.messageSends
    private val storage = PhoneStorage()
    private val ownWork = OwnWork(this)
    /** What a host says to an event. */
    private val says = ConcurrentHashMap<String, Boolean>()

    /** The app, from when it's opened until it's closed. */
    private inner class Opened(val user: Person) {
        private val files = object : Application() {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = storage.file(name)
            override fun getApplicationContext(): Context = this
        }
        private val written = Channel<Pair<String, DmMessage>>(Channel.UNLIMITED)
        val messages = DmRepository(pubkeyHex = user.pubkey, persistence = withoutConstructor(
            DmPersistence::class.java, "writeChannel" to written, "scope" to CoroutineScope(Dispatchers.IO),
            "deleted" to ConcurrentHashMap.newKeySet<String>(), "writeLock" to Any(),
        ))
        val rooms = GroupRepository(files, user.pubkey)
        val signer = LocalSigner(user.keys.privkey, user.keys.pubkey)
        private val people = PrivateMessages(relays.pool, messages, relayListsFor())
        private val inRooms = RoomMessages(relays.pool, rooms)

        init {
            sends.slowMs = 300
            sends.giveUpMs = 1_500
            sends.kept = WaitingMessages(storage.waitingStore)
            messages.onOwnRemoved = { it.forEach(sends::forget) }
            rooms.onOwnRemoved = { it.forEach(sends::forget) }
        }

        fun send(vararg to: Person, text: String = "Soup?", file: EncryptedMedia.EncryptedFileMetadata? = null): DmMessage = runBlocking {
            assertTrue(people.send(
                signer, to.associate { it.pubkey to listOf("wss://${it.inbox}") }, text, replyToId = "a".repeat(64),
                emojiMap = mapOf("soup" to "https://example.com/soup.png"), file = file,
            ))
            chat(*to).last()
        }
        fun chat(vararg with: Person) = messages.getConversation(DmRepository.conversationKey(with.map { it.pubkey } + user.pubkey))

        fun join() = rooms.addGroup(roomUrl, "soup")
        fun inRoom() = rooms.getRoom(roomUrl, "soup")?.messages.orEmpty()
        fun sendToRoom(text: String = "Hello"): String = runBlocking {
            val event = signer.signEvent(Nip29.KIND_CHAT_MESSAGE, text, listOf(listOf("h", "soup", roomUrl)))
            assertTrue(inRooms.send(roomUrl, "soup", event, "b".repeat(64)))
            event.id
        }

        fun restore() = runBlocking { people.restore(user.pubkey); inRooms.restore(user.pubkey) }

        /** What the phone saves as sent, since the last time this was asked. */
        fun saved() = generateSequence { written.tryReceive().getOrNull()?.second }.toList().also { onPhone += it }
    }

    /** Sent messages, as the phone has them. */
    private val onPhone = CopyOnWriteArrayList<DmMessage>()

    /** The app is closed at once, and opened again. Relays remember what they got. */
    private fun Opened.reopened(user: Person = this.user): Opened {
        saved()
        relays.appRestarted()
        connect()
        return Opened(user).also {
            if (user === this.user) it.messages.seed(onPhone.map { m -> DmRepository.conversationKey(m.participants + user.pubkey) to m })
            it.restore()
        }
    }

    private fun connect() = runBlocking {
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } }
    }

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        for (person in listOf(ann, bob)) relays.events += "*" to NostrEvent.create(
            person.keys.privkey, person.keys.pubkey, Nip51.KIND_DM_RELAYS, "", listOf(listOf("relay", "wss://${person.inbox}")), 1_700_000_000,
        )
        relays.takes = { host, _ -> says[host] }
        connect()
    }

    @After fun down() {
        sends.clear()
        relays.close()
        ownWork.endThenResetMain()
    }

    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try { withTimeout(15_000) { while (!check()) delay(10) } } catch (e: Exception) { throw AssertionError("never: $what", e) }
    }
    private fun delayed(ms: Long) = runBlocking { delay(ms) }
    private fun got(person: Person) = relays.published.map { it.second }.filter { it.kind == 1059 && listOf("p", person.pubkey) in it.tags }
    private fun own() = got(me).distinctBy { it.id }
    private fun roomGot() = relays.published.filter { it.first == roomHost }.map { it.second.id }
    private fun state(id: String) = sends.states.value[id]
    private fun notSent(id: String) = state(id) as MessageState.NotSent
    private fun untilNotSent(id: String) = until("not sent") { state(id) is MessageState.NotSent }
    private fun file(user: Person = me) = storage.waiting[user.pubkey]
    private fun untilNothingKept() = until("nothing kept") { file() == null }

    @Test fun `a private message is there again after the app was closed, and only goes out when asked`() {
        relays.modes[ann.inbox] = FakeRelays.Mode.DOWN
        says[ann.inbox] = true
        val photo = EncryptedMedia.EncryptedFileMetadata("https://example.com/a.bin", "image/jpeg", "aes-gcm", "k", "n", "h", "o", 5L, "10x10", null, null)
        val app = Opened(me)
        val message = app.send(ann, file = photo)
        until("written") { file()?.contains(message.id) == true }

        val opened = app.reopened()
        // Only now, or the app that is closed could still have sent it.
        relays.modes.clear()
        assertEquals(listOf(message), opened.chat(ann))
        assertEquals(listOf(ann.pubkey), notSent(message.id).missing)
        assertTrue(notSent(message.id).canRetry())
        assertFalse("nothing new for the member", opened.messages.hasUnreadDms.value)
        relays.pool.sendToRelayOrEphemeral("wss://${ann.inbox}", """["REQ","else",{"kinds":[1]}]""", skipBadCheck = true)
        delayed(1_500)
        assertEquals("not by itself", 0, got(ann).size + own().size)

        sends.retry(message.id)
        until("the member's own copy") { own().isNotEmpty() }
        untilNothingKept()
        assertNull(state(message.id))
        assertEquals(1, got(ann).size)
        assertEquals(message.giftWrapId, own().single().id)

        val later = opened.reopened()
        assertEquals("sent, and saved as that", listOf(message.id), later.chat(ann).map { it.id })
        assertNull(state(message.id))
    }

    @Test fun `it's the same event again, also when the relay had it and the answer was lost`() {
        val app = Opened(me)
        val message = app.send(ann)
        until("it arrived") { got(ann).size == 1 }
        app.reopened()
        says[ann.inbox] = true
        sends.retry(message.id)
        until("again") { got(ann).size == 2 }
        assertEquals(1, got(ann).distinctBy { it.id }.size)
        untilNothingKept()
    }

    @Test fun `it's on the phone before a relay gets it, and only until one has it`() {
        val keptFirst = CopyOnWriteArrayList<Boolean>()
        storage.writeMs = 300
        relays.takes = { host, event ->
            if (host == ann.inbox || host == roomHost) keptFirst += file()?.contains(event.id) == true
            says[host]
        }
        says[ann.inbox] = true
        says[roomHost] = false
        val app = Opened(me).also { it.join() }
        app.send(ann)
        untilNothingKept()
        val id = app.sendToRoom()
        untilNotSent(id)
        assertTrue("a refusal doesn't end it", file()!!.contains(id))
        assertEquals(listOf(true, true), keptFirst.toList())
    }

    @Test fun `a file that can't be read is left alone, and messages still go out`() {
        storage.waiting[me.pubkey] = "not ours"
        says[ann.inbox] = false
        val app = Opened(me).also { it.restore() }
        val message = app.send(ann)
        untilNotSent(message.id)
        assertEquals("not ours", file())
        says[ann.inbox] = true
        sends.retry(message.id)
        until("the member's own copy") { own().isNotEmpty() }
        delayed(300)
        assertEquals("nor is it erased once nothing waits", "not ours", file())
    }

    @Test fun `a late yes takes it from the phone too`() {
        relays.takes = { host, _ -> if (host == ann.inbox) { Thread.sleep(2_500); true } else null }
        val app = Opened(me)
        untilNotSent(app.send(ann).id)
        assertTrue(file() != null)
        untilNothingKept()
        assertEquals(1, own().size)
    }

    @Test fun `in a group only the one who is missing gets it after the app was closed`() {
        says[ann.inbox] = true
        says[bob.inbox] = false
        val app = Opened(me)
        val message = app.send(ann, bob)
        untilNotSent(message.id)
        until("the member's own copy") { own().size == 1 }

        val opened = app.reopened()
        assertEquals(listOf(message.id), opened.chat(ann, bob).map { it.id })
        assertEquals(listOf(bob.pubkey) to 2, notSent(message.id).let { it.missing to it.people })
        says[bob.inbox] = true
        sends.retry(message.id)
        untilNothingKept()
        delayed(500)
        assertEquals(listOf(1, 2), listOf(got(ann).size, got(bob).size))
        assertEquals("the member's own copy isn't sent again", 1, relays.published.filter { it.second.id == message.giftWrapId }.distinctBy { it.first }.size.coerceAtMost(1))
        assertEquals(relays.published.filter { it.second.id == message.giftWrapId }.map { it.first }.distinct().size, relays.published.count { it.second.id == message.giftWrapId })
    }

    @Test fun `a room's message is there again too, and its relay can still have it`() {
        says[roomHost] = false
        val app = Opened(me).also { it.join(); it.rooms.setNotified(roomUrl, "soup", true) }
        val first = app.sendToRoom("one")
        val second = app.sendToRoom("two")
        untilNotSent(first)
        untilNotSent(second)
        app.rooms.markRead(roomUrl, "soup")

        var opened = app.reopened()
        assertEquals(listOf("one", "two"), opened.inRoom().map { it.content }.sorted())
        assertEquals("b".repeat(64), opened.inRoom()[0].replyToId)
        assertTrue(notSent(first).canRetry() && notSent(second).canRetry())
        assertFalse("seen before", opened.rooms.hasUnread(roomUrl, "soup"))
        delayed(500)
        assertEquals("not by itself", 2, roomGot().size)

        // It comes back from the relay.
        sends.cameBack(first, roomUrl)
        says[roomHost] = true
        sends.retry(second)
        untilNothingKept()
        assertEquals(listOf(first, second, second).sorted(), roomGot().sorted())

        // Without a restart in between it isn't shown twice, and one the room has already isn't unsent.
        says[roomHost] = false
        val third = opened.sendToRoom("three")
        untilNotSent(third)
        opened.saved()
        relays.appRestarted()
        connect()
        opened = Opened(me)
        opened.rooms.addMessage(roomUrl, "soup", GroupMessage(third, me.pubkey, "three", 1_800_000_000))
        opened.restore()
        assertNull(state(third))
        untilNothingKept()
    }

    @Test fun `another account doesn't see or send it, and it's there again when this one is back`() {
        says[ann.inbox] = false
        says[roomHost] = false
        val app = Opened(me).also { it.join() }
        val message = app.send(ann)
        val inRoom = app.sendToRoom()
        untilNotSent(message.id)
        untilNotSent(inRoom)

        val other = app.reopened(bob).also { it.join() }
        other.restore()
        assertEquals(emptyMap<String, MessageState>(), sends.states.value)
        assertEquals(0, sends.unsent)
        assertEquals(emptyList<DmMessage>(), other.messages.getConversation(DmRepository.conversationKey(listOf(ann.pubkey, me.pubkey))))
        assertEquals(emptyList<GroupMessage>(), other.inRoom())
        sends.retry(message.id)
        delayed(500)
        assertEquals(1, got(ann).size)

        val back = other.reopened(me)
        assertEquals(listOf(message.id), back.chat(ann).map { it.id })
        assertEquals(listOf(inRoom), back.inRoom().map { it.id })
        assertEquals(2, sends.unsent)

        // Signing out erases it.
        sends.clear()
        sends.kept!!.forget(me.pubkey)
        untilNothingKept()
        val again = back.reopened()
        assertEquals(emptyList<DmMessage>(), again.chat(ann))
        assertEquals(0, sends.unsent)
    }

    @Test fun `one that is deleted, or whose chat is gone, doesn't come back`() {
        for (host in listOf(ann.inbox, bob.inbox, roomHost)) says[host] = false
        val app = Opened(me).also { it.join() }
        val deleted = app.send(ann)
        val blocked = app.send(bob)
        val left = app.sendToRoom()
        listOf(deleted.id, blocked.id, left).forEach(::untilNotSent)
        sends.forget(deleted.id)
        app.messages.purgeUser(bob.pubkey)
        app.rooms.removeGroup(roomUrl, "soup")
        assertEquals(0, sends.unsent)
        untilNothingKept()
        val opened = app.reopened()
        assertEquals(emptyList<DmMessage>(), opened.chat(ann) + opened.chat(bob))
        assertEquals(emptyMap<String, MessageState>(), sends.states.value)
    }

    @Test fun `a room that isn't there any more when the app is opened drops its message`() {
        says[roomHost] = false
        val app = Opened(me).also { it.join() }
        untilNotSent(app.sendToRoom())
        app.rooms.onOwnRemoved = {}
        app.rooms.removeGroup(roomUrl, "soup")
        app.reopened()
        assertEquals(emptyMap<String, MessageState>(), sends.states.value)
        untilNothingKept()
    }

    @Test fun `a day later it's still there, but can't be sent any more`() {
        says[ann.inbox] = false
        val app = Opened(me)
        sends.retryForMs = 1_000
        val message = app.send(ann)
        untilNotSent(message.id)
        val opened = app.reopened()
        until("too late") { !notSent(message.id).canRetry() }
        says[ann.inbox] = true
        sends.retry(message.id)
        delayed(500)
        assertEquals(1, got(ann).size)
        assertEquals(listOf(message.id), opened.chat(ann).map { it.id })
    }

    @Test fun `when the phone is full it's sent all the same`() {
        storage.isFull = true
        says[ann.inbox] = true
        Opened(me).send(ann)
        until("sent") { own().isNotEmpty() }
    }

    @Test fun `one that was saved as sent isn't unsent, also when the app closed before that was noted`() {
        says[ann.inbox] = false
        val app = Opened(me)
        val message = app.send(ann)
        untilNotSent(message.id)
        onPhone += message
        val opened = app.reopened()
        assertEquals(listOf(message.id), opened.chat(ann).map { it.id })
        assertNull(state(message.id))
        untilNothingKept()
    }

    @Test fun `one to an account that the app blocks isn't shown`() {
        says[ann.inbox] = false
        val app = Opened(me)
        val message = app.send(ann)
        untilNotSent(message.id)
        until("written") { file() != null }
        storage.waiting[me.pubkey] = file()!!.replace(ann.pubkey, MuteRepository.APP_BLOCKED_PUBKEYS.first())
        app.reopened()
        assertNull(state(message.id))
        assertEquals(0, sends.unsent)
    }

    @Test fun `one sent while the earlier ones are still being read is kept with them`() {
        says[ann.inbox] = false
        val app = Opened(me)
        val first = app.send(ann, text = "first")
        untilNotSent(first.id)
        app.saved()
        relays.appRestarted()
        connect()
        storage.readMs = 800
        val opened = Opened(me)
        val second = opened.send(ann, text = "second")
        opened.restore()
        assertEquals(setOf(first.id, second.id), opened.chat(ann).map { it.id }.toSet())
        until("both kept") { file().let { it != null && first.id in it && second.id in it } }
    }

    @Test fun `what signing out deletes`() {
        fun list(kind: Int, title: String = "") = WaitingList(NostrEvent.create(me.keys.privkey, me.keys.pubkey, kind, "", emptyList()), "", title, null)
        fun told(messages: Int, vararg lists: WaitingList) = OwnLists.signOutMessage(messages, lists.toList())
        assertNull(told(0))
        assertEquals("You have 1 unsent message. Signing out deletes it from this phone.", told(1))
        assertEquals("You have 2 unsent messages. Signing out deletes them from this phone.", told(2))
        assertEquals(
            "You have unsent changes to your profile and follows. Signing out deletes those changes from this phone.",
            told(0, list(3), list(0)),
        )
        assertEquals(
            "You have unsent changes to your list \"Bakers\". Signing out deletes those changes from this phone.",
            told(0, list(30000, "Bakers")),
        )
        assertEquals(
            "You have 2 unsent messages, and unsent changes to your follows. Signing out deletes those messages and changes from this phone.",
            told(2, list(3)),
        )
        assertEquals(
            "You have 1 unsent message, and unsent changes to your follows. Signing out deletes that message and those changes from this phone.",
            told(1, list(3)),
        )
    }
}
