package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RoomChanges
import cooking.zap.app.repo.GroupRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A room taken off this phone stays off it, and stays on the member's own list, with the app's real
 * event router and repositories. Made-up rooms and accounts; every connection goes to a server in this test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomOffPhoneTest {
    private val ownWork = OwnWork(this)
    private val host = "rooms.example.com"
    private val url = "wss://$host"
    private val relays = FakeRelays()
    private val dir = kotlin.io.path.createTempDirectory("off-phone").toFile()
    private val signerKeys = Keys.generate()
    private val signer = LocalSigner(signerKeys.privkey, signerKeys.pubkey)
    private var clock = 1_000L

    private lateinit var phone: OwnListsPhone
    private lateinit var vm: GroupListViewModel
    private val here get() = phone.groups.getJoinedGroupKeys().map { it.second }.toSet()

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
        relays.takes = { _, _ -> true }
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        until("connection") { relays.pool.connectedCount.value >= RelayConfig.DEFAULTS.size }
        start(PhoneStorage())
        phone.groups.addGroup(url, "soup", localName = "Soup")
        relays.modes[host] = FakeRelays.Mode.DOWN
    }

    @After fun tearDown() {
        vm.reset()
        phone.close()
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private fun start(storage: PhoneStorage) {
        phone = OwnListsPhone(relays, signer, storage, dir).also { ownWork.of("OwnListsPhone", it.scope) }
        vm = ownWork.of(GroupListViewModel(phone.app))
        vm.roomChangesOn = { RoomChanges(it, connectMs = 300) }
        vm.init(phone.groups, relays.pool, pubkey = signer.pubkeyHex)
    }

    private fun restart() {
        vm.reset()
        phone.close()
        start(phone.storage)
    }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 25_000
        while (!done()) {
            assertTrue("no $what", System.currentTimeMillis() < end)
            Thread.sleep(10)
        }
    }

    /** Without a connection to the room's relay, leaving can't work. */
    private fun takeOff() {
        vm.leaveGroup(url, "soup", signer)
        until("end") { vm.roomChanges.value.singleOrNull()?.state?.let { it != RoomChange.State.UnderWay } == true }
        vm.removeFromPhone(vm.roomChanges.value.single())
        assertEquals(emptySet<String>(), here)
    }

    /** The member's own list arrives, newer than the last one. */
    private fun listArrives(vararg ids: String, on: String = url) = runBlocking {
        val tags = ids.map { listOf("group", it, on, it) }
        val list = NostrEvent.create(signerKeys.privkey, signerKeys.pubkey, 10009, "", tags, clock++)
        // What the router does after the groups needs parts that aren't here.
        runCatching { phone.router.processRelayEvent(list, "wss://relay.example.com", "self-data") }
    }

    private fun lists() = relays.published.map { it.second }.filter { it.kind == 10009 }.distinctBy { it.id }
        .map { list -> list.tags.filter { it[0] == "group" } }

    @Test fun `the member's own list doesn't bring it back, also a newer one or after a restart`() {
        takeOff()
        listArrives("soup")
        assertEquals(emptySet<String>(), here)
        listArrives("soup", "bread")
        assertEquals(setOf("bread"), here)
        restart()
        listArrives("soup", "bread", "stew")
        assertEquals(setOf("bread", "stew"), here)
    }

    @Test fun `nor does a list that writes the relay a little differently`() {
        takeOff()
        listArrives("soup", on = "$url/")
        phone.groups.addFromList("wss://Rooms.example.com/", "soup", null)
        assertEquals(emptySet<String>(), here)
    }

    @Test fun `taking it off sends nothing, and it stays on the next list the phone sends`() {
        takeOff()
        restart()
        Thread.sleep(500)
        assertEquals(emptyList<Any>(), relays.published.map { it.second })
        assertTrue(vm.silentJoin(url, "stew", signer))
        until("list") { lists().isNotEmpty() }
        assertEquals(setOf(listOf("group", "stew", url), listOf("group", "soup", url, "Soup")), lists().single().toSet())
    }

    @Test fun `only joining it again brings it back`() {
        takeOff()
        assertFalse(vm.silentJoin(url, "soup", signer)) // Its page was opened.
        assertEquals(emptySet<String>(), here)
        relays.modes.remove(host)
        vm.joinGroup(url, "soup", signer)
        until("list") { lists().isNotEmpty() }
        assertEquals(setOf("soup"), here)
        assertEquals(1, lists().single().size)
        restart()
        listArrives("soup")
        assertEquals(setOf("soup"), here)
        assertEquals(emptyList<Any>(), phone.groups.roomsOffPhone())
    }

    @Test fun `another account on this phone isn't affected`() {
        takeOff()
        phone.groups.reload("c".repeat(64))
        assertEquals(emptyList<Any>(), phone.groups.roomsOffPhone())
        phone.groups.addFromList(url, "soup", "Soup")
        assertEquals(setOf("soup"), here)
        phone.groups.reload(signer.pubkeyHex)
        listArrives("soup")
        assertEquals(emptySet<String>(), here)
    }

    @Test fun `a room they left or deleted is off the member's list too`() {
        takeOff()
        phone.groups.removeGroup(url, "soup")
        assertEquals(emptyList<Any>(), GroupRepository(phone.app, signer.pubkeyHex).roomsOffPhone())
    }

    @Test fun `an account that can't sign keeps it off too, until its page is opened`() {
        vm.leaveGroup(url, "soup", null)
        assertNull(phone.groups.getRoom(url, "soup"))
        listArrives("soup")
        assertNull(phone.groups.getRoom(url, "soup"))
        assertTrue(vm.silentJoin(url, "soup", null))
        assertNotNull(phone.groups.getRoom(url, "soup"))
    }
}
