package cooking.zap.app.repo

import cooking.zap.app.viewmodel.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A stored wallet recovery phrase is only replaced when the cook asks for it. Opening the
 * new-account profile step used to write the default phrase over it.
 */
class SparkPhraseTest {
    private val prefs = FakeSharedPreferences()
    private val mainDir = listOf("src/main/kotlin/cooking/zap/app", "app/src/main/kotlin/cooking/zap/app")
        .map(::File).first { it.isDirectory }

    @Test
    fun `a stored phrase survives asking for the default`() {
        storePhrase(prefs, "the cook's own phrase")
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

    @Test
    fun `the cook can still replace a phrase`() {
        storePhrase(prefs, "old phrase")
        prefs.edit().putBoolean("seed_backup_acked", true).apply()

        storePhrase(prefs, "new phrase")

        assertEquals("new phrase", prefs.getString("spark_mnemonic", null))
        assertFalse(prefs.getBoolean("seed_backup_acked", false))
    }

    /** [cooking.zap.app.viewmodel.OnboardingViewModel] needs Android, so its wiring is read here. */
    @Test
    fun `the profile step only ever asks for the default`() {
        val onboarding = File(mainDir, "viewmodel/OnboardingViewModel.kt").readText()
        assertTrue(onboarding.contains("sparkRepo.generateDefaultFromPrivkey("))
        for (replaces in listOf("saveMnemonic(", "clearMnemonic(")) assertFalse(replaces, onboarding.contains(replaces))
        val spark = File(mainDir, "repo/SparkRepository.kt").readText()
        val generate = spark.substring(spark.indexOf("fun generateDefaultFromPrivkey("), spark.indexOf("private fun requireWordlist("))
        assertTrue(generate.contains("storedOrDefaultPhrase(encPrefs)"))
        assertFalse(generate.contains("saveMnemonic("))
    }
}
