package cooking.zap.app.repo

import android.content.SharedPreferences
import cooking.zap.app.viewmodel.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A stored wallet recovery phrase is only replaced when the cook asks for it, and is then kept: it
 * may be the only copy of that wallet's money. All phrases here are made up.
 */
class SparkPhraseTest {
    private val prefs = FakeSharedPreferences()
    private val mainDir = listOf("src/main/kotlin/cooking/zap/app", "app/src/main/kotlin/cooking/zap/app")
        .map(::File).first { it.isDirectory }

    @Test
    fun `a stored phrase survives asking for the default`() {
        assertTrue(replacePhrase(prefs, "the cook's own phrase"))
        prefs.edit().putBoolean("seed_backup_acked", true).apply()
        val edits = prefs.edits

        assertEquals("the cook's own phrase", storedOrDefaultPhrase(prefs) { "default phrase" })

        assertEquals("the cook's own phrase", prefs.getString("spark_mnemonic", null))
        assertTrue(prefs.getBoolean("seed_backup_acked", false))
        assertEquals("nothing is written", edits, prefs.edits)
    }

    @Test
    fun `with no stored phrase the default is saved`() {
        assertEquals("default phrase", storedOrDefaultPhrase(prefs) { "default phrase" })

        assertEquals("default phrase", prefs.getString("spark_mnemonic", null))
    }

    private val current get() = prefs.getString("spark_mnemonic", null)
    private val kept get() = prefs.getString("spark_kept_mnemonics", null)?.lines().orEmpty()

    /** Like a phone with a full disk: a commit changes the copy in memory, then reports a failure. */
    private class FullDisk(private val prefs: SharedPreferences) : SharedPreferences by prefs {
        override fun edit(): SharedPreferences.Editor {
            val real = prefs.edit()
            return object : SharedPreferences.Editor by real {
                override fun putString(key: String, value: String?) = apply { real.putString(key, value) }
                override fun putBoolean(key: String, value: Boolean) = apply { real.putBoolean(key, value) }
                override fun remove(key: String) = apply { real.remove(key) }
                override fun commit(): Boolean {
                    real.commit()
                    return false
                }
            }
        }
    }

    /** What EncryptedSharedPreferences does with a value it can't decrypt. */
    private class Unreadable(
        private val prefs: SharedPreferences,
        private val badKey: String,
    ) : SharedPreferences by prefs {
        override fun getString(key: String, defValue: String?): String? =
            if (key == badKey) throw SecurityException("Could not decrypt value") else prefs.getString(key, defValue)
    }

    @Test
    fun `a replaced phrase is kept`() {
        replacePhrase(prefs, "old phrase")
        prefs.edit().putBoolean("seed_backup_acked", true).apply()

        assertTrue(replacePhrase(prefs, "new phrase"))

        assertEquals("new phrase", current)
        assertEquals(listOf("old phrase"), kept)
        assertFalse("the new one isn't backed up yet", prefs.getBoolean("seed_backup_acked", false))
    }

    @Test
    fun `every replaced phrase is kept, oldest first`() {
        for (phrase in listOf("first phrase", "second phrase", "third phrase")) replacePhrase(prefs, phrase)

        assertEquals("third phrase", current)
        assertEquals(listOf("first phrase", "second phrase"), kept)
    }

    @Test
    fun `the same phrase again keeps no copy`() {
        replacePhrase(prefs, "one two three")

        assertTrue(replacePhrase(prefs, "  One two   THREE "))

        assertEquals(emptyList<String>(), kept)
    }

    @Test
    fun `a kept phrase that is current again is no longer a kept one`() {
        for (phrase in listOf("first phrase", "second phrase", "first phrase")) replacePhrase(prefs, phrase)

        assertEquals("first phrase", current)
        assertEquals(listOf("second phrase"), kept)
    }

    @Test
    fun `if the phrases can't be saved nothing changes`() {
        replacePhrase(prefs, "first phrase")
        replacePhrase(prefs, "second phrase")
        prefs.edit().putBoolean("seed_backup_acked", true).apply()
        val before = HashMap(prefs.values)

        assertFalse(replacePhrase(FullDisk(prefs), "third phrase"))

        assertEquals(before, prefs.values)
    }

    @Test
    fun `if there was no phrase a failed save leaves none`() {
        assertFalse(replacePhrase(FullDisk(prefs), "new phrase"))

        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun `if a stored phrase can't be read nothing is written`() {
        replacePhrase(prefs, "first phrase")
        replacePhrase(prefs, "second phrase")
        val before = HashMap(prefs.values)
        val edits = prefs.edits

        for (key in listOf("spark_mnemonic", "spark_kept_mnemonics")) {
            assertFalse(key, replacePhrase(Unreadable(prefs, key), "third phrase"))
        }

        assertEquals(before, prefs.values)
        assertEquals(edits, prefs.edits)
    }

    @Test
    fun `a default that can't be saved is not handed out`() {
        val result = runCatching { storedOrDefaultPhrase(FullDisk(prefs)) { "default phrase" } }

        assertTrue(result.isFailure)
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun `a phrase that can't be read is reported, not thrown`() {
        assertEquals(StoredPhrase.NONE, storedPhrase(prefs))
        replacePhrase(prefs, "first phrase")
        assertEquals(StoredPhrase.READABLE, storedPhrase(prefs))
        assertEquals("first phrase", readPhrase(prefs))

        val unreadable = Unreadable(prefs, "spark_mnemonic")

        assertEquals(StoredPhrase.UNREADABLE, storedPhrase(unreadable))
        assertEquals(null, readPhrase(unreadable))
    }

    @Test
    fun `the default never replaces a phrase that can't be read`() {
        replacePhrase(prefs, "first phrase")
        val before = HashMap(prefs.values)

        assertTrue(runCatching { storedOrDefaultPhrase(Unreadable(prefs, "spark_mnemonic")) { "default phrase" } }.isFailure)

        assertEquals(before, prefs.values)
    }

    private fun String.body(from: String, to: String): String {
        val start = indexOf(from)
        assertTrue(from, start >= 0)
        return substring(start, indexOf(to, start).also { assertTrue(to, it >= 0) })
    }

    /** [cooking.zap.app.viewmodel.WalletViewModel] needs Android, so its wiring is read here. */
    @Test
    fun `create, restore and default all go through the guard`() {
        val wallet = File(mainDir, "viewmodel/WalletViewModel.kt").readText()
        val guard = wallet.body("private fun switchSparkWallet(", "\n    }\n")
        assertTrue(guard.contains("sparkRepo.saveMnemonic(mnemonic())"))
        assertTrue("connects only once it is saved", guard.indexOf("if (!saved) return false") in 1 until guard.indexOf("connectSparkWallet()"))
        assertEquals("nothing else saves a phrase", 2, wallet.split("sparkRepo.saveMnemonic(").size)
        for (name in listOf("fun useDefaultWallet(", "fun generateSparkWallet(", "fun restoreSparkWallet(")) {
            val body = wallet.body(name, "\n    }\n")
            assertTrue(name, body.contains("switchSparkWallet {"))
            assertFalse(name, body.contains("clearMnemonic("))
        }
        assertTrue(wallet.body("fun restoreFromRelayBackup(", "\n    }\n").contains("if (!restoreSparkWallet(status.mnemonic)) return"))
        val spark = File(mainDir, "repo/SparkRepository.kt").readText()
        assertTrue(spark.body("fun saveMnemonic(", "\n    }\n").contains("if (!replacePhrase(encPrefs, mnemonic)) return false"))
    }

    /** That Cancel used to delete the phrase of a Spark wallet that was still connecting. */
    @Test
    fun `cancel on the NWC page only removes an NWC connection`() {
        val screen = File(mainDir, "ui/screen/WalletScreen.kt").readText()
        assertTrue(screen.contains("onDisconnect = { viewModel.cancelNwcSetup() }"))
        assertFalse(screen.contains("viewModel.disconnectWallet()"))
        val wallet = File(mainDir, "viewmodel/WalletViewModel.kt").readText()
        assertTrue(
            wallet.body("fun cancelNwcSetup(", "\n    }\n")
                .contains("if (_walletMode.value == WalletMode.NWC) disconnectWallet() else navigateHome()")
        )
    }

    /** [cooking.zap.app.viewmodel.OnboardingViewModel] needs Android, so its wiring is read here. */
    @Test
    fun `the profile step only ever asks for the default`() {
        val onboarding = File(mainDir, "viewmodel/OnboardingViewModel.kt").readText()
        assertTrue(onboarding.contains("sparkRepo.generateDefaultFromPrivkey("))
        for (replaces in listOf("saveMnemonic(", "clearMnemonic(")) assertFalse(replaces, onboarding.contains(replaces))
        val spark = File(mainDir, "repo/SparkRepository.kt").readText()
        val generate = spark.body("fun generateDefaultFromPrivkey(", "fun defaultMnemonic(")
        assertTrue(generate.contains("storedOrDefaultPhrase(encPrefs)"))
        assertFalse(generate.contains("saveMnemonic("))
    }

    /** NWC has its own storage, so only the wallet's own code could touch the phrase. */
    @Test
    fun `connecting and disconnecting NWC leaves the stored phrase alone`() {
        val wallet = File(mainDir, "viewmodel/WalletViewModel.kt").readText()
        assertFalse(wallet.body("fun connectNwcWallet(", "\n    }\n").contains("sparkRepo"))
        for (name in listOf("fun disconnectWallet(", "fun deleteWallet(")) {
            val body = wallet.body(name, "\n    }\n")
            assertFalse(name, body.body("WalletMode.NWC -> {", "}").contains("sparkRepo"))
            assertEquals("$name only for a Spark wallet", 2, body.split("sparkRepo.clearMnemonic()").size)
            assertTrue(name, body.body("WalletMode.SPARK -> {", "}").contains("sparkRepo.clearMnemonic()"))
        }
        val cancel = wallet.body("fun cancelNwcSetup(", "\n    }\n")
        assertFalse(cancel.contains("clearMnemonic("))
        assertTrue("back to the stored wallet", cancel.contains("walletModeRepo.setMode(WalletMode.SPARK)"))
        val nwc = File(mainDir, "repo/NwcRepository.kt").readText()
        assertFalse(nwc.contains("wisp_spark") || nwc.contains("spark_mnemonic"))
    }

    /** Its late verdict used to replace the state of the wallet in use by then. */
    @Test
    fun `leaving an NWC wallet stops its check`() {
        val wallet = File(mainDir, "viewmodel/WalletViewModel.kt").readText()
        for (name in listOf(
            "fun disconnectWallet(", "fun deleteWallet(", "fun suspendForAccountSwitch(", "private fun connectSparkWallet("
        )) {
            assertTrue(name, wallet.body(name, "\n    }\n").contains("livenessProbeJob?.cancel()"))
        }
    }

    /** A read that throws here would stop the app as the feed or the Wallet tab opens. */
    @Test
    fun `the wallet only reads the phrase through the safe readers`() {
        val repo = File(mainDir, "repo/SparkRepository.kt").readText()
        assertFalse(repo.contains("encPrefs.getString("))
    }
}
