package cooking.zap.app.repo

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.LoginAnswersFile
import cooking.zap.app.viewmodel.FakeSharedPreferences
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Whose signer the app has after each change of account. Made-up accounts and relays. */
class AccountSignerTest {
    private val host = "rooms.example.com"
    private val url = "wss://$host"
    private val ann = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val ben = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val files = HashMap<String, SharedPreferences>()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
        override fun getApplicationContext(): Context = this
    }
    private val relays = FakeRelays().also { it.keepsRooms += host }
    private val pool get() = relays.pool
    private val zaps = ZapSender(
        KeyRepository(FakeSharedPreferences()) { app.getSharedPreferences(it, 0) },
        { throw AssertionError("no wallet here") }, pool, RelayListRepository(app), OkHttpClient(), InterfacePreferences(app),
    )
    private val signers = AccountSigner(pool) { zaps.signer = it }

    @After fun stop() {
        pool.disconnectAll()
        relays.close()
    }

    /** What the app does with the pool and the signer, see FeedViewModel and Navigation. */
    private fun load(pubkey: String) {
        pool.loadLoginAnswers(pubkey, LoginAnswersFile.of(app, pubkey))
        signers.keepFor(pubkey)
        pool.autoApproveRelayAuth(url) // So that no question hides a login.
        signers.logInWithIt() // As initRelays does.
    }

    private fun annIsHere() {
        signers.set(ann)
        load(ann.pubkeyHex)
    }

    private fun addAccount() {
        pool.clearLoginAnswers()
        pool.disconnectAll()
    }

    private fun openRoom() {
        val asked = relays.asked.size
        pool.ensureGroupRelay(url)
        pool.sendToRelay(url, """["REQ","room",{"kinds":[9],"#h":["soup"]}]""")
        until("request") { relays.asked.size > asked }
    }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("no $what", System.currentTimeMillis() < end)
            Thread.sleep(10)
        }
    }

    private fun assertNobodySigns() {
        assertNull(signers.signer)
        assertNull(zaps.signer)
        openRoom()
        Thread.sleep(500)
        assertEquals(emptyList<Any>(), relays.logins)
        assertNull(pool.pendingAuthRequest.value)
    }

    private fun assertSignsAs(who: LocalSigner) {
        assertSame(who, signers.signer)
        assertSame(who, zaps.signer)
        openRoom()
        until("login") { relays.logins.isNotEmpty() }
        assertEquals(who.pubkeyHex, relays.logins.last().second.pubkey)
    }

    @Test fun `adding an account with only a public key leaves no signer`() {
        annIsHere()
        addAccount()
        load(ben.pubkeyHex)
        assertNobodySigns()
    }

    @Test fun `nor when the last signer was set once more meanwhile`() {
        annIsHere()
        addAccount()
        signers.set(ann)
        load(ben.pubkeyHex)
        assertNobodySigns()
    }

    @Test fun `adding an account and then Cancel keeps the signer`() {
        annIsHere()
        addAccount()
        load(ann.pubkeyHex)
        assertSignsAs(ann)
    }

    @Test fun `adding an account with a private key uses its signer, whichever comes first`() {
        annIsHere()
        addAccount()
        load(ben.pubkeyHex)
        assertNull(signers.signer)
        signers.set(ben)
        assertSignsAs(ben)
        addAccount()
        signers.set(ann)
        load(ann.pubkeyHex)
        assertSame(ann, signers.signer)
        assertSame(ann, zaps.signer)
    }

    @Test fun `switching to an account with only a public key leaves no signer`() {
        annIsHere()
        signers.clear()
        assertNull(signers.signer)
        assertNull(zaps.signer)
        addAccount()
        load(ben.pubkeyHex)
        assertNobodySigns()
    }

    @Test fun `the app checks the signer each time an account is loaded, before it connects`() {
        val vm = sequenceOf("src/main/kotlin/cooking/zap/app", "app/src/main/kotlin/cooking/zap/app")
            .map { File(it, "viewmodel/FeedViewModel.kt") }.first { it.exists() }.readText()
        val load = vm.substringAfter("fun reloadForNewAccount() {").substringBefore("\n    }")
        val checked = load.indexOf("accountSigner.keepFor(getUserPubkey())")
        assertTrue(checked in 1 until load.indexOf("startup.reloadForNewAccount()"))
        assertTrue(vm.contains("fun setSigner(s: NostrSigner) = accountSigner.set(s)"))
        assertTrue(vm.contains("fun clearSigner() = accountSigner.clear()"))
        assertTrue(vm.contains("AccountSigner(relayPool) { signZapsWith(it) }"))
        assertEquals(1, Regex("zapSender\\.signer = ").findAll(vm).count())
    }
}
