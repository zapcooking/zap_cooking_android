package cooking.zap.app.auth

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The PIN is blamed only when every backup loaded and none opened. */
class BackupUnlockTest {

    private val offline = IOException("no connection")

    /** Loads each file unless it is in [down], and opens it if it is in [opens]. */
    private fun run(files: List<String>, down: Set<String> = emptySet(), opens: Set<String> = emptySet()) = runBlocking {
        tryBackups(
            fileIds = files,
            load = { if (it in down) throw offline else "payload-$it" },
            open = { id, payload ->
                assertEquals("payload-$id", payload)
                if (id in opens) id else throw IllegalStateException("wrong key")
            }
        )
    }

    @Test
    fun `every backup loaded and none opened blames the PIN`() {
        assertEquals(BackupPinProblem.DidNotOpen, run(listOf("a", "b")).problem)
    }

    @Test
    fun `no connection never blames the PIN`() {
        assertEquals(BackupPinProblem.NoneLoaded, run(listOf("a", "b"), down = setOf("a", "b")).problem)
    }

    @Test
    fun `one backup down and one that did not open leaves the PIN undecided`() {
        assertEquals(BackupPinProblem.SomeNotLoaded, run(listOf("a", "b"), down = setOf("a")).problem)
        assertEquals(BackupPinProblem.SomeNotLoaded, run(listOf("a", "b"), down = setOf("b")).problem)
    }

    @Test
    fun `an opened backup is shown, with a warning when another did not load`() {
        val result = run(listOf("a", "b", "c"), down = setOf("a"), opens = setOf("c"))
        assertEquals(listOf("c"), result.opened)
        assertNull(result.problem)
        assertTrue(result.someMissing)
    }

    @Test
    fun `a backup with another PIN is not reported as missing`() {
        val result = run(listOf("a", "b"), opens = setOf("a"))
        assertNull(result.problem)
        assertFalse(result.someMissing)
    }

    @Test
    fun `losing Google access asks once, not once per backup`() = runBlocking {
        for (gone in listOf(GoogleSignInException("declined"), DriveAuthorizationExpiredException("t", "401"))) {
            var asked = 0
            val result = tryBackups(
                fileIds = listOf("a", "b", "c"),
                load = { if (it == "a") "payload" else { asked++; throw gone } },
                open = { id, _ -> id }
            )
            assertEquals(1, asked)
            assertEquals(listOf("a"), result.opened)
            assertEquals(2, result.notLoaded)
        }
    }

    @Test
    fun `leaving the screen is not a failed backup`() = runBlocking {
        try {
            tryBackups(listOf("a"), load = { throw CancellationException("left") }, open = { id, _ -> id })
            fail("the cancellation was swallowed")
        } catch (_: CancellationException) {
        }
    }
}
