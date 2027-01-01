package cooking.zap.app.repo

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.hexToByteArray
import cooking.zap.app.nostr.toHex
import cooking.zap.app.viewmodel.FakeSharedPreferences
import cooking.zap.app.viewmodel.FeedChoiceStore
import cooking.zap.app.viewmodel.FeedType
import cooking.zap.app.viewmodel.publicKeyFrom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which private keys survive leaving a sign-up and logging out. Runs the real [KeyRepository]
 * over in-memory files; [reopen] reads the same files again, as a restarted app does.
 */
class KeyRepositoryAccountsTest {
    private val store = FakeSharedPreferences()
    private val files = HashMap<String, FakeSharedPreferences>()
    /** Each restart of the app is a new run. */
    private var run = 0
    private var now = 1_800_000_000_000
    private var repo = open()

    private val signer = "b".repeat(64)
    private val watched = "c".repeat(64)

    /** The other accounts, also one that was removed. What isn't an account's file doesn't count. */
    @Test
    fun `every account that was used here is known, also after it was removed`() {
        val me = importKey().hex
        val left = "d".repeat(64)
        fun mayBeAnothers(files: List<String>?) =
            KeyRepository(store, { files }) { name -> this.files.getOrPut(name) { FakeSharedPreferences() } }.mayBeAnothers(me)
        val own = listOf("wisp_prefs_$me.xml", "group_rooms_$me.xml")
        assertFalse(mayBeAnothers(own + listOf("wisp_prefs_anon.xml", "group_rooms_null.xml", "wisp_prefs.xml", "wisp_contacts_$left.xml.bak")))
        assertTrue(mayBeAnothers(own + "wisp_prefs_$left.xml"))
        assertTrue(mayBeAnothers(own + "group_rooms_$left.xml"))
        assertTrue("it can't be told", mayBeAnothers(null))
        addWatchOnly()
        assertTrue("signed in", mayBeAnothers(own))
    }

    private fun open() = KeyRepository(store, appRun = "run $run", now = { now }) { name ->
        files.getOrPut(name) { FakeSharedPreferences() }
    }

    private fun reopen() {
        run++
        repo = open()
    }

    private val Keys.Keypair.hex get() = pubkey.toHex()
    private fun storedKey(pubkey: String) = store.values["privkey_$pubkey"]
    private fun accounts() = open().getAccountList().map { it.pubkeyHex }

    /** Import a key and finish its onboarding, as the sign-in screens do. */
    private fun importKey(): Keys.Keypair = Keys.generate().also {
        repo.saveKeypair(it)
        repo.reloadPrefs(it.hex)
        repo.markOnboardingComplete()
    }

    private fun addSigner() {
        repo.savePubkeyOnly(signer, "com.example.signer")
        repo.reloadPrefs(signer)
        repo.markOnboardingComplete()
    }

    private fun addWatchOnly() {
        repo.savePubkeyReadOnly(watched)
        repo.reloadPrefs(watched)
        repo.markOnboardingComplete()
    }

    /** What "Create new account" does, from either the key sheet or Google. */
    private fun signUp(): Keys.Keypair = Keys.generate().also {
        repo.saveGeneratedKeypair(it)
        repo.reloadPrefs(it.hex)
    }

    private fun assertKept(keypair: Keys.Keypair) {
        assertTrue(keypair.hex in accounts())
        assertEquals(keypair.privkey.toHex(), storedKey(keypair.hex))
    }

    private fun assertRemoved(keypair: Keys.Keypair) {
        assertFalse(keypair.hex in accounts())
        assertNull(storedKey(keypair.hex))
        assertFalse(store.values.any { (_, value) -> value == keypair.privkey.toHex() })
    }

    private fun assertActive(keypair: Keys.Keypair) {
        assertEquals(keypair.hex, repo.getPubkeyHex())
        assertEquals(keypair.hex, repo.getActivePubkey())
        assertEquals(SigningMode.LOCAL, repo.getSigningMode())
        assertEquals(keypair.privkey.toHex(), repo.getKeypair()?.privkey?.toHex())
    }

    // --- Back during sign-up ---

    @Test
    fun `Back with three accounts removes only the new key and returns to the one before`() {
        val first = importKey()
        val second = importKey()
        val third = importKey()
        repo.switchToAccount(second.hex)
        val created = signUp()

        assertEquals(SignUpExit.OTHER_ACCOUNT, repo.leaveSignUp())

        listOf(first, second, third).forEach(::assertKept)
        assertRemoved(created)
        assertActive(second)
        assertEquals(listOf(first, second, third).map { it.hex }, repo.accountsFlow.value.map { it.pubkeyHex })
    }

    @Test
    fun `Back from the first account ever signs out and removes its key`() {
        val created = signUp()

        assertEquals(SignUpExit.SIGNED_OUT, repo.leaveSignUp())

        assertRemoved(created)
        assertFalse(repo.isLoggedIn())
        assertFalse(open().isLoggedIn())
    }

    @Test
    fun `Back after the app was killed still returns to the account before`() {
        val first = importKey()
        val second = importKey()
        val third = importKey()
        repo.switchToAccount(second.hex)
        val created = signUp()
        reopen()
        assertFalse(repo.isOnboardingComplete())

        assertEquals(SignUpExit.OTHER_ACCOUNT, repo.leaveSignUp())

        listOf(first, second, third).forEach(::assertKept)
        assertRemoved(created)
        assertActive(second)
    }

    @Test
    fun `Back after a kill with no other account signs out`() {
        val created = signUp()
        reopen()

        assertEquals(SignUpExit.SIGNED_OUT, repo.leaveSignUp())
        assertRemoved(created)
    }

    @Test
    fun `Back returns to a signer account with its signer`() {
        val local = importKey()
        addSigner()
        signUp()

        assertEquals(SignUpExit.OTHER_ACCOUNT, repo.leaveSignUp())

        assertKept(local)
        assertEquals(signer, repo.getPubkeyHex())
        assertEquals(SigningMode.REMOTE, repo.getSigningMode())
        assertEquals("com.example.signer", repo.getSignerPackage())
        assertNull(repo.getKeypair())
    }

    @Test
    fun `Back returns to a watch-only account and keeps the signer account`() {
        addSigner()
        addWatchOnly()
        val created = signUp()

        assertEquals(SignUpExit.OTHER_ACCOUNT, repo.leaveSignUp())

        assertRemoved(created)
        assertEquals(listOf(signer, watched), accounts())
        assertEquals("com.example.signer", store.values["signer_package_$signer"])
        assertEquals(watched, repo.getPubkeyHex())
        assertEquals(SigningMode.READ_ONLY, repo.getSigningMode())
        assertNull(repo.getKeypair())
    }

    @Test
    fun `Back uses a remaining account when the one before is gone`() {
        val first = importKey()
        val second = importKey()
        val created = signUp()
        repo.removeAccount(second.hex)

        assertEquals(SignUpExit.OTHER_ACCOUNT, repo.leaveSignUp())

        assertRemoved(created)
        assertActive(first)
    }

    @Test
    fun `Back forgets the new account's feed and keeps the others'`() {
        val first = importKey()
        val created = signUp()
        val feeds = files.getOrPut(FeedChoiceStore.PREFS_NAME) { FakeSharedPreferences() }
        FeedChoiceStore(feeds).save(first.hex, FeedChoiceStore.Choice(FeedType.TRENDING))
        FeedChoiceStore(feeds).save(created.hex, FeedChoiceStore.Choice(FeedType.TRENDING))

        repo.leaveSignUp()

        assertTrue(feeds.values.keys.any { it.endsWith(first.hex) })
        assertFalse(feeds.values.keys.any { it.endsWith(created.hex) })
    }

    @Test
    fun `a second Back removes nothing more`() {
        val first = importKey()
        val second = importKey()
        signUp()
        repo.leaveSignUp()

        repo.leaveSignUp()

        assertKept(first)
        assertKept(second)
    }

    // --- Accounts that reach the profile step without this sign-up having made them ---

    @Test
    fun `Back keeps an imported key that never finished onboarding`() {
        val imported = Keys.generate()
        repo.saveKeypair(imported)
        reopen()
        assertFalse(repo.isOnboardingComplete())

        assertEquals(SignUpExit.KEPT, repo.leaveSignUp())

        assertKept(imported)
        assertActive(imported)
    }

    @Test
    fun `Back keeps an imported key and moves to another account when there is one`() {
        val other = importKey()
        val imported = Keys.generate()
        repo.saveKeypair(imported)
        reopen()

        assertEquals(SignUpExit.OTHER_ACCOUNT, repo.leaveSignUp())

        assertKept(imported)
        assertActive(other)
    }

    @Test
    fun `Back keeps an account from before accounts were listed`() {
        val old = Keys.generate()
        store.edit()
            .putString("privkey", old.privkey.toHex())
            .putString("pubkey", old.hex)
            .apply()
        reopen()
        assertFalse(repo.isOnboardingComplete())

        assertEquals(SignUpExit.KEPT, repo.leaveSignUp())

        assertKept(old)
        assertActive(old)
    }

    @Test
    fun `signing in with a generated key makes it an imported one`() {
        val created = signUp()
        repo.saveKeypair(created)

        assertEquals(SignUpExit.KEPT, repo.leaveSignUp())
        assertKept(created)
    }

    @Test
    fun `Back keeps a generated key once its onboarding is finished`() {
        val created = signUp()
        repo.markOnboardingComplete()

        assertEquals(SignUpExit.KEPT, repo.leaveSignUp())
        assertKept(created)
    }

    @Test
    fun `Back keeps a generated key that already has follows`() {
        val created = signUp()
        files.getOrPut("wisp_contacts_${created.hex}") { FakeSharedPreferences() }
            .edit().putString("follows", "[]").apply()

        assertEquals(SignUpExit.KEPT, repo.leaveSignUp())
        assertKept(created)
    }

    @Test
    fun `Back keeps a generated key once its profile may be public, and returns to the one before`() {
        importKey()
        val second = importKey()
        importKey()
        repo.switchToAccount(second.hex)
        val created = signUp()
        repo.keepSignUpKey()
        reopen()

        assertEquals(SignUpExit.OTHER_ACCOUNT, repo.leaveSignUp())

        assertKept(created)
        assertActive(second)
    }

    @Test
    fun `keeping one sign-up's key does not carry over to the next`() {
        val kept = signUp()
        repo.keepSignUpKey()
        val created = signUp()

        assertEquals(SignUpExit.OTHER_ACCOUNT, repo.leaveSignUp())

        assertKept(kept)
        assertRemoved(created)
        assertActive(kept)
    }

    @Test
    fun `switching away from a sign-up keeps its key for good`() {
        val other = importKey()
        val created = signUp()
        repo.switchToAccount(other.hex)
        repo.switchToAccount(created.hex)
        reopen()

        repo.leaveSignUp()

        assertKept(created)
        assertKept(other)
    }

    // --- Which accounts surely have nothing published ---

    @Test
    fun `a key sign-up just made is new`() {
        importKey()
        signUp()
        assertTrue(repo.isJustMade())
        // A photo upload, or a Continue that failed, doesn't change that.
        repo.keepSignUpKey()
        assertTrue(repo.isJustMade())
    }

    @Test
    fun `a sign-up from before the app closed may have been used since`() {
        signUp()
        reopen()
        assertFalse(repo.isJustMade())
    }

    @Test
    fun `a sign-up left open for a long time may have been used since`() {
        signUp()
        now += 60 * 60 * 1000L
        assertTrue(repo.isJustMade())
        now += 1
        assertFalse(repo.isJustMade())
    }

    @Test
    fun `a clock moved back doesn't make a key new`() {
        signUp()
        now -= 1
        assertFalse(repo.isJustMade())
    }

    @Test
    fun `a sign-up started in an older version of the app may have been used since`() {
        signUp()
        store.edit().remove("sign_up_app_run").remove("sign_up_at").apply()
        assertFalse(repo.isJustMade())
    }

    @Test
    fun `an imported, signer or watch-only account is never new`() {
        assertFalse("nobody is signed in", repo.isJustMade())
        repo.saveKeypair(Keys.generate())
        assertFalse(repo.isJustMade())
        addSigner()
        assertFalse(repo.isJustMade())
        addWatchOnly()
        assertFalse(repo.isJustMade())
    }

    @Test
    fun `a generated key that was signed in with, switched away from or set up isn't new`() {
        val other = importKey()
        signUp().also { repo.saveKeypair(it) }
        assertFalse(repo.isJustMade())

        val left = signUp()
        repo.switchToAccount(other.hex)
        repo.switchToAccount(left.hex)
        assertFalse(repo.isJustMade())

        signUp()
        repo.markOnboardingComplete()
        assertFalse(repo.isJustMade())
    }

    // --- Signing in to an account that is already here ---

    private fun assertPublicKeyKeepsTheStoredKey(encode: (String) -> String) {
        val stored = importKey()
        val other = importKey()

        assertFalse(repo.savePubkeyReadOnly(publicKeyFrom(encode(stored.hex))))

        assertKept(stored)
        assertKept(other)
        assertActive(stored)
        reopen()
        assertActive(stored)
    }

    @Test
    fun `an npub keeps the stored key`() =
        assertPublicKeyKeepsTheStoredKey { Nip19.npubEncode(it.hexToByteArray()) }

    @Test
    fun `an nprofile keeps the stored key`() =
        assertPublicKeyKeepsTheStoredKey { Nip19.nprofileEncode(it) }

    @Test
    fun `a hex public key keeps the stored key`() = assertPublicKeyKeepsTheStoredKey { it }

    @Test
    fun `an npub for the active account keeps its key`() {
        val active = importKey()

        assertFalse(repo.savePubkeyReadOnly(active.hex))

        assertKept(active)
        assertActive(active)
    }

    @Test
    fun `a signer keeps the stored key`() {
        val stored = importKey()
        importKey()

        assertFalse(repo.savePubkeyOnly(stored.hex, "com.example.signer"))

        assertKept(stored)
        assertActive(stored)
        assertNull(store.values["signer_package_${stored.hex}"])
    }

    @Test
    fun `an npub keeps a signer account on its signer`() {
        addSigner()
        importKey()

        assertFalse(repo.savePubkeyReadOnly(signer))

        assertEquals(signer, repo.getPubkeyHex())
        assertEquals(SigningMode.REMOTE, repo.getSigningMode())
        assertEquals("com.example.signer", repo.getSignerPackage())
        assertEquals("com.example.signer", store.values["signer_package_$signer"])
        assertEquals(SigningMode.REMOTE, open().getAccountList().first { it.pubkeyHex == signer }.signingMode)
    }

    @Test
    fun `a stored key missing from the account list is listed again`() {
        val stored = importKey()
        val other = importKey()
        val kept = store.values["accounts"] as String
        store.edit().putString("accounts", "[]").apply()
        reopen()

        assertFalse(repo.savePubkeyReadOnly(stored.hex))

        assertKept(stored)
        assertActive(stored)
        assertTrue(stored.hex in kept)
        assertEquals(other.privkey.toHex(), storedKey(other.hex))
    }

    @Test
    fun `a new npub is added as watch-only beside the others`() {
        val stored = importKey()

        assertTrue(repo.savePubkeyReadOnly(watched))

        assertKept(stored)
        assertEquals(watched, repo.getPubkeyHex())
        assertEquals(SigningMode.READ_ONLY, repo.getSigningMode())
        assertNull(repo.getKeypair())
    }

    @Test
    fun `a new signer account is added beside the others`() {
        val stored = importKey()

        assertTrue(repo.savePubkeyOnly(signer, "com.example.signer"))

        assertKept(stored)
        assertEquals(signer, repo.getPubkeyHex())
        assertEquals(SigningMode.REMOTE, repo.getSigningMode())
        assertEquals("com.example.signer", repo.getSignerPackage())
    }

    @Test
    fun `a signer upgrades a watch-only account`() {
        addWatchOnly()

        assertTrue(repo.savePubkeyOnly(watched, "com.example.signer"))

        assertEquals(SigningMode.REMOTE, repo.getSigningMode())
        assertEquals("com.example.signer", repo.getSignerPackage())
        assertEquals(listOf(watched), accounts())
    }

    @Test
    fun `a signer that doesn't name itself keeps the one already used`() {
        addSigner()

        assertTrue(repo.savePubkeyOnly(signer, null))

        assertEquals("com.example.signer", repo.getSignerPackage())
        assertEquals("com.example.signer", store.values["signer_package_$signer"])
    }

    @Test
    fun `an nsec upgrades a watch-only account`() {
        val keypair = Keys.generate()
        repo.savePubkeyReadOnly(keypair.hex)

        repo.saveKeypair(keypair)

        assertKept(keypair)
        assertActive(keypair)
        assertEquals(listOf(keypair.hex), accounts())
    }

    @Test
    fun `logging out first lets a signer take over the account`() {
        val stored = importKey()
        repo.removeActiveAccount()

        assertTrue(repo.savePubkeyOnly(stored.hex, "com.example.signer"))

        assertEquals(SigningMode.REMOTE, repo.getSigningMode())
        assertNull(storedKey(stored.hex))
    }

    // --- Logging out ---

    @Test
    fun `logging out removes only the active account`() {
        val first = importKey()
        val second = importKey()

        assertEquals(first.hex, repo.removeActiveAccount()?.pubkeyHex)

        assertKept(first)
        assertRemoved(second)
    }

    @Test
    fun `logging out with no active account keeps every stored key`() {
        val first = importKey()
        val second = importKey()
        addSigner()
        store.edit().remove("pubkey").remove("active_pubkey").apply()
        reopen()

        assertEquals(first.hex, repo.removeActiveAccount()?.pubkeyHex)

        assertKept(first)
        assertKept(second)
        assertEquals(listOf(first.hex, second.hex, signer), accounts())
        assertEquals("com.example.signer", store.values["signer_package_$signer"])
    }

    @Test
    fun `logging out the last account leaves nobody signed in`() {
        val only = importKey()

        assertNull(repo.removeActiveAccount())

        assertRemoved(only)
        assertFalse(repo.isLoggedIn())
    }
}
