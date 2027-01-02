package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.relayListsFor
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.newestAnswer
import cooking.zap.app.repo.slowToListen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * A private message goes to the relays the other person chose for messages. The app's own screens
 * and relay pool, with relays in this test that answer at once, and a phone that is slow to start
 * listening.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageRelaysTest {
    private class Person(val name: String) {
        val keys = Keys.generate()
        val pubkey = keys.pubkey.toHex()
        val inbox = "$name-inbox.example.com"
        val home = "$name-home.example.com"
    }

    private val me = Keys.generate()
    private val ann = Person("ann")
    private val bob = Person("bob")
    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("message-relays").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = synchronized(files) { files.getOrPut(name) { FakeSharedPreferences() } }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }
    private val relays = FakeRelays()
    private val messages = DmRepository(pubkeyHex = me.pubkey.toHex())
    private val lists = relayListsFor()
    private val ownWork = OwnWork(this)

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        KeyRepository(app).saveKeypair(me)
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        runBlocking { withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } } }
        relays.pool.slowToListen()
    }

    @After fun down() {
        ownWork.cancel()
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private fun Person.publishes(kind: Int, tag: String, host: String) {
        relays.events += "*" to NostrEvent.create(keys.privkey, keys.pubkey, kind, "", listOf(listOf(tag, "wss://$host")), 1_700_000_000)
    }

    private fun Person.publishesBoth() {
        publishes(Nip51.KIND_DM_RELAYS, "relay", inbox)
        publishes(10002, "r", home)
    }

    /** Where the messages for this person went. */
    private fun Person.got() = relays.published.filter { (_, e) -> e.kind == 1059 && listOf("p", pubkey) in e.tags }.map { it.first }.toSet()

    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try { withTimeout(20_000) { while (!check()) delay(20) } } catch (e: Exception) { throw AssertionError("never: $what", e) }
    }

    /** Answers [person] from the notification of their message. */
    private fun answerFromNotifications(person: Person) {
        val screen = NotificationsViewModel(app).also { ownWork.of(it) }
        for ((name, value) in listOf("relayPool" to relays.pool, "dmRepo" to messages, "relayListRepo" to lists)) {
            NotificationsViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(screen, value)
        }
        screen.sendDm(person.pubkey, "Soup at seven?")
        until("sent") { !screen.dmSending.value }
    }

    /** Opens the conversation, waits until it has looked everyone up, and sends one message. */
    private fun send(vararg to: Person) {
        val screen = DmConversationViewModel(app).also { ownWork.of(it) }
        screen.init(to[0].pubkey, messages, lists, relays.pool, myPubkeyHex = me.pubkey.toHex(), participantPubkeys = to.map { it.pubkey })
        until("everyone looked up") { to.all { it.pubkey in screen.allParticipantRelays.value } }
        screen.updateMessageText("Soup at seven?")
        screen.sendMessage(relays.pool)
        until("sent") { !screen.sending.value }
        assertEquals(null, screen.sendError.value)
    }

    private fun assertWentTo(host: String, person: Person) {
        until("${person.name} got it") { person.got().isNotEmpty() }
        assertEquals(person.name, setOf(host), person.got())
    }

    @Test fun `an answer from notifications goes to the relays they chose for messages`() {
        ann.publishesBoth()
        answerFromNotifications(ann)
        assertWentTo(ann.inbox, ann)
        assertEquals("kept for next time", listOf("wss://${ann.inbox}"), messages.getCachedDmRelays(ann.pubkey))
    }

    @Test fun `also when the app has seen those relays before, as for a private zap`() {
        ann.publishesBoth()
        val asked = Filter(kinds = listOf(Nip51.KIND_DM_RELAYS), authors = listOf(ann.pubkey), limit = 1)
        runBlocking { assertNotNull(relays.pool.newestAnswer("zap_dm_relay_${ann.pubkey.take(8)}", asked).event) }
        answerFromNotifications(ann)
        assertWentTo(ann.inbox, ann)
    }

    @Test fun `and to the relays they read when they chose none`() {
        ann.publishes(10002, "r", ann.home)
        answerFromNotifications(ann)
        assertWentTo(ann.home, ann)
    }

    @Test fun `a message goes to the relays they chose, or the ones they read`() {
        ann.publishesBoth()
        send(ann)
        assertWentTo(ann.inbox, ann)
        bob.publishes(10002, "r", bob.home)
        send(bob)
        assertWentTo(bob.home, bob)
    }

    @Test fun `a message to a group goes to the relays each person chose`() {
        ann.publishesBoth()
        bob.publishesBoth()
        send(ann, bob)
        assertWentTo(ann.inbox, ann)
        assertWentTo(bob.inbox, bob)
    }
}
