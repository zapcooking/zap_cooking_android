package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import cooking.zap.app.db.GroupMetaEntity
import cooking.zap.app.db.settings
import cooking.zap.app.db.withSettings
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip29
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.repo.GroupRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What an admin's edit of a room sends, and what the phone keeps of the room's settings.
 * Made-up rooms and accounts; every connection goes to a server in this test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomEditTest {
    private val ownWork = OwnWork(this)
    private val files = HashMap<String, SharedPreferences>()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
    }
    private val host = "rooms.example.com"
    private val url = "wss://$host"
    private val room = "soup"
    private val keys = Keys.generate()
    private val signer = LocalSigner(keys.privkey, keys.pubkey)
    private val me = signer.pubkeyHex
    private lateinit var relays: FakeRelays
    private lateinit var vm: GroupListViewModel

    @Before fun start() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        relays = FakeRelays()
        relays.takes = { _, _ -> true }
        vm = ownWork.of(GroupListViewModel(app))
    }

    @After fun stop() {
        vm.reset()
        relays.close()
        ownWork.endThenResetMain()
    }

    private fun repo() = GroupRepository(app, me)

    private fun until(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("no $what", System.currentTimeMillis() < end)
            Thread.sleep(10)
        }
    }

    /** The tags the relay got for one edit of the name. */
    private fun edit(repo: GroupRepository): List<List<String>> {
        vm.init(repo, relays.pool, pubkey = me)
        vm.updateMetadataOnRelay(url, room, name = "Stew", about = "", signer = signer)
        until("new name on the phone") { repo.getRoom(url, room)?.metadata?.name == "Stew" }
        return relays.published.single { it.second.kind == Nip29.KIND_EDIT_METADATA }.second.tags
    }

    private val onlyTheName = listOf(listOf("h", room), listOf("name", "Stew"))

    private fun relayRecord(vararg words: String): Nip29.GroupMetadata {
        val relay = Keys.generate()
        val tags = listOf(listOf("d", room), listOf("name", "Soup")) + words.map { listOf(it) }
        return Nip29.parseGroupMetadata(NostrEvent.create(relay.privkey, relay.pubkey, Nip29.KIND_GROUP_METADATA, "", tags))!!
    }

    @Test fun `an edit sends only what was edited when the room has no copy here`() {
        val repo = repo()
        repo.addGroup(url, room)
        assertNull(repo.getRoom(url, room)!!.metadata)
        assertEquals(onlyTheName, edit(repo))
        assertNull(repo.getRoom(url, room)!!.metadata!!.settings)
    }

    @Test fun `also for a room that only has a name from the member's list`() {
        val repo = repo()
        repo.addGroup(url, room, localName = "Soup")
        assertNull(repo.getRoom(url, room)!!.metadata!!.settings)
        assertEquals(onlyTheName, edit(repo))
        assertNull(repo.getRoom(url, room)!!.metadata!!.settings)
    }

    @Test fun `also after that room was saved and read back`() {
        repo().addGroup(url, room, localName = "Soup")
        val repo = repo()
        assertEquals("Soup", repo.getRoom(url, room)!!.metadata!!.name)
        assertNull(repo.getRoom(url, room)!!.metadata!!.settings)
        assertEquals(onlyTheName, edit(repo))
    }

    @Test fun `a private room stays private on the phone after an edit`() {
        val repo = repo()
        repo.addGroup(url, room)
        repo.updateMetadata(url, room, relayRecord("private", "restricted").copy(about = "Broth"))
        assertEquals(onlyTheName, edit(repo))
        val kept = repo.getRoom(url, room)!!.metadata!!
        assertEquals(Nip29.GroupSettings(isPrivate = true, isClosed = false, isRestricted = true), kept.settings)
        assertEquals("Broth", kept.about)
    }

    @Test fun `an edit sends the description and picture too when they are filled in`() {
        val repo = repo()
        repo.addGroup(url, room)
        vm.init(repo, relays.pool, pubkey = me)
        vm.updateMetadataOnRelay(url, room, " Stew ", " Slow ", " https://example.com/a.png ", signer)
        until("new name on the phone") { repo.getRoom(url, room)?.metadata?.name == "Stew" }
        assertEquals(
            onlyTheName + listOf(listOf("about", "Slow"), listOf("picture", "https://example.com/a.png")),
            relays.published.single { it.second.kind == Nip29.KIND_EDIT_METADATA }.second.tags
        )
        val kept = repo.getRoom(url, room)!!.metadata!!
        assertEquals("Slow" to "https://example.com/a.png", kept.about to kept.picture)
    }

    @Test fun `the relay's record says what the settings are`() {
        assertEquals(Nip29.GroupSettings(isPrivate = false, isClosed = false), relayRecord().settings)
        assertEquals(
            Nip29.GroupSettings(isPrivate = true, isClosed = true, isRestricted = true, isHidden = true),
            relayRecord("private", "closed", "restricted", "hidden").settings
        )
    }

    @Test fun `saved settings come back, and settings nobody read stay unknown`() {
        val private = Nip29.GroupSettings(isPrivate = true, isClosed = true, isRestricted = true, isHidden = true)
        val open = Nip29.GroupSettings(isPrivate = false, isClosed = false)
        for (known in listOf(private, open)) assertEquals(known, GroupMetaEntity().withSettings(known).settings())
        assertNull(GroupMetaEntity().withSettings(null).settings())
        // A row an earlier version saved: its "not private" may never have been read from the relay.
        assertNull(GroupMetaEntity(name = "Soup", isPrivate = false).settings())
    }

    @Test fun `only an admin on the relay's list gets the admin's buttons`() {
        val repo = repo()
        vm.init(repo, relays.pool, pubkey = me)
        fun mine() = vm.canManage(repo.getRoom(url, room), me)
        assertFalse(mine())
        repo.addGroup(url, room, localName = "Soup")
        assertFalse(mine())
        repo.updateAdmins(url, room, listOf("another"))
        assertFalse(mine())
        repo.updateAdmins(url, room, listOf("another", me))
        assertTrue(mine())
        assertFalse(vm.canManage(repo.getRoom(url, room), null))
    }

    @Test fun `a room created now has them until the list arrives`() {
        val repo = repo()
        vm.init(repo, relays.pool, pubkey = me)
        vm.createGroup(url, "Bread", signer, isPrivate = true)
        until("room") { repo.joinedGroups.value.isNotEmpty() }
        val made = repo.joinedGroups.value.single().groupId
        fun mine() = vm.canManage(repo.getRoom(url, made), me)
        assertTrue(mine())
        repo.updateAdmins(url, made, listOf("another"))
        assertFalse(mine())
        repo.updateAdmins(url, made, listOf(me))
        assertTrue(mine())
    }
}
