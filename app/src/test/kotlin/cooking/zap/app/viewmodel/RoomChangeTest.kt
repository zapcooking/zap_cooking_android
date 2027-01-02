package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip29
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RoomChanges
import cooking.zap.app.repo.GroupRepository
import cooking.zap.app.viewmodel.RoomChange.Action
import cooking.zap.app.viewmodel.RoomChange.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What the pages show for each change to a room, against a relay that keeps its own records and wants
 * a login. Made-up rooms and accounts; every connection goes to a server in this test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomChangeTest {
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
    private val relayKeys = Keys.generate()
    private val bob = "b".repeat(64)
    private val eve = "e".repeat(64)

    // What the relay has.
    private var members = listOf(me, bob, eve)
    private var admins = mapOf(me to "admin")
    private val names = HashMap<String, String>()
    private var clock = 100L

    private lateinit var relays: FakeRelays
    private lateinit var vm: GroupListViewModel
    private lateinit var repo: GroupRepository

    /** One change, what the relay gets for it, and whether the phone shows it as done. */
    private inner class Case(
        val action: Action, val kind: Int, val target: String? = null, val ask: (NostrSigner?) -> Unit, val shown: () -> Boolean,
    )

    private fun now() = repo.getRoom(url, room)

    private val cases = listOf(
        Case(Action.EDIT, 9002, ask = { vm.updateMetadataOnRelay(url, room, "Stew", "", "", it) }) { now()?.metadata?.name == "Stew" },
        Case(Action.INVITE, 9009, ask = { vm.createInvite(url, room, it) }) { vm.inviteCodes.value["$url|$room"] != null },
        Case(Action.ROLE, 9000, bob, { vm.putUser(url, room, bob, listOf("admin"), it) }) { bob in now()!!.admins },
        Case(Action.REMOVE, 9001, bob, { vm.removeUser(url, room, bob, it) }) { bob !in now()!!.members },
        Case(Action.LEAVE, 9022, ask = { vm.leaveGroup(url, room, it) }) { now() == null },
        Case(Action.DELETE, 9008, ask = { vm.deleteGroup(url, room, it) }) { now() == null },
    )

    @Before fun start() = begin()

    @After fun stop() = end()

    private fun begin() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        files.clear()
        members = listOf(me, bob, eve)
        admins = mapOf(me to "admin")
        names.clear()
        clock = 100
        relays = FakeRelays()
        relays.keepsRooms += host
        relays.takes = { on, event -> if (on == host) make(event) else true }
        relays.pool.autoApproveRelayAuth(url)
        relays.pool.setAuthSigner { relay, challenge ->
            signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        repo = GroupRepository(app, me)
        vm = ownWork.of(GroupListViewModel(app))
        vm.roomChangesOn = { RoomChanges(it, askMs = 1_000, loginMs = 1_500, answerMs = 1_000) }
        for (id in listOf(room, "bread")) {
            names[id] = "Soup"
            repo.addGroup(url, id, localName = "Soup")
            repo.updateAdmins(url, id, listOf(me))
            repo.updateMembers(url, id, members)
            tell(id)
        }
        vm.init(repo, relays.pool, pubkey = me)
    }

    private fun end() {
        vm.reset()
        relays.pool.disconnectAll()
        relays.close()
        ownWork.endThenResetMain()
    }

    private fun eachCase(cases: List<Case> = this.cases, test: (Case) -> Unit) {
        for (case in cases) {
            end()
            begin()
            try {
                test(case)
            } catch (e: Throwable) {
                throw AssertionError("${case.action}: ${e.message}", e)
            }
        }
    }

    /** The relay's records of a room, newer than its last ones. */
    private fun tell(id: String) {
        clock++
        relays.events.removeAll { (_, e) -> e.kind in 39000..39002 && listOf("d", id) in e.tags }
        val name = names[id] ?: return
        fun record(kind: Int, tags: List<List<String>>) =
            NostrEvent.create(relayKeys.privkey, relayKeys.pubkey, kind, "", listOf(listOf("d", id)) + tags, clock)
        relays.events += host to record(39000, listOf(listOf("name", name), listOf("private"), listOf("closed")))
        relays.events += host to record(39001, admins.map { (who, role) -> listOf("p", who, role) })
        relays.events += host to record(39002, members.map { listOf("p", it) })
    }

    /** Makes the change, as our relay does. */
    private fun make(event: NostrEvent): Boolean {
        val id = event.tags.first { it[0] == "h" }[1]
        fun tag(name: String) = event.tags.firstOrNull { it[0] == name }
        when (event.kind) {
            9000 -> tag("p")!!.let { admins = admins + (it[1] to it[2]) }
            9001 -> members = members - tag("p")!![1]
            9002 -> tag("name")?.let { names[id] = it[1] }
            9007 -> names[id] = "Group"
            9008 -> names.remove(id)
            9022 -> members = members - event.pubkey
        }
        tell(id)
        return true
    }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("no $what", System.currentTimeMillis() < end)
            Thread.sleep(10)
        }
    }

    /** The room's page was opened, and closed again a moment ago. */
    private fun openAndCloseRoom() {
        vm.subscribeToGroup(url, room)
        vm.refreshGroupReplaceableState(url, room)
        until("login") { relays.pool.isLoginAccepted(url) }
        vm.unsubscribeFromGroup(url, room)
    }

    private fun settled(): RoomChange? {
        until("end") { vm.roomChanges.value.none { it.state == State.UnderWay } }
        return vm.roomChanges.value.singleOrNull()
    }

    private fun sent(kind: Int) = relays.published.filter { it.first == host && it.second.kind == kind }.map { it.second }

    @Test fun `with notifications off in every room, a change made right after closing the room's page arrives`() = eachCase { case ->
        openAndCloseRoom()
        assertFalse(relays.pool.isRelayConnected(url))
        case.ask(signer)
        assertNull(settled())
        assertEquals(emptyList<Any>(), relays.refused)
        assertEquals(1, sent(case.kind).size)
        assertTrue(case.shown())
    }

    @Test fun `with notifications on it arrives too`() = eachCase { case ->
        vm.setGroupNotified(url, room, true)
        openAndCloseRoom()
        assertTrue(relays.pool.isRelayConnected(url))
        case.ask(signer)
        assertNull(settled())
        assertEquals(emptyList<Any>(), relays.refused)
        assertEquals(1, sent(case.kind).size)
        assertTrue(case.shown())
        assertEquals(1, relays.connections.count { it == host })
        // Or its connection would stay open, now and after every start.
        if (now() == null) assertFalse(vm.isGroupNotified(url, room))
    }

    @Test fun `nothing is shown as done before the relay's yes, and a second tap does nothing`() = eachCase { case ->
        relays.takes = { on, event -> if (on == host) { Thread.sleep(600); make(event) } else true }
        case.ask(signer)
        until("change at the relay") { sent(case.kind).isNotEmpty() }
        case.ask(signer)
        assertFalse(case.shown())
        assertTrue(vm.roomChanges.value.underWay(url, room, case.action, case.target))
        assertNull(settled())
        assertTrue(case.shown())
        assertEquals(1, sent(case.kind).size)
    }

    @Test fun `the relay's no leaves the phone as it was, and is kept until a page showed it`() = eachCase { case ->
        relays.takes = { _, _ -> false }
        relays.reason = "restricted: group admin access required"
        val before = now()
        case.ask(signer)
        val change = settled()!!
        assertEquals(case.action to case.target, change.action to change.target)
        assertEquals(State.Refused(relays.reason), change.state)
        assertFalse(case.shown())
        assertEquals(before?.members to before?.admins, now()?.members to now()?.admins)
        vm.dismissChange(change)
        assertEquals(emptyList<RoomChange>(), vm.roomChanges.value)
    }

    @Test fun `without an answer the relay's record decides, here that it wasn't made`() = eachCase { case ->
        relays.takes = { _, _ -> null }
        case.ask(signer)
        // Codes can't be read back.
        assertEquals(if (case.action == Action.INVITE) State.Unknown else State.NotMade, settled()!!.state)
        assertFalse(case.shown())
        assertEquals(emptyList<Any>(), relays.published.filter { it.second.kind == 10009 })
        // Trying again can work.
        relays.takes = { on, event -> if (on == host) make(event) else true }
        vm.roomChanges.value.single().tryAgain()
        assertNull(settled())
        assertTrue(case.shown())
    }

    @Test fun `when the answer gets lost on the way, the relay's record decides, here that it was made`() = eachCase { case ->
        openAndCloseRoom()
        relays.dropsAfter = { it.kind == case.kind }
        case.ask(signer)
        val change = settled()
        if (case.action == Action.INVITE) {
            assertEquals(State.Unknown, change!!.state)
            assertFalse(case.shown())
        } else {
            assertNull(change)
            assertTrue(case.shown())
        }
    }

    @Test fun `and also when the network comes back while the app finds out`() {
        for (made in listOf(true, false)) eachCase(cases.filter { it.action != Action.INVITE }) { case ->
            relays.takes = { on, event -> if (on == host && made) make(event); if (on == host) null else true }
            val lost = java.util.concurrent.atomic.AtomicBoolean()
            relays.sendsFirst = { name ->
                if (name.startsWith("grp-ask") && sent(case.kind).isNotEmpty() && lost.compareAndSet(false, true)) {
                    val before = relays.connections.size
                    relays.pool.reconnectAll()
                    until("new connection") { relays.connections.size > before }
                }
                emptyList()
            }
            case.ask(signer)
            assertEquals("made: $made", if (made) null else State.NotMade, settled()?.state)
            assertEquals("made: $made", made, case.shown())
            assertTrue(lost.get())
            assertEquals(1, sent(case.kind).size)
            assertEquals("logins", 2, relays.logins.count { it.first == host })
        }
    }

    /** As in the app, the answer can still come when the connection is back. */
    private fun waitsLongerThanAReconnect() {
        vm.roomChangesOn = { RoomChanges(it, askMs = 1_000, loginMs = 1_500, answerMs = 6_000) }
    }

    private val someCases = cases.filter { it.action == Action.REMOVE || it.action == Action.LEAVE }

    @Test fun `when the member declines the next login, nobody says the relay said no`() = eachCase(someCases) { case ->
        waitsLongerThanAReconnect()
        // Nothing can be read without a login, the room's record neither.
        relays.wantsLogin += host
        relays.pool.setAuthSigner { relay, challenge ->
            check(sent(case.kind).isEmpty()) { "declined" }
            signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        relays.dropsAfter = { it.kind == case.kind }
        case.ask(signer)
        assertEquals(State.Unknown, settled()!!.state)
        assertFalse(case.shown())
        assertEquals(1, sent(case.kind).size)
        assertEquals(emptyList<Any>(), relays.refused)
    }

    @Test fun `when finding out would take a third login, nobody says it worked or didn't`() =
        eachCase { case -> twoLoginsAndNoAnswer(case) }

    @Test fun `also when the connection is back before the app stops waiting`() = eachCase(someCases) { case ->
        waitsLongerThanAReconnect()
        twoLoginsAndNoAnswer(case)
        assertEquals(emptyList<Any>(), relays.refused)
    }

    private fun twoLoginsAndNoAnswer(case: Case) {
        // The rooms' own requests need no login here, so every login below is for the change.
        relays.publicRooms += listOf(room, "bread")
        val signed = java.util.concurrent.atomic.AtomicInteger()
        relays.pool.setAuthSigner { relay, challenge ->
            // The first login is for a connection that is replaced meanwhile, and the second one is accepted.
            if (signed.incrementAndGet() == 1) {
                relays.pool.forceReconnectAll()
                until("connection") { relays.pool.isRelayConnected(url) }
            }
            signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        relays.dropsAfter = { it.kind == case.kind }
        case.ask(signer)
        // The room can show the relay's own record by now: its requests come back with the connection.
        assertEquals(State.Unknown, settled()!!.state)
        assertEquals(1, sent(case.kind).size)
        Thread.sleep(300)
        assertEquals(2, signed.get())
    }

    @Test fun `when the record can't be read either, nobody says it worked or didn't`() = eachCase { case ->
        relays.takes = { _, _ -> relays.modes[host] = FakeRelays.Mode.SILENT; null }
        case.ask(signer)
        assertEquals(State.Unknown, settled()!!.state)
        assertFalse(case.shown())
        assertNotNull(now())
    }

    @Test fun `closing the page while it waits doesn't lose the change, and the connection closes after it`() = eachCase { case ->
        vm.subscribeToGroup(url, room)
        relays.takes = { on, event -> if (on == host) { Thread.sleep(500); make(event) } else true }
        case.ask(signer)
        vm.unsubscribeFromGroup(url, room)
        assertNull(settled())
        assertTrue(case.shown())
        assertEquals(1, sent(case.kind).size)
        until("closed connection") { !relays.pool.isRelayConnected(url) }
    }

    @Test fun `after switching accounts a change of the last one does nothing here`() = eachCase { case ->
        relays.takes = { on, event -> if (on == host) { Thread.sleep(500); make(event) } else true }
        case.ask(signer)
        until("change at the relay") { sent(case.kind).isNotEmpty() }
        vm.reset()
        assertEquals(emptyList<RoomChange>(), vm.roomChanges.value)
        Thread.sleep(1_000)
        assertEquals(emptyList<RoomChange>(), vm.roomChanges.value)
        assertEquals(emptyMap<String, String>(), vm.inviteCodes.value)
        // Not the whole room: what the relay has on it can still be on its way from before.
        assertFalse(case.shown())
        assertEquals(emptyList<Any>(), relays.published.filter { it.second.kind == 10009 })
    }

    @Test fun `a change nobody signed was never sent`() = eachCase { case ->
        case.ask(object : NostrSigner by signer {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent =
                throw IllegalStateException("no")
        })
        assertEquals(State.NotSigned, settled()!!.state)
        assertFalse(case.shown())
        assertEquals(emptyList<Any>(), sent(case.kind) + relays.refused)
    }

    @Test fun `nor is one without a login`() = eachCase { case ->
        relays.loginAnswer = false
        case.ask(signer)
        assertEquals(State.NotSent, settled()!!.state)
        assertFalse(case.shown())
        assertEquals(emptyList<Any>(), sent(case.kind) + relays.refused)
    }

    @Test fun `adding a member waits for the relay too`() {
        val new = "a".repeat(64)
        relays.takes = { _, _ -> null }
        vm.putUser(url, room, new, emptyList(), signer)
        assertEquals(State.NotMade, settled()!!.state)
        assertFalse(new in now()!!.members)
        relays.takes = { _, _ -> members = members + new; tell(room); true }
        vm.roomChanges.value.single().tryAgain()
        assertNull(settled())
        assertTrue(new in now()!!.members)
        assertFalse(new in now()!!.admins)
    }

    @Test fun `a role our relay doesn't list can't be checked`() {
        relays.takes = { _, _ -> null }
        vm.putUser(url, room, bob, listOf("cook"), signer)
        assertEquals(State.Unknown, settled()!!.state)
    }

    @Test fun `leaving a room you already left works`() {
        relays.takes = { _, event ->
            if (event.kind == 9022) { members = members - me; tell(room) }
            false
        }
        relays.reason = "invalid: not a member of this group"
        vm.leaveGroup(url, room, signer)
        assertNull(settled())
        assertNull(now())
    }

    /** The relay said no to leaving, or didn't answer when [reason] is null, and has these records left. */
    private fun leaveWith(reason: String?, list: Boolean, group: Boolean): RoomChange? {
        relays.events.removeAll { (_, e) ->
            listOf("d", room) in e.tags && (e.kind == 39002 && !list || e.kind == 39000 && !group)
        }
        relays.reason = reason.orEmpty()
        relays.takes = { _, _ -> if (reason == null) null else false }
        vm.leaveGroup(url, room, signer)
        return settled()
    }

    @Test fun `a group that was deleted on the relay can be left`() {
        assertNull(leaveWith("invalid: not a member of this group", list = false, group = false))
        assertNull(now())
    }

    @Test fun `a missing member list alone doesn't show that we left`() {
        val no = "invalid: not a member of this group"
        assertEquals(State.Refused(no), leaveWith(no, list = false, group = true)!!.state)
        assertNotNull(now())
    }

    @Test fun `nor do missing records on a relay that never took a login`() {
        relays.keepsRooms -= host
        assertEquals(State.Unknown, leaveWith(null, list = false, group = false)!!.state)
        assertNotNull(now())
    }

    @Test fun `a group that can't be left can be taken off this phone, whatever the reason`() {
        val reasons = mapOf<String, () -> Unit>(
            "no" to { relays.reason = "error"; relays.takes = { _, _ -> false } },
            "not made" to { relays.takes = { _, _ -> null } },
            "unknown" to { relays.takes = { _, _ -> relays.modes[host] = FakeRelays.Mode.SILENT; null } },
            "no login" to { relays.loginAnswer = false },
            "no relay" to {
                relays.modes[host] = FakeRelays.Mode.DOWN
                vm.roomChangesOn = { RoomChanges(it, connectMs = 500) }
            },
        )
        for ((why, prepare) in reasons) {
            end()
            begin()
            prepare()
            vm.setGroupNotified(url, room, true)
            vm.leaveGroup(url, room, signer)
            val change = settled()
            assertNotNull(why, change)
            assertNotNull(why, now())
            vm.removeFromPhone(change!!)
            assertNull(why, now())
            assertNotNull(why, repo.getRoom(url, "bread"))
            assertEquals(why, emptyList<RoomChange>(), vm.roomChanges.value)
            assertFalse(why, vm.isGroupNotified(url, room))
            until("$why: closed connection") { !relays.pool.isRelayConnected(url) }
            // The member's own list still has it, and keeps it: see RoomOffPhoneTest.
            assertEquals(why, emptyList<Any>(), relays.published.filter { it.second.kind == 10009 })
        }
    }

    @Test fun `only a leave that didn't go through offers that`() {
        relays.takes = { _, _ -> false }
        vm.deleteGroup(url, room, signer)
        vm.removeFromPhone(settled()!!)
        assertNotNull(now())
        vm.dismissChange(vm.roomChanges.value.single())
        relays.takes = { _, _ -> Thread.sleep(500); false }
        vm.leaveGroup(url, room, signer)
        vm.removeFromPhone(vm.roomChanges.value.single())
        assertNotNull(now())
        settled()
    }

    @Test fun `a refused delete stays refused when the relay shows no group`() {
        relays.events.removeAll { it.second.kind == 39000 }
        relays.takes = { _, _ -> false }
        relays.reason = "restricted: only relay admin can delete groups"
        vm.deleteGroup(url, room, signer)
        assertEquals(State.Refused(relays.reason), settled()!!.state)
        assertNotNull(now())
    }

    @Test fun `an unanswered delete needs a login to know that the group is gone`() {
        relays.events.removeAll { it.second.kind == 39000 }
        relays.takes = { _, _ -> null }
        relays.keepsRooms -= host
        vm.deleteGroup(url, room, signer)
        assertEquals(State.Unknown, settled()!!.state)
        assertNotNull(now())
        relays.keepsRooms += host
        vm.roomChanges.value.single().tryAgain()
        assertNull(settled())
        assertNull(now())
    }

    @Test fun `an account that can't sign can still take a room off the phone, and nothing else`() {
        vm.removeUser(url, room, bob, null)
        assertEquals(State.NotSigned, settled()!!.state)
        assertTrue(bob in now()!!.members)
        vm.leaveGroup(url, room, null)
        assertNull(now())
        assertEquals(emptyList<Any>(), relays.published.filter { it.first == host })
    }

    @Test fun `joining logs in first too`() {
        openAndCloseRoom()
        vm.joinGroup(url, "stew", signer, inviteCode = "abc")
        until("room") { repo.getRoom(url, "stew") != null }
        assertEquals(emptyList<Any>(), relays.refused)
        assertEquals(listOf(listOf("h", "stew"), listOf("code", "abc")), sent(9021).single().tags)
        assertNull(settled())
    }

    private fun lists() = relays.published.filter { it.second.kind == 10009 }

    private fun assertNotJoined() {
        assertNull(repo.getRoom(url, "stew"))
        assertFalse((url to "stew") in repo.getJoinedGroupKeys())
        assertEquals(emptyList<Any>(), lists())
    }

    /** The relay is back to normal, and the same request goes through. */
    private fun assertJoinsOnTryAgain() {
        relays.modes.remove(host)
        relays.takes = { on, event -> if (on == host) make(event) else true }
        vm.roomChanges.value.single().tryAgain()
        assertNull(settled())
        assertNotNull(repo.getRoom(url, "stew"))
        assertEquals(listOf(listOf("h", "stew"), listOf("code", "abc")), sent(9021).last().tags)
        until("list") { lists().isNotEmpty() }
    }

    @Test fun `with the relay down, joining adds nothing and can be tried again`() {
        vm.roomChangesOn = { RoomChanges(it, connectMs = 1_000, askMs = 1_000, loginMs = 1_500, answerMs = 1_000) }
        relays.modes[host] = FakeRelays.Mode.DOWN
        vm.joinGroup(url, "stew", signer, inviteCode = "abc")
        assertTrue(vm.roomChanges.value.underWay(url, "stew", Action.JOIN))
        assertEquals(State.NotSent, settled()!!.state)
        assertEquals(emptyList<Any>(), sent(9021))
        Thread.sleep(300)
        assertNotJoined()
        // Drop the connection that failed: a member would wait for the app to try it again.
        relays.pool.disconnectAll()
        assertJoinsOnTryAgain()
    }

    @Test fun `joining works as soon as the relay is back, also after its preview couldn't be loaded`() {
        relays.modes[host] = FakeRelays.Mode.DOWN
        relays.pool.sendToRelayOrEphemeral(url, """["REQ","preview",{"kinds":[39000],"#d":["stew"]}]""")
        until("failed preview") { relays.pool.getRelayCooldownRemaining(url) > 0 }
        relays.modes.remove(host)
        vm.joinGroup(url, "stew", signer)
        assertNull(settled())
        assertNotNull(repo.getRoom(url, "stew"))
        assertEquals(1, sent(9021).size)
    }

    @Test fun `without an answer, joining adds nothing and can be tried again`() {
        relays.takes = { on, _ -> if (on == host) null else true }
        vm.joinGroup(url, "stew", signer, inviteCode = "abc")
        assertEquals(State.Unknown, settled()!!.state)
        assertEquals(1, sent(9021).size)
        Thread.sleep(300)
        assertNotJoined()
        assertJoinsOnTryAgain()
    }

    @Test fun `without an answer, the relay's own record says whether joining worked`() {
        relays.takes = { on, _ -> if (on == host) null else true }
        names["stew"] = "Stew"
        members = listOf(bob)
        tell("stew")
        vm.joinGroup(url, "stew", signer)
        assertEquals(State.NotMade, settled()!!.state)
        Thread.sleep(300)
        assertNotJoined()
        members = listOf(bob, me)
        tell("stew")
        vm.roomChanges.value.single().tryAgain()
        assertNull(settled())
        assertNotNull(repo.getRoom(url, "stew"))
        until("list") { lists().isNotEmpty() }
    }

    @Test fun `the relay's no to joining adds nothing, unless we're in already`() {
        relays.takes = { on, _ -> on != host }
        relays.reason = "blocked: wrong code"
        vm.joinGroup(url, "stew", signer)
        assertEquals(State.Refused(relays.reason), settled()!!.state)
        Thread.sleep(300)
        assertNotJoined()
        relays.reason = "duplicate: already a member"
        vm.roomChanges.value.single().tryAgain()
        assertNull(settled())
        assertNotNull(repo.getRoom(url, "stew"))
    }

    @Test fun `a used code doesn't matter when the relay has us in the group`() {
        relays.takes = { on, _ -> on != host }
        relays.reason = "invalid: code already used"
        names["stew"] = "Stew"
        members = listOf(bob, me)
        tell("stew")
        vm.joinGroup(url, "stew", signer, inviteCode = "abc")
        assertNull(settled())
        assertNotNull(repo.getRoom(url, "stew"))
        until("list") { lists().isNotEmpty() }
    }

    @Test fun `switching accounts while a request to join is being signed leaves nothing for the next one`() {
        val asked = java.util.concurrent.CountDownLatch(1)
        val answered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val ended = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val app = object : NostrSigner by signer {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
                if (kind != 9021) return signer.signEvent(kind, content, tags, createdAt)
                asked.countDown()
                try {
                    answered.await()
                } catch (e: Throwable) {
                    ended.set(e)
                    throw e
                }
                return signer.signEvent(kind, content, tags, createdAt)
            }
        }
        vm.joinGroup(url, "stew", app)
        assertTrue(asked.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val shown = java.util.concurrent.CopyOnWriteArrayList<RoomChange>()
        vm.reset()
        val watching = CoroutineScope(Dispatchers.Default).launch { vm.roomChanges.collect { shown += it } }
        val next = GroupRepository(this.app, eve)
        vm.init(next, relays.pool, pubkey = eve)
        until("end of the request") { ended.get() != null }
        answered.complete(Unit)
        Thread.sleep(500)
        watching.cancel()
        assertTrue(ended.get() is kotlinx.coroutines.CancellationException)
        assertEquals(emptyList<Any>(), shown)
        assertEquals(emptyList<Any>(), next.getJoinedGroupKeys().filter { it.second == "stew" })
        assertEquals(emptyList<Any>(), sent(9021))
        assertNotJoined()
    }

    @Test fun `a code is gone once the page that showed it is closed`() {
        vm.createInvite(url, room, signer)
        assertNull(settled())
        val code = vm.inviteCodes.value.getValue("$url|$room")
        assertEquals(listOf(listOf("h", room), listOf("code", code)), sent(9009).single().tags)
        vm.forgetInviteCode(url, room)
        assertEquals(emptyMap<String, String>(), vm.inviteCodes.value)
    }

    private fun saved(account: String) = GroupRepository(app, account).getJoinedGroupKeys().map { it.second }.toSet()

    /** [ask] is on its way when the list here is put away, as before another account signs in, and then goes through. */
    private fun putAwayDuring(kind: Int, ask: () -> Unit) {
        // Made, but the answer never comes. The relay's own record has it.
        relays.takes = { on, event -> if (on == host) { make(event); null } else true }
        ask()
        until("request") { sent(kind).isNotEmpty() }
        relays.pool.disconnectAll()
        repo.clear()
    }

    private fun wentThrough() {
        assertNull(settled())
        Thread.sleep(500)
    }

    @Test fun `leaving that ends after the list was put away leaves the list as it was`() {
        putAwayDuring(9022) { vm.leaveGroup(url, room, signer) }
        wentThrough()
        assertEquals(setOf(room, "bread"), saved(me))
        assertEquals(emptyList<Any>(), lists())
        repo.reload(me)
        assertEquals(setOf(room, "bread"), repo.getJoinedGroupKeys().map { it.second }.toSet())
    }

    @Test fun `joining that ends after the list was put away leaves the list as it was`() {
        names["stew"] = "Stew"
        putAwayDuring(9021) { vm.joinGroup(url, "stew", signer) }
        wentThrough()
        assertEquals(setOf(room, "bread"), saved(me))
        assertEquals(emptyList<Any>(), lists())
    }

    @Test fun `joining that ends once another account is here changes neither list`() {
        names["stew"] = "Stew"
        GroupRepository(app, eve).addGroup(url, "pie")
        putAwayDuring(9021) { vm.joinGroup(url, "stew", signer) }
        repo.reload(eve)
        wentThrough()
        assertEquals(setOf("pie"), saved(eve))
        assertEquals(setOf("pie"), repo.getJoinedGroupKeys().map { it.second }.toSet())
        assertEquals(setOf(room, "bread"), saved(me))
        assertEquals(emptyList<Any>(), lists())
    }

    @Test fun `an empty list is sent only after leaving the last group`() {
        fun sentLists() = lists().map { (_, list) -> list.tags.filter { it[0] == "group" }.map { it[1] }.toSet() }.toSet()
        vm.leaveGroup(url, "bread", signer)
        assertNull(settled())
        until("list") { sentLists() == setOf(setOf(room)) }
        vm.leaveGroup(url, room, signer)
        assertNull(settled())
        until("empty list") { sentLists() == setOf(setOf(room), emptySet<String>()) }
        assertEquals(emptySet<String>(), saved(me))
        Thread.sleep(500)
        val before = lists().size
        vm.leaveGroup(url, "stew", signer) // Not on the list here.
        wentThrough()
        assertEquals(before, lists().size)
    }

    @Test fun `nothing is saved between putting the list away and loading one`() {
        repo.setNotified(url, room, true)
        repo.clear()
        repo.addGroup(url, "stew", localName = "Stew")
        repo.addFromList(url, "pie", "Pie")
        repo.updateMetadata(url, "tea", Nip29.GroupMetadata("tea", "Tea", null, null))
        repo.removeGroup(url, room)
        repo.takeOffPhone(url, "bread")
        repo.setNotified(url, room, false)
        assertFalse(repo.ifListOf(me) { throw AssertionError("ran") })
        assertEquals(emptyList<Any>(), repo.getJoinedGroupKeys())
        assertEquals(setOf(room, "bread"), saved(me))
        repo.reload(me)
        assertTrue(repo.isNotified(url, room))
        assertEquals(emptyList<Any>(), repo.roomsOffPhone())
        repo.addGroup(url, "stew")
        assertEquals(setOf(room, "bread", "stew"), saved(me))
        repo.reload(eve)
        assertFalse(repo.ifListOf(me) { throw AssertionError("ran") })
        assertTrue(repo.ifListOf(eve) {})
    }

    @Test fun `every way out of an account stops its changes first, and every way in starts the groups again`() {
        val nav = sequenceOf("src/main/kotlin/cooking/zap/app", "app/src/main/kotlin/cooking/zap/app")
            .map { java.io.File(it, "Navigation.kt") }.first { it.exists() }.readLines().map { it.trim() }
        val out = nav.indices.filter { nav[it] == "feedViewModel.resetForAccountSwitch()" }
        assertEquals(3, out.size) // Switching, adding an account, logging out.
        for (i in out) assertTrue("line ${i + 1}", "groupListViewModel.reset()" in nav.subList(i - 2, i))
        val into = nav.indices.single { nav[it] == "feedViewModel.reloadForNewAccount()" }
        assertEquals(listOf("groupListViewModel.reset()", "groupListInitKey++"), nav.subList(into + 1, into + 3))
        assertTrue(nav.count { it == "reloadForNewAccount()" } >= 10)
    }

    private fun made() = repo.joinedGroups.value.firstOrNull { it.groupId !in listOf(room, "bread") }

    @Test fun `a new room appears once the relay made it, then gets its details`() {
        relays.takes = { on, event -> if (on == host) { Thread.sleep(300); make(event) } else true }
        vm.createGroup(url, " Pie ", signer, about = "Crust", isPrivate = true)
        assertNull(made())
        until("room") { made() != null }
        assertNull(settled())
        val id = made()!!.groupId
        until("name") { made()!!.metadata?.name == "Pie" } // The relay's own record can still be on its way.
        assertEquals(listOf(listOf("h", id)), sent(9007).single().tags)
        assertEquals(
            listOf(listOf("h", id), listOf("name", "Pie"), listOf("about", "Crust")) +
                listOf("private", "closed", "restricted", "hidden").map { listOf(it) },
            sent(9002).single().tags,
        )
        assertEquals(emptyList<Any>(), relays.refused)
        assertTrue(vm.canManage(made(), me))
    }

    @Test fun `a room the relay didn't make doesn't appear`() {
        relays.takes = { _, _ -> false }
        relays.reason = "restricted: only active members can create groups"
        vm.createGroup(url, "Pie", signer)
        val change = settled()!!
        assertEquals(Action.CREATE, change.action)
        assertEquals(State.Refused(relays.reason), change.state)
        assertNull(made())
        assertEquals(emptyList<Any>(), sent(9002))
    }

    @Test fun `trying again can't make a second room`() {
        // Made, but the app never hears of it, and can't read it back.
        relays.takes = { _, event -> make(event); relays.modes[host] = FakeRelays.Mode.SILENT; null }
        vm.createGroup(url, "Pie", signer)
        assertEquals(State.Unknown, settled()!!.state)
        assertNull(made())
        relays.modes.remove(host)
        relays.reason = "duplicate: group already exists"
        relays.takes = { on, event -> if (event.kind == 9007) false else if (on == host) make(event) else true }
        vm.roomChanges.value.single().tryAgain()
        until("details") { sent(9002).isNotEmpty() }
        assertNull(settled())
        assertEquals(1, sent(9007).map { it.tags }.distinct().size)
        assertEquals(sent(9007).first().tags.single()[1], made()!!.groupId)
        assertEquals("Pie", names[made()!!.groupId])
    }

    @Test fun `when only the details fail, trying again sends only them`() {
        relays.takes = { on, event -> if (event.kind == 9002) null else if (on == host) make(event) else true }
        vm.createGroup(url, "Pie", signer, isPrivate = true)
        until("details") { sent(9002).isNotEmpty() }
        val change = settled()!!
        assertEquals(Action.DETAILS_OF_NEW to State.NotMade, change.action to change.state)
        val id = made()!!.groupId
        assertEquals(id, change.groupId)
        relays.takes = { on, event -> if (on == host) make(event) else true }
        change.tryAgain()
        assertNull(settled())
        assertEquals(1, sent(9007).size)
        assertEquals(sent(9002)[0].tags, sent(9002)[1].tags)
        assertNotEquals("Group", names[id])
    }
}
