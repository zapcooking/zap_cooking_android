package cooking.zap.app.relay

import android.content.ContextWrapper
import android.content.SharedPreferences
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.viewmodel.FakeSharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Which relays an account allowed a login to, and whose answer that is. Made-up accounts and relays. */
class LoginAnswersTest {
    private val host = "rooms.example.com"
    private val url = "wss://$host"
    private val ann = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val ben = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val files = HashMap<String, FakeSharedPreferences>()
    private val phone = object : ContextWrapper(null) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            files.getOrPut(name) { FakeSharedPreferences() }
        override fun deleteSharedPreferences(name: String) = files.remove(name) != null
    }
    private lateinit var relays: FakeRelays
    private val pool get() = relays.pool

    @Before fun start() = startApp(null)

    @After fun stop() {
        pool.disconnectAll()
        relays.close()
    }

    /** What the app does with the pool when it starts, see FeedViewModel. */
    private fun startApp(account: LocalSigner?) {
        relays = FakeRelays()
        relays.keepsRooms += host
        LoginAnswersFile.deleteOwnerless(phone)
        load(account)
        account?.let(::setSigner)
    }

    private fun load(account: LocalSigner?) =
        pool.loadLoginAnswers(account?.pubkeyHex, LoginAnswersFile.of(phone, account?.pubkeyHex))

    private fun setSigner(account: LocalSigner) = pool.setAuthSigner { relay, challenge ->
        account.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
    }

    private fun leave() {
        pool.clearLoginAnswers()
        pool.disconnectAll()
    }

    private fun switchTo(account: LocalSigner) {
        leave()
        load(account)
        setSigner(account)
    }

    /** Open a room there. The relay wants a login for that. */
    private fun openRoom() {
        pool.ensureGroupRelay(url)
        pool.sendToRelay(url, """["REQ","room",{"kinds":[9],"#h":["soup"]}]""")
    }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("no $what", System.currentTimeMillis() < end)
            Thread.sleep(10)
        }
    }

    private fun question(): RelayPool.PendingAuthRequest {
        until("question") { pool.pendingAuthRequest.value != null || relays.logins.isNotEmpty() && lastLoginIsNew() }
        return checkNotNull(pool.pendingAuthRequest.value) { "logged in without a question" }
    }

    private var loginsSeen = 0
    private fun lastLoginIsNew() = relays.logins.size > loginsSeen

    /** The account of the next login. */
    private fun login(): String {
        until("login") { lastLoginIsNew() }
        loginsSeen = relays.logins.size
        return relays.logins.last().second.pubkey
    }

    private fun saved(account: LocalSigner?) =
        files["relay_auth_prefs_${account?.pubkeyHex}"]?.values?.get("approved_auth_relays")

    private fun annAllows() {
        switchTo(ann)
        openRoom()
        pool.approveAuth(question())
        assertEquals(ann.pubkeyHex, login())
    }

    @Test fun `each account is asked for itself`() {
        annAllows()
        switchTo(ben)
        openRoom()
        assertEquals(url, question().relayUrl)
        Thread.sleep(300)
        assertEquals("nothing is signed before the answer", 1, relays.logins.size)
    }

    @Test fun `an answer is saved for the account that gave it`() {
        annAllows()
        val before = saved(ann)
        assertEquals(setOf(url), before)
        // Another relay, so that it shows if Ann's file gets it.
        val other = "other.example.com"
        relays.keepsRooms += other
        switchTo(ben)
        pool.ensureGroupRelay("wss://$other")
        pool.sendToRelay("wss://$other", """["REQ","room",{"kinds":[9],"#h":["soup"]}]""")
        pool.approveAuth(question())
        assertEquals(ben.pubkeyHex, login())
        assertEquals(setOf("wss://$other"), saved(ben))
        assertEquals(before, saved(ann))
    }

    @Test fun `back in the first account, it isn't asked again`() {
        annAllows()
        switchTo(ben)
        switchTo(ann)
        openRoom()
        assertEquals(ann.pubkeyHex, login())
        assertNull(pool.pendingAuthRequest.value)
        assertEquals(setOf(url), saved(ann))
    }

    @Test fun `after a restart with nobody signed in, the next account is asked`() {
        annAllows()
        leave()
        relays.close()
        loginsSeen = 0
        // What an earlier version saved while nobody was signed in.
        files["relay_auth_prefs_null"] = FakeSharedPreferences().apply { values["approved_auth_relays"] = setOf(url) }
        startApp(null)
        assertFalse("relay_auth_prefs_null" in files)
        load(ben)
        setSigner(ben)
        openRoom()
        question()
        assertEquals(0, relays.logins.size)
    }

    @Test fun `a question of the account that left can't be answered any more`() {
        switchTo(ann)
        openRoom()
        val old = question()
        switchTo(ben)
        assertNull(pool.pendingAuthRequest.value)
        // Ben is in a room there too, so there is a connection the answer could use.
        openRoom()
        val bens = question()
        pool.approveAuth(old)
        Thread.sleep(300)
        assertEquals(0, relays.logins.size)
        assertNull(saved(ann))
        assertNull(saved(ben))
        assertEquals("Ben's own question stays", bens, pool.pendingAuthRequest.value)
    }

    @Test fun `an answer without an account isn't saved, and doesn't count for the next one`() {
        setSigner(ann)
        openRoom()
        pool.approveAuth(question())
        login()
        assertTrue(files.values.all { it.values.isEmpty() })
        // Signed in without a switch, as in sign-up.
        load(ben)
        setSigner(ben)
        pool.disconnectAll()
        openRoom()
        question()
        assertNull(saved(ben))
    }

    @Test fun `a relay the app allows itself is never saved`() {
        val pantry = "pantry.example.com"
        relays.keepsRooms += pantry
        switchTo(ann)
        pool.autoApproveRelayAuth("wss://$pantry")
        pool.ensureGroupRelay("wss://$pantry")
        pool.sendToRelay("wss://$pantry", """["REQ","room",{"kinds":[9],"#h":["soup"]}]""")
        assertEquals(ann.pubkeyHex, login())
        assertNull(pool.pendingAuthRequest.value)
        // The whole set is written when the member allows another one.
        openRoom()
        pool.approveAuth(question())
        login()
        assertEquals(setOf(url), saved(ann))
    }

    @Test fun `nobody is logged in between two accounts`() {
        annAllows()
        switchTo(ben)
        openRoom()
        pool.approveAuth(question())
        login()
        // Ann's answers are there, but not her signer yet.
        leave()
        load(ann)
        val before = relays.asked.size
        openRoom()
        until("request") { relays.asked.size > before }
        Thread.sleep(300)
        assertEquals(2, relays.logins.size)
        assertNull(pool.pendingAuthRequest.value)
        // The relay asked once. It's answered as soon as she can sign.
        setSigner(ann)
        assertEquals(ann.pubkeyHex, login())
        assertNull(pool.pendingAuthRequest.value)
    }

    @Test fun `a relay that asked too early asks the new account once it's there`() {
        annAllows()
        leave()
        openRoom()
        until("connection") { pool.isRelayConnected(url) }
        Thread.sleep(300)
        load(ben)
        assertNull(pool.pendingAuthRequest.value)
        setSigner(ben)
        pool.approveAuth(question())
        assertEquals(ben.pubkeyHex, login())
    }

    @Test fun `answers that arrive after the signer count for a relay that asked before`() {
        annAllows()
        leave()
        setSigner(ann)
        openRoom()
        question() // Nobody's answers are there yet.
        load(ann)
        assertEquals(ann.pubkeyHex, login())
        assertNull(pool.pendingAuthRequest.value)
    }

    @Test fun `a declined question doesn't come back when the signer is set again`() {
        switchTo(ann)
        openRoom()
        pool.denyAuth(question())
        setSigner(ann)
        Thread.sleep(300)
        assertNull(pool.pendingAuthRequest.value)
        assertEquals(0, relays.logins.size)
    }

    @Test fun `the same account loaded again keeps its open question`() {
        switchTo(ann)
        openRoom()
        question()
        load(ann)
        assertNotNull(pool.pendingAuthRequest.value)
        pool.approveAuth(question())
        assertEquals(ann.pubkeyHex, login())
        assertEquals(setOf(url), saved(ann))
    }
}
